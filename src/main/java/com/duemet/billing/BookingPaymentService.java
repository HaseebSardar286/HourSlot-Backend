package com.duemet.billing;

import com.duemet.notification.services.MailService;
import com.duemet.shared.jdbc.JdbcSupport;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Set;

/**
 * Records money a customer paid a business directly (cash, wallet, bank). Duemet never touches the funds:
 * customers send a transfer and upload a screenshot, the business checks its account and confirms it (or records
 * a cash payment itself), and a receipt is issued.
 *
 * <p>A booking made with "pay now by transfer" (payment method TRANSFER) waits as PENDING and holds its slot for
 * the business's pay window. The customer uploads proof, which keeps the slot held while the business checks it.
 * Once confirmed payments cover the price, the booking is confirmed and both sides are emailed and notified.
 */
@Service
public class BookingPaymentService {

    @org.springframework.beans.factory.annotation.Autowired
    private com.duemet.organization.services.SystemSettingService platformSettings;

    /** Pay-before-visit window for businesses that haven't chosen one (Admin → Settings → Booking rules). */
    private int defaultPayWindow() {
        return platformSettings == null ? 60 : platformSettings.integer("booking.defaultPayWindowMinutes");
    }


    private static final Logger log = LogManager.getLogger(BookingPaymentService.class);

    /** Methods a customer pays from a distance, then proves with a screenshot. */
    public static final Set<String> REMOTE_METHODS = Set.of("JAZZCASH", "EASYPAISA", "BANK_TRANSFER", "RAAST", "OTHER");
    public static final Set<String> TRANSFER_MODES = Set.of("OFF", "OPTIONAL", "REQUIRED");

    /** Platform switch for "pay now" when booking. Off: every booking is pay at the venue. */
    @org.springframework.beans.factory.annotation.Value("${duemet.payments.online-enabled:false}")
    private boolean onlineEnabled;

    public boolean onlineEnabled() { return onlineEnabled; }
    /** Payments a customer may report for one booking (stops endless re-uploads). */
    static final int MAX_CUSTOMER_UPLOADS = 5;
    private static final DateTimeFormatter WHEN = DateTimeFormatter.ofPattern("EEE d MMM yyyy, h:mm a", Locale.ENGLISH);

    private static final String BOOKING_SELECT = """
            SELECT b.id, b.public_code, b.business_id, b.customer_user_id, b.booking_time, b.end_time, b.status,
                   b.total_price, b.currency, b.payment_status, b.payment_method, b.payment_due_at,
                   b.refund_due_amount, b.refunded_at,
                   bz.name AS business_name, bz.slug AS business_slug, bz.phone AS business_phone,
                   br.name AS branch_name, br.address AS branch_address,
                   s.name AS service_name, s.duration_minutes,
                   TRIM(COALESCE(st.display_name, '')) AS staff_name,
                   TRIM(COALESCE(u.first_name, '') || ' ' || COALESCE(u.last_name, '')) AS customer_name,
                   u.email AS customer_email, u.phone_number AS customer_phone
              FROM bookings b
              JOIN businesses bz ON bz.id = b.business_id
              LEFT JOIN branches br ON br.id = b.branch_id
              LEFT JOIN LATERAL (SELECT bi.service_id, bi.staff_id FROM booking_items bi WHERE bi.booking_id = b.id ORDER BY bi.sort_order, bi.id LIMIT 1) fi ON TRUE
                  LEFT JOIN services s ON s.id = fi.service_id
              LEFT JOIN staff st ON st.id = fi.staff_id
              LEFT JOIN users u ON u.id = b.customer_user_id
            """;

    private final BillingSupport support;
    private final JdbcSupport jdbc;
    private final PaymentFiles files;
    private final MailService mail;

    public BookingPaymentService(BillingSupport support, PaymentFiles files, MailService mail) {
        this.support = support;
        this.jdbc = support.jdbc();
        this.files = files;
        this.mail = mail;
    }

    // ---------------------------------------------------------------- payment methods (business side)

    public List<Map<String, Object>> methods(Long businessId, boolean activeOnly) {
        return BillingSupport.camel(jdbc.jdbc().queryForList("""
                SELECT id, method_type, account_title, account_number, iban, bank_name, instructions, qr_image_url,
                       active, sort_order
                  FROM business_payment_methods
                 WHERE business_id = :b AND deleted_at IS NULL
                """ + (activeOnly ? " AND active = TRUE" : "") + " ORDER BY sort_order, id",
                jdbc.params().addValue("b", businessId)));
    }

    @Transactional
    public Map<String, Object> saveMethod(Long businessId, Long methodId, Map<String, Object> body) {
        String type = BillingSupport.method(str(body.get("methodType")));
        String title = BillingSupport.trimmed(str(body.get("accountTitle")), 120);
        String number = BillingSupport.trimmed(str(body.get("accountNumber")), 64);
        String iban = normaliseIban(str(body.get("iban")));
        if (!"CASH".equals(type) && !"CARD_AT_VENUE".equals(type) && !"OTHER".equals(type) && number == null && iban == null) {
            throw new IllegalArgumentException("Add the account, IBAN or wallet number customers should pay to.");
        }
        if (REMOTE_METHODS.contains(type) && !"OTHER".equals(type) && title == null) {
            throw new IllegalArgumentException("Add the account title, so customers can check they are paying the right account.");
        }
        var p = jdbc.params()
                .addValue("b", businessId)
                .addValue("t", type)
                .addValue("title", title)
                .addValue("num", number)
                .addValue("iban", iban)
                .addValue("bank", BillingSupport.trimmed(str(body.get("bankName")), 120))
                .addValue("ins", BillingSupport.trimmed(str(body.get("instructions")), 1000))
                .addValue("active", body.get("active") == null || Boolean.TRUE.equals(body.get("active")))
                .addValue("sort", body.get("sortOrder") instanceof Number n ? n.intValue() : 0);
        Long id;
        if (methodId == null) {
            id = jdbc.insert("""
                    INSERT INTO business_payment_methods
                        (business_id, method_type, account_title, account_number, iban, bank_name, instructions, active, sort_order)
                    VALUES (:b, :t, :title, :num, :iban, :bank, :ins, :active, :sort) RETURNING id
                    """, p);
        } else {
            int n = jdbc.update("""
                    UPDATE business_payment_methods
                       SET method_type = :t, account_title = :title, account_number = :num, iban = :iban, bank_name = :bank,
                           instructions = :ins, active = :active, sort_order = :sort, updated_at = now()
                     WHERE id = :id AND business_id = :b AND deleted_at IS NULL
                    """, p.addValue("id", methodId));
            if (n == 0) {
                throw new NoSuchElementException("Payment method not found.");
            }
            id = methodId;
        }
        return method(businessId, id);
    }

    private Map<String, Object> method(Long businessId, Long id) {
        return methods(businessId, false).stream()
                .filter(m -> id.equals(((Number) m.get("id")).longValue())).findFirst()
                .orElseThrow(() -> new NoSuchElementException("Payment method not found."));
    }

    /** The business's own QR image for a method (e.g. its Raast or wallet merchant QR). Null file removes it. */
    @Transactional
    public Map<String, Object> setMethodQr(Long businessId, Long methodId, MultipartFile file) {
        method(businessId, methodId);
        String url = file == null ? null : files.storeQr(businessId, file);
        jdbc.update("UPDATE business_payment_methods SET qr_image_url = :u, updated_at = now() WHERE id = :id AND business_id = :b",
                jdbc.params().addValue("u", url).addValue("id", methodId).addValue("b", businessId));
        return method(businessId, methodId);
    }

    @Transactional
    public void deleteMethod(Long businessId, Long methodId) {
        jdbc.update("UPDATE business_payment_methods SET deleted_at = now() WHERE id = :id AND business_id = :b",
                jdbc.params().addValue("id", methodId).addValue("b", businessId));
    }

    private static String normaliseIban(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String v = raw.replaceAll("\\s", "").toUpperCase(Locale.ROOT);
        if (!v.matches("[A-Z]{2}\\d{2}[A-Z0-9]{10,30}")) {
            throw new IllegalArgumentException("That IBAN doesn't look right. A Pakistani IBAN looks like PK36SCBL0000001123456702.");
        }
        return v;
    }

    // ---------------------------------------------------------------- pay-when-booking settings

    public Map<String, Object> settings(Long businessId) {
        List<Map<String, Object>> rows = jdbc.jdbc().queryForList(
                "SELECT transfer_mode, pay_window_minutes FROM business_payment_settings WHERE business_id = :b",
                jdbc.params().addValue("b", businessId));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("transferMode", !onlineEnabled ? "OFF" : rows.isEmpty() ? "OPTIONAL" : rows.get(0).get("transfer_mode"));
        out.put("onlineEnabled", onlineEnabled);
        out.put("payWindowMinutes", rows.isEmpty() ? defaultPayWindow() : rows.get(0).get("pay_window_minutes"));
        return out;
    }

    @Transactional
    public Map<String, Object> saveSettings(Long businessId, Map<String, Object> body) {
        String mode = str(body.get("transferMode")) == null ? "OPTIONAL" : str(body.get("transferMode")).trim().toUpperCase(Locale.ROOT);
        if (!TRANSFER_MODES.contains(mode)) {
            throw new IllegalArgumentException("Choose off, optional or required.");
        }
        if (!onlineEnabled && !"OFF".equals(mode)) {
            throw new IllegalArgumentException("Online payment is turned off for now. Customers pay at the venue.");
        }
        int window = body.get("payWindowMinutes") instanceof Number n ? n.intValue() : defaultPayWindow();
        if (window < 15 || window > 1440) {
            throw new IllegalArgumentException("Give customers between 15 minutes and 24 hours to pay.");
        }
        if (!"OFF".equals(mode) && remoteMethods(businessId).isEmpty()) {
            throw new IllegalArgumentException("Add a bank account or wallet first, so customers know where to pay.");
        }
        jdbc.update("""
                INSERT INTO business_payment_settings (business_id, transfer_mode, pay_window_minutes, updated_at)
                VALUES (:b, :m, :w, now())
                ON CONFLICT (business_id) DO UPDATE SET transfer_mode = EXCLUDED.transfer_mode,
                       pay_window_minutes = EXCLUDED.pay_window_minutes, updated_at = now()
                """, jdbc.params().addValue("b", businessId).addValue("m", mode).addValue("w", window));
        return settings(businessId);
    }

    private List<Map<String, Object>> remoteMethods(Long businessId) {
        return methods(businessId, true).stream().filter(m -> REMOTE_METHODS.contains(String.valueOf(m.get("methodType")))).toList();
    }

    /** What the booking screen offers: pay now by transfer (and whether it is the only way), or pay at the venue. */
    public Map<String, Object> bookingOptions(Long businessId) {
        Map<String, Object> s = settings(businessId);
        boolean hasAccounts = !remoteMethods(businessId).isEmpty();
        String mode = onlineEnabled && hasAccounts ? String.valueOf(s.get("transferMode")) : "OFF";
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("transferAvailable", !"OFF".equals(mode));
        out.put("transferRequired", "REQUIRED".equals(mode));
        out.put("payWindowMinutes", s.get("payWindowMinutes"));
        out.put("methods", remoteMethods(businessId).stream().map(m -> m.get("methodType")).distinct().toList());
        return out;
    }

    /**
     * Called while a booking is created. Rejects a transfer the business doesn't take, and a pay-at-venue
     * booking when the business requires payment up front (customer self-bookings only).
     */
    public void checkBookingChoice(Long businessId, String paymentMethod, boolean bookedByCustomer) {
        Map<String, Object> o = bookingOptions(businessId);
        if ("TRANSFER".equals(paymentMethod) && !Boolean.TRUE.equals(o.get("transferAvailable"))) {
            throw new IllegalArgumentException("This business doesn't take payment by transfer when booking. Choose pay at the venue.");
        }
        if (bookedByCustomer && "VENUE".equals(paymentMethod) && Boolean.TRUE.equals(o.get("transferRequired"))) {
            throw new IllegalArgumentException("This business asks you to pay when you book. Choose pay now by transfer.");
        }
    }

    /**
     * Starts the pay window of a new transfer booking. The customer uploads the screenshot in the same booking
     * step, so nothing is sent here; the window only matters if that upload didn't arrive.
     */
    @Transactional
    public void openTransferWindow(Long bookingId) {
        jdbc.update("""
                UPDATE bookings b SET payment_due_at = now() + make_interval(mins => COALESCE(
                         (SELECT pay_window_minutes FROM business_payment_settings s WHERE s.business_id = b.business_id), :dflt))
                 WHERE b.id = :id
                """, jdbc.params().addValue("id", bookingId).addValue("dflt", defaultPayWindow()));
    }

    // ---------------------------------------------------------------- booking ticket

    private Map<String, Object> bookingRow(String where, MapSqlParameterSource params) {
        List<Map<String, Object>> rows = jdbc.jdbc().queryForList(BOOKING_SELECT + where, params);
        if (rows.isEmpty()) {
            throw new NoSuchElementException("Booking not found.");
        }
        return rows.get(0);
    }

    /** The booking pass: what was booked, where, and what is paid or still due. */
    public Map<String, Object> ticket(Map<String, Object> booking) {
        Long bookingId = ((Number) booking.get("id")).longValue();
        Long businessId = ((Number) booking.get("business_id")).longValue();
        List<Map<String, Object>> payments = payments("WHERE r.booking_id = :id", jdbc.params().addValue("id", bookingId));
        BigDecimal total = booking.get("total_price") == null ? BigDecimal.ZERO : (BigDecimal) booking.get("total_price");
        BigDecimal paid = payments.stream()
                .filter(p -> "CONFIRMED".equals(p.get("status")))
                .map(p -> (BigDecimal) p.get("amount"))
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("booking", BillingSupport.camel(booking));
        out.put("payments", payments);
        out.put("paymentMethods", methods(businessId, true));
        out.put("total", total);
        out.put("paid", paid);
        out.put("due", total.subtract(paid).max(BigDecimal.ZERO));
        out.put("pendingReview", payments.stream().anyMatch(p -> "SUBMITTED".equals(p.get("status"))));
        out.put("awaitingPayment", "PENDING".equals(booking.get("status")) && "TRANSFER".equals(booking.get("payment_method")));
        return out;
    }

    public Map<String, Object> ticketForCustomer(Long customerUserId, Long bookingId) {
        Map<String, Object> b = bookingRow(" WHERE b.id = :id AND b.deleted_at IS NULL",
                jdbc.params().addValue("id", bookingId));
        if (!customerUserId.equals(asLong(b.get("customer_user_id")))) {
            throw new AccessDeniedException("This booking belongs to another account.");
        }
        return ticket(b);
    }

    /** Staff look a ticket up by its booking code (or id) when the customer arrives. */
    public Map<String, Object> ticketForBusiness(Long businessId, String codeOrId) {
        String key = codeOrId == null ? "" : codeOrId.trim();
        var p = jdbc.params().addValue("b", businessId).addValue("code", key.toUpperCase());
        String where = " WHERE b.business_id = :b AND b.deleted_at IS NULL AND (UPPER(b.public_code) = :code";
        if (key.matches("\\d{1,18}")) {
            where += " OR b.id = :id";
            p.addValue("id", Long.parseLong(key));
        }
        return ticket(bookingRow(where + ")", p));
    }

    // ---------------------------------------------------------------- payment records

    private List<Map<String, Object>> payments(String where, MapSqlParameterSource p) {
        return BillingSupport.camel(jdbc.jdbc().queryForList("""
                SELECT r.id, r.booking_id, r.amount, r.currency, r.method_type, r.reference, r.note, r.status,
                       r.submitted_by, r.receipt_number, r.reviewed_at, r.rejection_reason, r.created_at,
                       (r.proof_key IS NOT NULL) AS has_proof,
                       b.public_code AS booking_code, b.booking_time, b.status AS booking_status, b.total_price,
                       s.name AS service_name,
                       TRIM(COALESCE(u.first_name, '') || ' ' || COALESCE(u.last_name, '')) AS customer_name
                  FROM booking_payment_records r
                  JOIN bookings b ON b.id = r.booking_id
                  LEFT JOIN LATERAL (SELECT bi.service_id, bi.staff_id FROM booking_items bi WHERE bi.booking_id = b.id ORDER BY bi.sort_order, bi.id LIMIT 1) fi ON TRUE
                  LEFT JOIN services s ON s.id = fi.service_id
                  LEFT JOIN users u ON u.id = r.customer_user_id
                """ + where + " ORDER BY r.created_at DESC", p));
    }

    public Map<String, Object> ledger(Long businessId, String status) {
        var p = jdbc.params().addValue("b", businessId);
        String where = "WHERE r.business_id = :b";
        if (status != null && !status.isBlank()) {
            where += " AND r.status = :s";
            p.addValue("s", status.trim().toUpperCase());
        }
        List<Map<String, Object>> rows = payments(where, p);
        Map<String, Object> totals = jdbc.jdbc().queryForMap("""
                SELECT COALESCE(SUM(amount) FILTER (WHERE status = 'CONFIRMED'), 0) AS confirmed_total,
                       COALESCE(SUM(amount) FILTER (WHERE status = 'CONFIRMED'
                                 AND created_at >= date_trunc('month', now())), 0) AS confirmed_this_month,
                       COUNT(*) FILTER (WHERE status = 'SUBMITTED') AS awaiting_review,
                       (SELECT COUNT(*) FROM bookings WHERE business_id = :b AND status = 'PENDING'
                           AND payment_method = 'TRANSFER' AND payment_status = 'UNPAID' AND deleted_at IS NULL) AS awaiting_payment
                  FROM booking_payment_records WHERE business_id = :b
                """, jdbc.params().addValue("b", businessId));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("summary", BillingSupport.camel(totals));
        out.put("payments", rows);
        return out;
    }

    /**
     * Customer says "I paid" with a screenshot (required) and the transaction ID (optional). Recorded as waiting
     * for the business to check its account.
     */
    @Transactional
    public Map<String, Object> customerSubmit(Long customerUserId, Long bookingId, String methodType, String amountText,
                                              String referenceText, String noteText, MultipartFile proof) {
        Map<String, Object> raw = bookingRow(" WHERE b.id = :id AND b.deleted_at IS NULL FOR UPDATE OF b",
                jdbc.params().addValue("id", bookingId));
        if (!customerUserId.equals(asLong(raw.get("customer_user_id")))) {
            throw new AccessDeniedException("This booking belongs to another account.");
        }
        String status = String.valueOf(raw.get("status")).toUpperCase();
        if (status.startsWith("CANCEL") || "REJECTED".equals(status) || "NO_SHOW".equals(status)) {
            throw new IllegalStateException("This booking was cancelled, so it cannot take a payment.");
        }
        String method = BillingSupport.method(methodType);
        if (!REMOTE_METHODS.contains(method)) {
            throw new IllegalArgumentException("Cash and card at the venue are recorded by the business when you pay.");
        }
        BigDecimal amount = BillingSupport.money(decimal(amountText));
        Long businessId = asLong(raw.get("business_id"));
        Map<String, Object> counts = jdbc.jdbc().queryForMap("""
                SELECT COUNT(*) FILTER (WHERE status = 'SUBMITTED') AS waiting, COUNT(*) AS total
                  FROM booking_payment_records WHERE booking_id = :id AND submitted_by = 'CUSTOMER'
                """, jdbc.params().addValue("id", bookingId));
        if (((Number) counts.get("waiting")).intValue() > 0) {
            throw new IllegalStateException(raw.get("business_name") + " is still checking your last payment. Wait for their answer before sending another.");
        }
        if (((Number) counts.get("total")).intValue() >= MAX_CUSTOMER_UPLOADS) {
            throw new IllegalStateException("You've sent the most payments allowed for one booking. Contact " + raw.get("business_name") + " directly.");
        }
        PaymentFiles.Stored stored = files.storeProof(bookingId, proof);
        String reference = BillingSupport.trimmed(referenceText, 120);
        Long id = jdbc.insert("""
                INSERT INTO booking_payment_records
                    (booking_id, business_id, customer_user_id, amount, currency, method_type, reference, note, status,
                     submitted_by, proof_key, proof_content_type)
                VALUES (:bk, :b, :c, :amt, :cur, :m, :ref, :note, 'SUBMITTED', 'CUSTOMER', :pk, :pt) RETURNING id
                """, jdbc.params().addValue("bk", bookingId).addValue("b", businessId).addValue("c", customerUserId)
                .addValue("amt", amount).addValue("cur", currency(raw)).addValue("m", method)
                .addValue("ref", reference).addValue("note", BillingSupport.trimmed(noteText, 500))
                .addValue("pk", stored.key()).addValue("pt", stored.contentType()));
        // A transfer booking keeps its slot while the business checks the screenshot.
        jdbc.update("""
                UPDATE bookings SET payment_status = 'PROOF_SUBMITTED', payment_due_at = NULL, updated_at = now()
                 WHERE id = :id AND status = 'PENDING' AND payment_method = 'TRANSFER'
                """, jdbc.params().addValue("id", bookingId));

        String cur = currency(raw);
        String what = cur + " " + amount.toPlainString() + " by " + methodLabel(method)
                + (reference == null ? "" : " (transaction ID " + reference + ")");
        support.notifyUsers(support.businessMemberIds(businessId), "PAYMENT_SUBMITTED", "Payment to check",
                raw.get("customer_name") + " sent " + what + " for booking " + raw.get("public_code")
                        + ". Look at the screenshot, check your account, then confirm it in Payments.", id);
        for (String to : memberEmails(businessId)) {
            mail.sendNoticeEmail(to, "Payment to check: " + raw.get("public_code"), "A customer sent a payment",
                    List.of(raw.get("customer_name") + " says they paid " + what + ".",
                            "Booking " + raw.get("public_code") + ": " + raw.get("service_name") + " on " + time(raw.get("booking_time")) + ".",
                            "Open Payments to see the screenshot, check that the money reached your account, then confirm or reject it."),
                    "Check the payment", "/business/payments");
        }
        mail.sendNoticeEmail(str(raw.get("customer_email")), "We sent your payment to " + raw.get("business_name"),
                "Payment screenshot received",
                List.of("Hi " + firstName(raw) + ",",
                        "Your payment of " + what + " for booking " + raw.get("public_code") + " was sent to "
                                + raw.get("business_name") + " to check.",
                        "You'll get an email as soon as they confirm it."),
                "View booking", "/profile/bookings/" + bookingId);
        return ticketForCustomer(customerUserId, bookingId);
    }

    /** Business records money it received itself (cash at the counter, a transfer it already sees). */
    @Transactional
    public Map<String, Object> businessRecord(Long businessId, Long actorUserId, Long bookingId, Map<String, Object> body) {
        Map<String, Object> b = bookingRow(" WHERE b.id = :id AND b.business_id = :b AND b.deleted_at IS NULL",
                jdbc.params().addValue("id", bookingId).addValue("b", businessId));
        String method = BillingSupport.method(str(body.get("methodType")));
        BigDecimal amount = BillingSupport.money(decimal(body.get("amount")));
        String receipt = support.nextNumber("receipt_number_seq", "RCT");
        Long id = jdbc.insert("""
                INSERT INTO booking_payment_records
                    (booking_id, business_id, customer_user_id, amount, currency, method_type, reference, note, status,
                     submitted_by, receipt_number, reviewed_by_user_id, reviewed_at)
                VALUES (:bk, :b, :c, :amt, :cur, :m, :ref, :note, 'CONFIRMED', 'BUSINESS', :rcpt, :u, now()) RETURNING id
                """, jdbc.params().addValue("bk", bookingId).addValue("b", businessId)
                .addValue("c", b.get("customer_user_id")).addValue("amt", amount)
                .addValue("cur", currency(b)).addValue("m", method)
                .addValue("ref", BillingSupport.trimmed(str(body.get("reference")), 120))
                .addValue("note", BillingSupport.trimmed(str(body.get("note")), 500))
                .addValue("rcpt", receipt).addValue("u", actorUserId));
        refreshBookingStatus(bookingId);
        boolean finalised = finaliseIfPaid(bookingId, actorUserId);
        if (!finalised) {
            notifyReceipt(asLong(b.get("customer_user_id")), id, receipt, b);
        }
        return receipt(id);
    }

    @Transactional
    public Map<String, Object> review(Long businessId, Long actorUserId, Long recordId, boolean confirm, String reason) {
        Map<String, Object> rec = jdbc.jdbc().queryForList(
                "SELECT * FROM booking_payment_records WHERE id = :id AND business_id = :b FOR UPDATE",
                jdbc.params().addValue("id", recordId).addValue("b", businessId)).stream().findFirst()
                .orElseThrow(() -> new NoSuchElementException("Payment not found."));
        if (!"SUBMITTED".equals(rec.get("status"))) {
            throw new IllegalStateException("This payment was already " + String.valueOf(rec.get("status")).toLowerCase() + ".");
        }
        Long bookingId = asLong(rec.get("booking_id"));
        Long customerId = asLong(rec.get("customer_user_id"));
        if (confirm) {
            String receipt = support.nextNumber("receipt_number_seq", "RCT");
            jdbc.update("""
                    UPDATE booking_payment_records SET status = 'CONFIRMED', receipt_number = :r,
                           reviewed_by_user_id = :u, reviewed_at = now() WHERE id = :id
                    """, jdbc.params().addValue("r", receipt).addValue("u", actorUserId).addValue("id", recordId));
            refreshBookingStatus(bookingId);
            if (!finaliseIfPaid(bookingId, actorUserId)) {
                Map<String, Object> b = bookingRow(" WHERE b.id = :id", jdbc.params().addValue("id", bookingId));
                notifyReceipt(customerId, recordId, receipt, b);
                // Money that arrived for a booking already cancelled has to go back.
                if (String.valueOf(b.get("status")).toUpperCase().startsWith("CANCEL")) {
                    markRefundDue(bookingId, BigDecimal.ZERO);
                }
            }
        } else {
            String why = BillingSupport.trimmed(reason, 500);
            if (why == null) {
                throw new IllegalArgumentException("Tell the customer why the payment could not be matched.");
            }
            jdbc.update("""
                    UPDATE booking_payment_records SET status = 'REJECTED', rejection_reason = :why,
                           reviewed_by_user_id = :u, reviewed_at = now() WHERE id = :id
                    """, jdbc.params().addValue("why", why).addValue("u", actorUserId).addValue("id", recordId));
            // A transfer booking gets a fresh pay window to send the right payment, unless another one is still being checked.
            jdbc.update("""
                    UPDATE bookings b SET payment_status = 'UNPAID', updated_at = now(),
                           payment_due_at = now() + make_interval(mins => COALESCE(
                               (SELECT pay_window_minutes FROM business_payment_settings s WHERE s.business_id = b.business_id), :dflt))
                     WHERE b.id = :id AND b.status = 'PENDING' AND b.payment_method = 'TRANSFER'
                       AND b.payment_status = 'PROOF_SUBMITTED'
                       AND NOT EXISTS (SELECT 1 FROM booking_payment_records r WHERE r.booking_id = b.id AND r.status = 'SUBMITTED')
                    """, jdbc.params().addValue("id", bookingId).addValue("dflt", defaultPayWindow()));
            Map<String, Object> b = bookingRow(" WHERE b.id = :id", jdbc.params().addValue("id", bookingId));
            Object due = b.get("payment_due_at");
            String retry = due == null ? "" : " Upload the correct payment by " + time(due) + " to keep your slot.";
            if (customerId != null) {
                support.notifyUsers(List.of(customerId), "PAYMENT_REJECTED", "Payment not confirmed",
                        b.get("business_name") + " could not match your payment for booking " + b.get("public_code")
                                + ": " + why + retry, recordId);
            }
            mail.sendNoticeEmail(str(b.get("customer_email")), "Your payment could not be confirmed - " + b.get("business_name"),
                    "Payment not confirmed",
                    List.of("Hi " + firstName(b) + ",",
                            b.get("business_name") + " checked your payment for booking " + b.get("public_code")
                                    + " and could not match it.",
                            "Their note: " + why,
                            "Check the details and upload the payment again, or contact the business." + retry),
                    "Open booking", "/profile/bookings/" + bookingId);
        }
        return receipt(recordId);
    }

    /** Keep the booking's payment flag in step with confirmed payments. */
    private void refreshBookingStatus(Long bookingId) {
        jdbc.update("""
                UPDATE bookings b SET payment_status = CASE
                         WHEN paid.total >= COALESCE(b.total_price, 0) AND paid.total > 0 THEN 'PAID'
                         WHEN paid.total > 0 THEN 'PARTIALLY_PAID'
                         ELSE b.payment_status END,
                       updated_at = now()
                  FROM (SELECT COALESCE(SUM(amount), 0) AS total FROM booking_payment_records
                         WHERE booking_id = :id AND status = 'CONFIRMED') paid
                 WHERE b.id = :id
                """, jdbc.params().addValue("id", bookingId));
    }

    /**
     * A transfer booking waiting for payment becomes CONFIRMED once confirmed payments cover its price.
     * Emails and notifies the customer and the business. Returns true when it confirmed the booking.
     */
    private boolean finaliseIfPaid(Long bookingId, Long actorUserId) {
        int n = jdbc.update("""
                UPDATE bookings SET status = 'CONFIRMED', payment_due_at = NULL, updated_at = now()
                 WHERE id = :id AND status = 'PENDING' AND payment_method = 'TRANSFER' AND payment_status = 'PAID'
                """, jdbc.params().addValue("id", bookingId));
        if (n == 0) {
            return false;
        }
        jdbc.update("""
                INSERT INTO booking_status_history (booking_id, from_status, to_status, changed_by_user_id, reason, created_at)
                VALUES (:id, 'PENDING', 'CONFIRMED', :u, 'PAYMENT_CONFIRMED', now())
                """, jdbc.params().addValue("id", bookingId).addValue("u", actorUserId));
        Map<String, Object> b = bookingRow(" WHERE b.id = :id", jdbc.params().addValue("id", bookingId));
        String receipts = String.join(", ", jdbc.jdbc().queryForList(
                "SELECT receipt_number FROM booking_payment_records WHERE booking_id = :id AND status = 'CONFIRMED' AND receipt_number IS NOT NULL ORDER BY id",
                jdbc.params().addValue("id", bookingId), String.class));
        String when = time(b.get("booking_time"));
        String where = b.get("branch_name") == null ? String.valueOf(b.get("business_name"))
                : b.get("business_name") + ", " + b.get("branch_name");
        Long customerId = asLong(b.get("customer_user_id"));
        if (customerId != null) {
            support.notifyUsers(List.of(customerId), "BOOKING_CONFIRMED", "Booking confirmed",
                    b.get("business_name") + " confirmed your payment. Your " + b.get("service_name") + " on " + when
                            + " is booked. Receipt " + receipts + ".", bookingId);
        }
        mail.sendNoticeEmail(str(b.get("customer_email")), "Booking confirmed - " + b.get("business_name"),
                "Your booking is confirmed",
                List.of("Hi " + firstName(b) + ",",
                        b.get("business_name") + " received your payment of " + money(b) + ".",
                        "Service: " + b.get("service_name") + (blank(b.get("staff_name")) ? "" : " with " + b.get("staff_name")),
                        "When: " + when,
                        "Where: " + where + (b.get("branch_address") == null ? "" : " (" + b.get("branch_address") + ")"),
                        "Booking code: " + b.get("public_code") + ". Receipt: " + receipts + ".",
                        "Show your booking code when you arrive."),
                "View booking and receipt", "/profile/bookings/" + bookingId);
        Long businessId = asLong(b.get("business_id"));
        support.notifyUsers(support.businessMemberIds(businessId), "BOOKING_CONFIRMED", "Paid booking confirmed",
                b.get("customer_name") + "'s booking " + b.get("public_code") + " on " + when + " is paid and confirmed.", bookingId);
        for (String to : memberEmails(businessId)) {
            mail.sendNoticeEmail(to, "Booking confirmed: " + b.get("public_code"), "Paid booking confirmed",
                    List.of(b.get("customer_name") + " paid " + money(b) + " and the booking is now confirmed.",
                            "Service: " + b.get("service_name") + (blank(b.get("staff_name")) ? "" : " with " + b.get("staff_name")),
                            "When: " + when,
                            "Receipt: " + receipts + "."),
                    "Open bookings", "/business/bookings");
        }
        return true;
    }

    /** Releases transfer bookings nobody paid for within the pay window. Run by a scheduled job. */
    @Transactional
    public int expireUnpaidTransfers() {
        List<Map<String, Object>> released = jdbc.jdbc().queryForList("""
                UPDATE bookings SET status = 'CANCELLED', payment_status = 'EXPIRED', payment_due_at = NULL, updated_at = now()
                 WHERE deleted_at IS NULL AND status = 'PENDING' AND payment_method = 'TRANSFER'
                   AND payment_status = 'UNPAID' AND payment_due_at < now()
                RETURNING id
                """, jdbc.params());
        for (Map<String, Object> row : released) {
            Long id = asLong(row.get("id"));
            try {
                jdbc.update("""
                        INSERT INTO booking_status_history (booking_id, from_status, to_status, reason, created_at)
                        VALUES (:id, 'PENDING', 'CANCELLED', 'PAYMENT_NOT_RECEIVED', now())
                        """, jdbc.params().addValue("id", id));
                Map<String, Object> b = bookingRow(" WHERE b.id = :id", jdbc.params().addValue("id", id));
                Long customerId = asLong(b.get("customer_user_id"));
                if (customerId != null) {
                    support.notifyUsers(List.of(customerId), "BOOKING_RELEASED", "Booking released",
                            "No payment was uploaded in time, so your booking " + b.get("public_code") + " at "
                                    + b.get("business_name") + " was released. You can book again.", id);
                }
                mail.sendNoticeEmail(str(b.get("customer_email")), "Booking released - " + b.get("business_name"),
                        "Your slot was released",
                        List.of("Hi " + firstName(b) + ",",
                                "We didn't receive a payment screenshot for booking " + b.get("public_code") + " ("
                                        + b.get("service_name") + " on " + time(b.get("booking_time")) + ") in time, so the slot was released.",
                                "If you already paid, contact " + b.get("business_name") + " with your transaction details."),
                        "Book again", b.get("business_slug") == null ? "/explore" : "/b/" + b.get("business_slug"));
            } catch (RuntimeException e) {
                log.warn("Could not finish releasing booking {}: {}", id, e.getMessage());
            }
        }
        return released.size();
    }

    // ---------------------------------------------------------------- refunds (sent by the business itself)

    /**
     * A paid booking was cancelled: the business owes the customer what they paid, minus {@code keep}
     * (a late-cancellation fee). Recorded so it shows on the business's Payments page until marked refunded.
     */
    @Transactional
    public void markRefundDue(Long bookingId, BigDecimal keep) {
        BigDecimal paid = jdbc.jdbc().queryForObject("""
                SELECT COALESCE(SUM(amount), 0) FROM booking_payment_records WHERE booking_id = :id AND status = 'CONFIRMED'
                """, jdbc.params().addValue("id", bookingId), BigDecimal.class);
        BigDecimal due = (paid == null ? BigDecimal.ZERO : paid).subtract(keep == null ? BigDecimal.ZERO : keep);
        if (due.signum() <= 0) {
            return;
        }
        int n = jdbc.update("""
                UPDATE bookings SET refund_due_amount = :due, refund_due_at = now(), updated_at = now()
                 WHERE id = :id AND refunded_at IS NULL
                """, jdbc.params().addValue("due", due.setScale(2, java.math.RoundingMode.HALF_UP)).addValue("id", bookingId));
        if (n == 0) {
            return;
        }
        Map<String, Object> b = bookingRow(" WHERE b.id = :id", jdbc.params().addValue("id", bookingId));
        String amount = currency(b) + " " + due.stripTrailingZeros().toPlainString();
        Long businessId = asLong(b.get("business_id"));
        support.notifyUsers(support.businessMemberIds(businessId), "REFUND_DUE", "Refund to send",
                "Booking " + b.get("public_code") + " was cancelled after " + b.get("customer_name") + " paid. Send them "
                        + amount + " and mark it refunded in Payments.", bookingId);
        for (String to : memberEmails(businessId)) {
            mail.sendNoticeEmail(to, "Refund to send: " + b.get("public_code"), "A paid booking was cancelled",
                    List.of(b.get("customer_name") + "'s booking " + b.get("public_code") + " (" + b.get("service_name") + ", "
                                    + time(b.get("booking_time")) + ") was cancelled after they paid.",
                            "Send " + amount + " back to them, then mark it refunded on your Payments page."),
                    "Open Payments", "/business/payments");
        }
        Long customerId = asLong(b.get("customer_user_id"));
        if (customerId != null) {
            support.notifyUsers(List.of(customerId), "REFUND_DUE", "Refund on its way",
                    b.get("business_name") + " will send you " + amount + " for cancelled booking " + b.get("public_code") + ".", bookingId);
        }
        mail.sendNoticeEmail(str(b.get("customer_email")), "Your refund - " + b.get("business_name"), "Refund on its way",
                java.util.Arrays.asList("Hi " + firstName(b) + ",",
                        "Your booking " + b.get("public_code") + " was cancelled. " + b.get("business_name") + " will send you " + amount + ".",
                        keep != null && keep.signum() > 0 ? "A late-cancellation fee of " + currency(b) + " "
                                + keep.stripTrailingZeros().toPlainString() + " was kept, as in their cancellation policy." : null,
                        "Contact " + b.get("business_name") + " if it hasn't arrived in a few days."),
                "View booking", "/profile/bookings/" + bookingId);
    }

    /** Cancelled, paid bookings whose money the business still has to send back. */
    public List<Map<String, Object>> refundsDue(Long businessId) {
        return BillingSupport.camel(jdbc.jdbc().queryForList("""
                SELECT b.id AS booking_id, b.public_code AS booking_code, b.booking_time, b.refund_due_amount AS amount,
                       b.currency, b.refund_due_at, s.name AS service_name,
                       TRIM(COALESCE(u.first_name, '') || ' ' || COALESCE(u.last_name, '')) AS customer_name,
                       u.phone_number AS customer_phone,
                       (SELECT r.method_type FROM booking_payment_records r WHERE r.booking_id = b.id AND r.status = 'CONFIRMED'
                         ORDER BY r.id DESC LIMIT 1) AS method_type
                  FROM bookings b
                  LEFT JOIN LATERAL (SELECT bi.service_id FROM booking_items bi WHERE bi.booking_id = b.id ORDER BY bi.sort_order, bi.id LIMIT 1) fi ON TRUE
                  LEFT JOIN services s ON s.id = fi.service_id
                  LEFT JOIN users u ON u.id = b.customer_user_id
                 WHERE b.business_id = :b AND b.refund_due_amount > 0 AND b.refunded_at IS NULL AND b.deleted_at IS NULL
                 ORDER BY b.refund_due_at
                """, jdbc.params().addValue("b", businessId)));
    }

    /** The business sent the money back. */
    @Transactional
    public void markRefunded(Long businessId, Long bookingId, String reference) {
        int n = jdbc.update("""
                UPDATE bookings SET refunded_at = now(), refund_reference = :ref, payment_status = 'REFUNDED', updated_at = now()
                 WHERE id = :id AND business_id = :b AND refund_due_amount > 0 AND refunded_at IS NULL
                """, jdbc.params().addValue("ref", BillingSupport.trimmed(reference, 120)).addValue("id", bookingId).addValue("b", businessId));
        if (n == 0) {
            throw new IllegalStateException("This refund was already marked as sent.");
        }
        Map<String, Object> b = jdbc.jdbc().queryForList(BOOKING_SELECT
                + " WHERE b.id = :id", jdbc.params().addValue("id", bookingId)).get(0);
        String amount = currency(b) + " " + ((BigDecimal) b.get("refund_due_amount")).stripTrailingZeros().toPlainString();
        Long customerId = asLong(b.get("customer_user_id"));
        if (customerId != null) {
            support.notifyUsers(List.of(customerId), "REFUND_SENT", "Refund sent",
                    b.get("business_name") + " sent your refund of " + amount + " for booking " + b.get("public_code") + ".", bookingId);
        }
        mail.sendNoticeEmail(str(b.get("customer_email")), "Refund sent - " + b.get("business_name"), "Your refund was sent",
                java.util.Arrays.asList("Hi " + firstName(b) + ",",
                        b.get("business_name") + " says they sent you " + amount + " for cancelled booking " + b.get("public_code") + ".",
                        reference == null || reference.isBlank() ? null : "Their reference: " + reference.trim(),
                        "If it hasn't arrived, contact " + b.get("business_name") + "."),
                "View booking", "/profile/bookings/" + bookingId);
    }

    private void notifyReceipt(Long customerId, Long recordId, String receipt, Map<String, Object> booking) {
        if (customerId == null) {
            return;
        }
        support.notifyUsers(List.of(customerId), "PAYMENT_CONFIRMED", "Payment received",
                booking.get("business_name") + " confirmed your payment for booking " + booking.get("public_code")
                        + ". Receipt " + receipt + " is in your booking.", recordId);
        mail.sendNoticeEmail(str(booking.get("customer_email")), "Payment received - " + booking.get("business_name"),
                "Payment confirmed",
                List.of("Hi " + firstName(booking) + ",",
                        booking.get("business_name") + " confirmed your payment for booking " + booking.get("public_code") + ".",
                        "Receipt " + receipt + " is in your booking."),
                "View receipt", "/profile/bookings/" + booking.get("id"));
    }

    // ---------------------------------------------------------------- screenshots

    /** The payment screenshot, for the customer who sent it or the business it was sent to. */
    public PaymentFiles.Loaded proof(Long recordId, Long customerUserId, Long businessId) {
        Map<String, Object> r = jdbc.jdbc().queryForList(
                "SELECT customer_user_id, business_id, proof_key, proof_content_type FROM booking_payment_records WHERE id = :id",
                jdbc.params().addValue("id", recordId)).stream().findFirst()
                .orElseThrow(() -> new NoSuchElementException("Payment not found."));
        boolean mine = customerUserId != null && customerUserId.equals(asLong(r.get("customer_user_id")));
        boolean ours = businessId != null && businessId.equals(asLong(r.get("business_id")));
        if (!mine && !ours) {
            throw new AccessDeniedException("You cannot view this screenshot.");
        }
        return files.loadProof(str(r.get("proof_key")), str(r.get("proof_content_type")));
    }

    // ---------------------------------------------------------------- receipts

    public Map<String, Object> receipt(Long recordId) {
        List<Map<String, Object>> rows = jdbc.jdbc().queryForList("""
                SELECT r.id, r.receipt_number, r.amount, r.currency, r.method_type, r.reference, r.note, r.status,
                       r.submitted_by, r.reviewed_at, r.rejection_reason, r.created_at, r.business_id, r.customer_user_id,
                       b.id AS booking_id, b.public_code AS booking_code, b.booking_time, b.total_price,
                       bz.name AS business_name, bz.phone AS business_phone, br.address AS branch_address,
                       s.name AS service_name,
                       TRIM(COALESCE(u.first_name, '') || ' ' || COALESCE(u.last_name, '')) AS customer_name,
                       u.email AS customer_email
                  FROM booking_payment_records r
                  JOIN bookings b ON b.id = r.booking_id
                  JOIN businesses bz ON bz.id = r.business_id
                  LEFT JOIN branches br ON br.id = b.branch_id
                  LEFT JOIN LATERAL (SELECT bi.service_id, bi.staff_id FROM booking_items bi WHERE bi.booking_id = b.id ORDER BY bi.sort_order, bi.id LIMIT 1) fi ON TRUE
                  LEFT JOIN services s ON s.id = fi.service_id
                  LEFT JOIN users u ON u.id = r.customer_user_id
                 WHERE r.id = :id
                """, jdbc.params().addValue("id", recordId));
        if (rows.isEmpty()) {
            throw new NoSuchElementException("Receipt not found.");
        }
        return BillingSupport.camel(rows.get(0));
    }

    /** A receipt is visible to the customer it was issued to and to the business that issued it. */
    public Map<String, Object> receiptFor(Long recordId, Long customerUserId, Long businessId) {
        Map<String, Object> r = receipt(recordId);
        boolean mine = customerUserId != null && customerUserId.equals(asLong(r.get("customerUserId")));
        boolean ours = businessId != null && businessId.equals(asLong(r.get("businessId")));
        if (!mine && !ours) {
            throw new AccessDeniedException("You cannot view this receipt.");
        }
        return r;
    }

    // ---------------------------------------------------------------- helpers

    private List<String> memberEmails(Long businessId) {
        List<Long> ids = support.businessMemberIds(businessId);
        if (ids.isEmpty()) {
            return List.of();
        }
        return new ArrayList<>(jdbc.jdbc().queryForList(
                "SELECT DISTINCT email FROM users WHERE id IN (:ids) AND email IS NOT NULL AND deleted_at IS NULL",
                jdbc.params().addValue("ids", ids), String.class));
    }

    static String methodLabel(String method) {
        return switch (method) {
            case "JAZZCASH" -> "JazzCash";
            case "EASYPAISA" -> "Easypaisa";
            case "BANK_TRANSFER" -> "bank transfer";
            case "RAAST" -> "Raast";
            default -> method.replace('_', ' ').toLowerCase(Locale.ROOT);
        };
    }

    private static String time(Object value) {
        if (value instanceof Timestamp t) {
            return WHEN.format(t.toLocalDateTime());
        }
        if (value instanceof java.time.OffsetDateTime o) {
            return WHEN.format(o.atZoneSameInstant(java.time.ZoneId.systemDefault()).toLocalDateTime());
        }
        return value == null ? "" : String.valueOf(value);
    }

    private static String money(Map<String, Object> booking) {
        Object p = booking.get("total_price");
        BigDecimal v = p instanceof BigDecimal d ? d : BigDecimal.ZERO;
        return currency(booking) + " " + v.stripTrailingZeros().toPlainString();
    }

    private static String firstName(Map<String, Object> booking) {
        String n = str(booking.get("customer_name"));
        if (n == null || n.isBlank()) {
            return "there";
        }
        return n.trim().split("\\s+")[0];
    }

    private static boolean blank(Object o) {
        return o == null || String.valueOf(o).isBlank();
    }

    private static String currency(Map<String, Object> booking) {
        Object c = booking.get("currency");
        return c == null ? "PKR" : String.valueOf(c).trim();
    }

    private static String str(Object o) {
        return o == null ? null : String.valueOf(o);
    }

    private static Long asLong(Object o) {
        return o instanceof Number n ? n.longValue() : null;
    }

    private static BigDecimal decimal(Object o) {
        if (o == null || String.valueOf(o).isBlank()) {
            return null;
        }
        try {
            return new BigDecimal(String.valueOf(o).replace(",", "").trim());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("Enter the amount as a number.");
        }
    }
}
