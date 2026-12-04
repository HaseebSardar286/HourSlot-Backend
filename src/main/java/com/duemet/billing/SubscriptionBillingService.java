package com.duemet.billing;

import com.duemet.organization.model.Organization;
import com.duemet.organization.services.EntitlementService;
import com.duemet.shared.jdbc.JdbcSupport;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Set;

/**
 * Plan invoices. Businesses pay Duemet directly (bank, wallet); the owner reports the payment and a super
 * admin confirms it, which activates the plan for the paid period. Nothing is charged on the platform.
 */
@Service
public class SubscriptionBillingService {

    @org.springframework.beans.factory.annotation.Autowired
    @org.springframework.context.annotation.Lazy
    private com.duemet.organization.services.PlanLimitService planLimits;

    private static final Logger log = LogManager.getLogger(SubscriptionBillingService.class);
    private static final Set<Integer> TERMS = Set.of(1, 3, 6, 12);
    private static final int DUE_DAYS = 7;
    private static final int RENEWAL_NOTICE_DAYS = 5;
    private static final int GRACE_DAYS = 7;
    private static final java.time.ZoneId PK = java.time.ZoneId.of("Asia/Karachi");

    private static final String INVOICE_SELECT = """
            SELECT i.id, i.invoice_number, i.request_number, i.organization_id, o.name AS organization_name, i.plan_id,
                   p.code AS plan_code, p.name AS plan_name, i.months, i.period_start, i.period_end, i.amount,
                   i.currency, i.status, i.due_date, i.payment_method, i.payment_reference, i.payment_note, i.payer_name, i.payer_account,
                   i.submitted_at, i.paid_at, i.admin_note, i.created_at, i.provisional_state, i.provisional_until,
                   (i.rejected_at IS NOT NULL) AS was_rejected, (i.proof_key IS NOT NULL) AS has_proof,
                   (SELECT b.name FROM businesses b WHERE b.organization_id = i.organization_id ORDER BY b.id LIMIT 1) AS business_name,
                   (SELECT u.email FROM organization_members om JOIN users u ON u.id = om.user_id
                     WHERE om.organization_id = i.organization_id AND om.deleted_at IS NULL ORDER BY om.id LIMIT 1) AS billing_email
              FROM subscription_invoices i
              JOIN organizations o ON o.id = i.organization_id
              JOIN subscription_plans p ON p.id = i.plan_id
            """;

    private final BillingSupport support;
    private final JdbcSupport jdbc;
    private final EntitlementService entitlements;
    private final SafepayClient safepay;
    private final org.springframework.context.ApplicationEventPublisher events;

    /** Days a bank/wallet plan stays on while a super admin verifies the payment. */
    /** Days a bank/wallet plan stays on while the payment is verified; unverified after this, it switches off. */
    @Value("${duemet.billing.provisional-days:5}") private int provisionalDays;
    /** One-tap card payment (Safepay). Off: businesses pay by bank or wallet and upload a screenshot. */
    @Value("${duemet.billing.card-enabled:false}") private boolean cardEnabled;

    @org.springframework.beans.factory.annotation.Autowired
    private GatewaySettingsService settings;
    @org.springframework.beans.factory.annotation.Autowired
    private PaymentFiles files;

    public boolean cardEnabled() {
        return cardEnabled;
    }

    /** Payee fields an admin can edit (Admin → Billing → Duemet's payment details). */
    private static final List<String> PAYEE_FIELDS = List.of(
            "accountTitle", "bankName", "accountNumber", "iban", "raast", "jazzcash", "easypaisa", "instructions", "qrImageUrl");

    private String payeeValue(String field, String envValue) {
        String saved = settings == null ? null : settings.get("payee." + field);
        return saved != null ? saved : blank(envValue);
    }

    /** Published after a bank/wallet payment moves a business to a plan other than its card subscription's. */
    public record BankPlanSwitched(Long organizationId, Long planId) {}

    @Value("${app.billing.payee.account-title:}") private String payeeTitle;
    @Value("${app.billing.payee.bank-name:}") private String payeeBank;
    @Value("${app.billing.payee.account-number:}") private String payeeAccount;
    @Value("${app.billing.payee.iban:}") private String payeeIban;
    @Value("${app.billing.payee.jazzcash:}") private String payeeJazzcash;
    @Value("${app.billing.payee.easypaisa:}") private String payeeEasypaisa;
    @Value("${app.billing.payee.instructions:}") private String payeeInstructions;
    @Value("${app.billing.company-name:Duemet}") private String companyName;
    @Value("${app.billing.company-address:}") private String companyAddress;
    @Value("${app.billing.company-email:}") private String companyEmail;

    public SubscriptionBillingService(BillingSupport support, EntitlementService entitlements, SafepayClient safepay,
                                      org.springframework.context.ApplicationEventPublisher events) {
        this.support = support;
        this.jdbc = support.jdbc();
        this.entitlements = entitlements;
        this.safepay = safepay;
        this.events = events;
    }

    /** Where businesses send plan payments, plus the seller details printed on invoices. */
    public Map<String, Object> payee() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("companyName", companyName);
        m.put("companyAddress", blank(companyAddress));
        m.put("companyEmail", blank(companyEmail));
        // Saved on the admin page first; the server config file is only a fallback.
        m.put("accountTitle", payeeValue("accountTitle", payeeTitle));
        m.put("bankName", payeeValue("bankName", payeeBank));
        m.put("accountNumber", payeeValue("accountNumber", payeeAccount));
        m.put("iban", payeeValue("iban", payeeIban));
        m.put("raast", payeeValue("raast", null));
        m.put("jazzcash", payeeValue("jazzcash", payeeJazzcash));
        m.put("easypaisa", payeeValue("easypaisa", payeeEasypaisa));
        m.put("instructions", payeeValue("instructions", payeeInstructions));
        m.put("qrImageUrl", payeeValue("qrImageUrl", null));
        m.put("configured", m.get("accountNumber") != null || m.get("iban") != null || m.get("raast") != null
                || m.get("jazzcash") != null || m.get("easypaisa") != null || m.get("qrImageUrl") != null);
        return m;
    }

    /** Admin: save Duemet's payment details. Empty fields are removed. */
    public Map<String, Object> savePayee(Map<String, Object> body, Long adminUserId) {
        for (String field : PAYEE_FIELDS) {
            if (!body.containsKey(field) || "qrImageUrl".equals(field)) {
                continue;
            }
            String v = BillingSupport.trimmed(body.get(field) == null ? null : String.valueOf(body.get(field)),
                    "instructions".equals(field) ? 600 : 120);
            settings.putPlain("payee." + field, v, adminUserId);
        }
        return payee();
    }

    /** Admin: upload (or with null, remove) Duemet's payment QR image. */
    public Map<String, Object> savePayeeQr(org.springframework.web.multipart.MultipartFile file, Long adminUserId) {
        settings.putPlain("payee.qrImageUrl", file == null ? null : files.storePayeeQr(file), adminUserId);
        return payee();
    }

    /** The payment screenshot of one plan payment (owner of that organisation, or admin with orgId null). */
    public PaymentFiles.Loaded proof(Long orgId, Long invoiceId) {
        Map<String, Object> row = jdbc.jdbc().queryForList("""
                SELECT proof_key, proof_type FROM subscription_invoices
                 WHERE id = :id AND (CAST(:o AS BIGINT) IS NULL OR organization_id = :o)
                """, jdbc.params().addValue("id", invoiceId).addValue("o", orgId)).stream().findFirst()
                .orElseThrow(() -> new NoSuchElementException("Invoice not found."));
        return files.loadProof((String) row.get("proof_key"), (String) row.get("proof_type"));
    }

    public Map<String, Object> overview(Organization org) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("plan", entitlements.snapshot(org));
        out.put("subscription", BillingSupport.camel(jdbc.jdbc().queryForList("""
                SELECT s.status, s.current_period_start, s.current_period_end, p.code AS plan_code, p.name AS plan_name,
                       s.auto_renew, s.safepay_status, s.complimentary, s.admin_note
                  FROM organization_subscriptions s JOIN subscription_plans p ON p.id = s.plan_id
                 WHERE s.organization_id = :o ORDER BY s.id DESC LIMIT 1
                """, jdbc.params().addValue("o", org.getId()))).stream().findFirst().orElse(Map.of()));
        out.put("plans", BillingSupport.camel(jdbc.jdbc().queryForList("""
                SELECT id, code, name, price, yearly_price, description, highlight, currency, billing_interval,
                       (:on AND safepay_plan_id IS NOT NULL AND safepay_plan_id <> '') AS card_ready
                  FROM subscription_plans
                 WHERE is_active = TRUE ORDER BY sort_order
                """, jdbc.params().addValue("on", cardEnabled && safepay.enabled()))));
        out.put("cardEnabled", cardEnabled && safepay.enabled());
        out.put("provisionalDays", provisionalDays);
        out.put("invoices", invoices("WHERE i.organization_id = :o", jdbc.params().addValue("o", org.getId())));
        out.put("payee", payee());
        out.put("terms", List.of(1, 3, 6, 12));
        return out;
    }

    private List<Map<String, Object>> invoices(String where, org.springframework.jdbc.core.namedparam.MapSqlParameterSource p) {
        return BillingSupport.camel(jdbc.jdbc().queryForList(INVOICE_SELECT + where + " ORDER BY i.created_at DESC", p));
    }

    public Map<String, Object> invoice(Long id) {
        List<Map<String, Object>> rows = invoices("WHERE i.id = :id", jdbc.params().addValue("id", id));
        if (rows.isEmpty()) {
            throw new NoSuchElementException("Invoice not found.");
        }
        Map<String, Object> inv = rows.get(0);
        inv.put("payee", payee());
        return inv;
    }

    public Map<String, Object> invoiceForOrg(Long orgId, Long invoiceId) {
        Map<String, Object> inv = invoice(invoiceId);
        if (!orgId.equals(((Number) inv.get("organizationId")).longValue())) {
            throw new NoSuchElementException("Invoice not found.");
        }
        return inv;
    }

    /** Owner picks a plan and term: an invoice is issued (a free plan switches straight away). */
    @Transactional
    public Map<String, Object> requestPlan(Organization org, Long actorUserId, String planCode, int months) {
        if (!TERMS.contains(months)) {
            throw new IllegalArgumentException("Choose 1, 3, 6 or 12 months.");
        }
        Map<String, Object> plan = jdbc.jdbc().queryForList(
                "SELECT id, code, name, price, currency FROM subscription_plans WHERE code = :c AND is_active = TRUE",
                jdbc.params().addValue("c", planCode == null ? "" : planCode.trim().toUpperCase()))
                .stream().findFirst().orElseThrow(() -> new IllegalArgumentException("That plan is not available."));
        BigDecimal price = (BigDecimal) plan.get("price");
        Long planId = ((Number) plan.get("id")).longValue();
        if (price.signum() == 0) {
            if (jdbc.exists("""
                    SELECT COUNT(*) FROM organization_subscriptions WHERE organization_id = :o AND auto_renew
                       AND COALESCE(safepay_status, '') = 'ACTIVE'
                    """, jdbc.params().addValue("o", org.getId()))) {
                throw new IllegalStateException("Turn off automatic card renewal before moving to the free plan.");
            }
            activate(org.getId(), planId, LocalDate.now(), null);
            jdbc.update("""
                    UPDATE subscription_invoices SET status = 'VOID', admin_note = 'Replaced by a move to the free plan.',
                           updated_at = now() WHERE organization_id = :o AND status IN ('ISSUED', 'PAYMENT_SUBMITTED')
                    """, jdbc.params().addValue("o", org.getId()));
            return Map.of("switched", true, "planCode", plan.get("code"));
        }
        if (jdbc.exists("""
                SELECT COUNT(*) FROM organization_subscriptions WHERE organization_id = :o AND auto_renew
                   AND COALESCE(safepay_status, '') = 'ACTIVE' AND plan_id = :p
                """, jdbc.params().addValue("o", org.getId()).addValue("p", planId))) {
            throw new IllegalStateException("This plan already renews automatically on your card, so there is nothing to pay by bank.");
        }
        boolean open = jdbc.exists("""
                SELECT COUNT(*) FROM subscription_invoices
                 WHERE organization_id = :o AND status IN ('ISSUED', 'PAYMENT_SUBMITTED')
                """, jdbc.params().addValue("o", org.getId()));
        if (open) {
            throw new IllegalStateException("You already have an open payment request. Pay or cancel it before choosing another plan.");
        }
        Long id = issue(org.getId(), planId, months, price, String.valueOf(plan.get("currency")).trim(), actorUserId);
        return invoice(id);
    }

    private Long issue(Long orgId, Long planId, int months, BigDecimal price, String currency, Long actorUserId) {
        return issue(orgId, planId, months, price, currency, actorUserId, true);
    }

    /** Price for a term: 12 months uses the plan's yearly price when the admin set one (the yearly discount). */
    public BigDecimal termAmount(Long planId, int months, BigDecimal monthly) {
        if (months == 12) {
            BigDecimal yearly = jdbc.jdbc().queryForList("SELECT yearly_price FROM subscription_plans WHERE id = :p",
                    jdbc.params().addValue("p", planId), BigDecimal.class).stream().findFirst().orElse(null);
            if (yearly != null && yearly.signum() > 0) {
                return yearly;
            }
        }
        return monthly.multiply(BigDecimal.valueOf(months));
    }

    private Long issue(Long orgId, Long planId, int months, BigDecimal price, String currency, Long actorUserId, boolean notify) {
        // A payment request, not an invoice: the invoice number is given only when the payment is confirmed.
        String number = support.nextNumber("payment_request_seq", "REQ");
        Long id = jdbc.insert("""
                INSERT INTO subscription_invoices
                    (request_number, organization_id, plan_id, months, amount, currency, status, due_date, created_by_user_id)
                VALUES (:n, :o, :p, :m, :amt, :cur, 'ISSUED', :due, :u) RETURNING id
                """, jdbc.params().addValue("n", number).addValue("o", orgId).addValue("p", planId)
                .addValue("m", months).addValue("amt", termAmount(planId, months, price))
                .addValue("cur", currency).addValue("due", LocalDate.now().plusDays(DUE_DAYS))
                .addValue("u", actorUserId));
        if (!notify) {
            return id;
        }
        support.notifyUsers(support.organizationMemberIds(orgId), "PAYMENT_REQUESTED", "Payment request " + number,
                "A plan payment is due in Billing. Pay Duemet's account and add the payment reference there; "
                        + "your invoice is issued once the payment is confirmed.", id);
        return id;
    }

    /**
     * The pay-by-bank/wallet window: the owner has already sent the money and gives the account they paid from
     * and the transaction ID. Creates the payment record (or uses the open renewal request) and submits it in one
     * step, so nothing is left half-done if they close the window before paying.
     */
    @Transactional
    public Map<String, Object> payByTransfer(Organization org, Long actorUserId, Map<String, Object> body,
                                             org.springframework.web.multipart.MultipartFile proof) {
        if (proof == null || proof.isEmpty()) {
            throw new IllegalArgumentException("Attach a screenshot of your payment.");
        }
        Long invoiceId = body.get("invoiceId") instanceof Number n ? n.longValue() : null;
        if (invoiceId == null) {
            String planCode = body.get("planCode") == null ? "" : String.valueOf(body.get("planCode")).trim().toUpperCase();
            int months = body.get("months") instanceof Number n ? n.intValue() : 1;
            if (!TERMS.contains(months)) {
                throw new IllegalArgumentException("Choose 1, 3, 6 or 12 months.");
            }
            if (jdbc.exists("SELECT COUNT(*) FROM subscription_invoices WHERE organization_id = :o AND status = 'PAYMENT_SUBMITTED'",
                    jdbc.params().addValue("o", org.getId()))) {
                throw new IllegalStateException("Your last payment is still being verified. You can pay again once it is confirmed.");
            }
            Map<String, Object> plan = jdbc.jdbc().queryForList(
                    "SELECT id, price, currency FROM subscription_plans WHERE code = :c AND is_active = TRUE",
                    jdbc.params().addValue("c", planCode)).stream().findFirst()
                    .orElseThrow(() -> new IllegalArgumentException("That plan is not available."));
            Long planId = ((Number) plan.get("id")).longValue();
            if (((BigDecimal) plan.get("price")).signum() == 0) {
                throw new IllegalArgumentException("The free plan needs no payment.");
            }
            if (jdbc.exists("""
                    SELECT COUNT(*) FROM organization_subscriptions WHERE organization_id = :o AND auto_renew
                       AND COALESCE(safepay_status, '') = 'ACTIVE' AND plan_id = :p
                    """, jdbc.params().addValue("o", org.getId()).addValue("p", planId))) {
                throw new IllegalStateException("This plan already renews automatically on your card.");
            }
            // An unpaid request (e.g. the renewal reminder) for the same plan and term is paid; any other is replaced.
            invoiceId = jdbc.jdbc().queryForList("""
                    SELECT id FROM subscription_invoices WHERE organization_id = :o AND status = 'ISSUED'
                       AND plan_id = :p AND months = :m ORDER BY created_at DESC LIMIT 1
                    """, jdbc.params().addValue("o", org.getId()).addValue("p", planId).addValue("m", months), Long.class)
                    .stream().findFirst().orElse(null);
            jdbc.update("""
                    UPDATE subscription_invoices SET status = 'VOID', admin_note = 'Replaced by a new payment.', updated_at = now()
                     WHERE organization_id = :o AND status = 'ISSUED' AND (CAST(:keep AS BIGINT) IS NULL OR id <> :keep)
                    """, jdbc.params().addValue("o", org.getId()).addValue("keep", invoiceId));
            if (invoiceId == null) {
                invoiceId = issue(org.getId(), planId, months, (BigDecimal) plan.get("price"),
                        String.valueOf(plan.get("currency")).trim(), actorUserId, false);
            }
        }
        String payerName = BillingSupport.trimmed(body.get("payerName") == null ? null : String.valueOf(body.get("payerName")), 120);
        String payerAccount = BillingSupport.trimmed(body.get("payerAccount") == null ? null : String.valueOf(body.get("payerAccount")), 64);
        if (payerName == null || payerAccount == null) {
            throw new IllegalArgumentException("Enter the account name and the account or wallet number you paid from.");
        }
        PaymentFiles.Stored stored = files.storePlanProof(invoiceId, proof);
        jdbc.update("""
                UPDATE subscription_invoices SET payer_name = :n, payer_account = :a, proof_key = :k, proof_type = :t WHERE id = :id
                """, jdbc.params().addValue("n", payerName).addValue("a", payerAccount)
                .addValue("k", stored.key()).addValue("t", stored.contentType()).addValue("id", invoiceId));
        return submitPayment(org.getId(), invoiceId, body);
    }

    @Transactional
    public Map<String, Object> submitPayment(Long orgId, Long invoiceId, Map<String, Object> body) {
        Map<String, Object> inv = invoiceForOrg(orgId, invoiceId);
        if (!"ISSUED".equals(inv.get("status")) && !"PAYMENT_SUBMITTED".equals(inv.get("status"))) {
            throw new IllegalStateException("This invoice is " + String.valueOf(inv.get("status")).toLowerCase().replace('_', ' ') + ".");
        }
        if (!Boolean.TRUE.equals(inv.get("hasProof"))) {
            throw new IllegalArgumentException("Attach a screenshot of your payment.");
        }
        String method = BillingSupport.method(String.valueOf(body.get("methodType")));
        String reference = BillingSupport.trimmed(body.get("reference") == null ? null : String.valueOf(body.get("reference")), 120);
        if (reference == null) {
            throw new IllegalArgumentException("Enter the transaction ID or reference from your transfer.");
        }
        jdbc.update("""
                UPDATE subscription_invoices SET status = 'PAYMENT_SUBMITTED', payment_method = :m, payment_reference = :r,
                       payment_note = :note, submitted_at = now(), updated_at = now() WHERE id = :id
                """, jdbc.params().addValue("m", method).addValue("r", reference)
                .addValue("note", BillingSupport.trimmed(body.get("note") == null ? null : String.valueOf(body.get("note")), 500))
                .addValue("id", invoiceId));
        boolean switchedOn = "ACTIVE".equals(inv.get("provisionalState")) || startProvisional(inv);
        support.notifyUsers(support.superAdminIds(), "INVOICE_PAYMENT_SUBMITTED", "Plan payment to verify",
                inv.get("businessName") + " reports paying request " + inv.get("requestNumber") + " ("
                        + inv.get("currency") + " " + inv.get("amount") + ", ref " + reference + ")."
                        + (switchedOn ? " The plan is already on; verify within " + provisionalDays + " days or it reverts."
                                      : " Not eligible for instant activation; the plan switches on when you confirm."),
                invoiceId);
        return invoice(invoiceId);
    }

    /**
     * Switches the requested plan on straight away while the payment is verified. Not offered to a business
     * whose plan payment was sent back before. Returns whether the plan was switched on.
     */
    private boolean startProvisional(Map<String, Object> inv) {
        Long orgId = ((Number) inv.get("organizationId")).longValue();
        Long planId = ((Number) inv.get("planId")).longValue();
        if (provisionalDays <= 0 || jdbc.exists(
                "SELECT COUNT(*) FROM subscription_invoices WHERE organization_id = :o AND rejected_at IS NOT NULL",
                jdbc.params().addValue("o", orgId))) {
            return false;
        }
        LocalDate today = LocalDate.now(PK);
        LocalDate until = today.plusDays(provisionalDays);
        Map<String, Object> cur = currentSubscription(orgId);
        Long prevPlan = cur == null ? null : ((Number) cur.get("plan_id")).longValue();
        java.sql.Timestamp prevStart = cur == null ? null : (java.sql.Timestamp) cur.get("current_period_start");
        java.sql.Timestamp prevEnd = cur == null ? null : (java.sql.Timestamp) cur.get("current_period_end");
        jdbc.update("""
                UPDATE subscription_invoices SET provisional_state = 'ACTIVE', provisional_start = :s, provisional_until = :u,
                       prev_plan_id = :pp, prev_period_start = :pps, prev_period_end = :ppe, updated_at = now()
                 WHERE id = :id
                """, jdbc.params().addValue("s", today).addValue("u", until).addValue("pp", prevPlan)
                .addValue("pps", prevStart).addValue("ppe", prevEnd).addValue("id", inv.get("id")));
        boolean renewingWithTimeLeft = planId.equals(prevPlan) && prevEnd != null
                && prevEnd.toLocalDateTime().toLocalDate().isAfter(until);
        if (!renewingWithTimeLeft) {
            LocalDate end = planId.equals(prevPlan) && prevEnd != null
                    && prevEnd.toLocalDateTime().toLocalDate().isAfter(today) ? until.isAfter(prevEnd.toLocalDateTime().toLocalDate())
                    ? until : prevEnd.toLocalDateTime().toLocalDate() : until;
            activate(orgId, planId, today, end);
        }
        support.notifyUsers(support.organizationMemberIds(orgId), "PLAN_ON_PENDING_CHECK", inv.get("planName") + " is on",
                "Thanks for paying. " + inv.get("planName") + " is active now while we verify your payment. "
                        + "Your invoice is issued once it is confirmed.", inv.get("id") instanceof Number n ? n.longValue() : null);
        return true;
    }

    /** Puts back the plan the business had before a provisional activation. */
    private void revertProvisional(Map<String, Object> inv, String why) {
        if (!"ACTIVE".equals(inv.get("provisionalState"))) {
            return;
        }
        Long id = ((Number) inv.get("id")).longValue();
        Long orgId = ((Number) inv.get("organizationId")).longValue();
        Map<String, Object> row = jdbc.jdbc().queryForList(
                "SELECT prev_plan_id, prev_period_start, prev_period_end FROM subscription_invoices WHERE id = :id",
                jdbc.params().addValue("id", id)).get(0);
        Long prevPlan = row.get("prev_plan_id") == null
                ? jdbc.jdbc().queryForObject("SELECT id FROM subscription_plans WHERE code = 'STARTER'", jdbc.params(), Long.class)
                : ((Number) row.get("prev_plan_id")).longValue();
        jdbc.update("""
                UPDATE organization_subscriptions SET plan_id = :p, status = 'ACTIVE', current_period_start = :ps,
                       current_period_end = :pe, updated_at = now(), version = version + 1
                 WHERE id = (SELECT id FROM organization_subscriptions WHERE organization_id = :o ORDER BY id DESC LIMIT 1)
                """, jdbc.params().addValue("p", prevPlan).addValue("ps", row.get("prev_period_start"))
                .addValue("pe", row.get("prev_period_end")).addValue("o", orgId));
        planLimits.reconcile(orgId); // smaller plan again: freeze extras
        jdbc.update("UPDATE subscription_invoices SET provisional_state = 'REVERTED', updated_at = now() WHERE id = :id",
                jdbc.params().addValue("id", id));
        support.notifyUsers(support.organizationMemberIds(orgId), "PLAN_REVERTED", inv.get("planName") + " switched off",
                why, id);
    }

    private Map<String, Object> currentSubscription(Long orgId) {
        return jdbc.jdbc().queryForList("""
                SELECT plan_id, current_period_start, current_period_end FROM organization_subscriptions
                 WHERE organization_id = :o ORDER BY id DESC LIMIT 1
                """, jdbc.params().addValue("o", orgId)).stream().findFirst().orElse(null);
    }

    @Transactional
    public Map<String, Object> cancelByOwner(Long orgId, Long invoiceId) {
        Map<String, Object> inv = invoiceForOrg(orgId, invoiceId);
        if (!"ISSUED".equals(inv.get("status"))) {
            throw new IllegalStateException("Only an unpaid request can be cancelled. Open a support ticket if you already paid.");
        }
        jdbc.update("UPDATE subscription_invoices SET status = 'VOID', admin_note = 'Cancelled by the business.', updated_at = now() WHERE id = :id",
                jdbc.params().addValue("id", invoiceId));
        return invoice(invoiceId);
    }

    // ---------------------------------------------------------------- admin

    public List<Map<String, Object>> adminList(String status) {
        var p = jdbc.params();
        String where = "";
        if (status != null && !status.isBlank()) {
            where = "WHERE i.status = :s";
            p.addValue("s", status.trim().toUpperCase());
        }
        return invoices(where, p);
    }

    @Transactional
    public Map<String, Object> adminCreate(Long orgId, String planCode, int months, Long actorUserId) {
        if (!TERMS.contains(months)) {
            throw new IllegalArgumentException("Choose 1, 3, 6 or 12 months.");
        }
        Map<String, Object> plan = jdbc.jdbc().queryForList(
                "SELECT id, price, currency FROM subscription_plans WHERE code = :c",
                jdbc.params().addValue("c", planCode == null ? "" : planCode.trim().toUpperCase()))
                .stream().findFirst().orElseThrow(() -> new IllegalArgumentException("Unknown plan."));
        if (((BigDecimal) plan.get("price")).signum() == 0) {
            throw new IllegalArgumentException("The free plan has no invoice.");
        }
        return invoice(issue(orgId, ((Number) plan.get("id")).longValue(), months, (BigDecimal) plan.get("price"),
                String.valueOf(plan.get("currency")).trim(), actorUserId));
    }

    /** Super admin saw the money arrive: mark paid and activate the plan for the paid months. */
    @Transactional
    public Map<String, Object> adminConfirm(Long invoiceId, Long adminUserId, String note) {
        Map<String, Object> inv = invoice(invoiceId);
        if (!"ISSUED".equals(inv.get("status")) && !"PAYMENT_SUBMITTED".equals(inv.get("status"))) {
            throw new IllegalStateException("This invoice is already " + String.valueOf(inv.get("status")).toLowerCase() + ".");
        }
        Long orgId = ((Number) inv.get("organizationId")).longValue();
        Long planId = ((Number) inv.get("planId")).longValue();
        int months = ((Number) inv.get("months")).intValue();
        // Paying again for the same plan extends from the end of the period already paid for; anything else
        // starts today, or on the day the plan was switched on provisionally.
        LocalDate today = LocalDate.now(PK);
        LocalDate start = today;
        Long basePlan;
        java.sql.Timestamp baseEnd;
        boolean provisional = "ACTIVE".equals(inv.get("provisionalState"));
        if (provisional) {
            Map<String, Object> row = jdbc.jdbc().queryForList(
                    "SELECT provisional_start, prev_plan_id, prev_period_end FROM subscription_invoices WHERE id = :id",
                    jdbc.params().addValue("id", invoiceId)).get(0);
            // The paid period starts when the payment is confirmed (the days it ran while being checked are free).
            start = today;
            basePlan = row.get("prev_plan_id") == null ? null : ((Number) row.get("prev_plan_id")).longValue();
            baseEnd = (java.sql.Timestamp) row.get("prev_period_end");
        } else {
            Map<String, Object> cur = currentSubscription(orgId);
            basePlan = cur == null ? null : ((Number) cur.get("plan_id")).longValue();
            baseEnd = cur == null ? null : (java.sql.Timestamp) cur.get("current_period_end");
        }
        if (planId.equals(basePlan) && baseEnd != null && baseEnd.toLocalDateTime().toLocalDate().isAfter(start)) {
            start = baseEnd.toLocalDateTime().toLocalDate();
        }
        LocalDate periodEnd = start.plusMonths(months);
        activate(orgId, planId, start, periodEnd);
        String number = support.nextNumber("invoice_number_seq", "INV");
        jdbc.update("""
                UPDATE subscription_invoices SET status = 'PAID', paid_at = now(), reviewed_by_user_id = :u,
                       invoice_number = :n, period_start = :ps, period_end = :pe, admin_note = :note,
                       provisional_state = CASE WHEN provisional_state IS NULL THEN NULL ELSE 'CONFIRMED' END,
                       updated_at = now()
                 WHERE id = :id
                """, jdbc.params().addValue("u", adminUserId).addValue("n", number).addValue("ps", start).addValue("pe", periodEnd)
                .addValue("note", BillingSupport.trimmed(note, 500)).addValue("id", invoiceId));
        events.publishEvent(new BankPlanSwitched(orgId, planId));
        support.notifyUsers(support.organizationMemberIds(orgId), "INVOICE_PAID", "Payment confirmed",
                "Payment confirmed. Invoice " + number + " is in Billing and " + inv.get("planName") + " is active until "
                        + periodEnd + ".", invoiceId);
        return invoice(invoiceId);
    }

    /** Payment could not be found: send it back to the business with a reason. */
    @Transactional
    public Map<String, Object> adminReject(Long invoiceId, Long adminUserId, String reason) {
        Map<String, Object> inv = invoice(invoiceId);
        if (!"PAYMENT_SUBMITTED".equals(inv.get("status"))) {
            throw new IllegalStateException("Only a submitted payment can be sent back.");
        }
        String why = BillingSupport.trimmed(reason, 500);
        if (why == null) {
            throw new IllegalArgumentException("Say why the payment could not be matched.");
        }
        revertProvisional(inv, "We could not match your payment for " + inv.get("requestNumber")
                + ", so your previous plan is back. Check the details in Billing.");
        jdbc.update("""
                UPDATE subscription_invoices SET status = 'ISSUED', admin_note = :why, reviewed_by_user_id = :u,
                       rejected_at = now(), updated_at = now() WHERE id = :id
                """, jdbc.params().addValue("why", why).addValue("u", adminUserId).addValue("id", invoiceId));
        support.notifyUsers(support.organizationMemberIds(((Number) inv.get("organizationId")).longValue()),
                "INVOICE_PAYMENT_REJECTED", "Invoice payment not matched",
                "We could not match your payment for " + inv.get("requestNumber") + ": " + why, invoiceId);
        return invoice(invoiceId);
    }

    @Transactional
    public Map<String, Object> adminVoid(Long invoiceId, Long adminUserId, String reason) {
        Map<String, Object> inv = invoice(invoiceId);
        if ("PAID".equals(inv.get("status"))) {
            throw new IllegalStateException("A paid invoice cannot be voided.");
        }
        revertProvisional(inv, "Payment request " + inv.get("requestNumber") + " was cancelled, so your previous plan is back.");
        jdbc.update("UPDATE subscription_invoices SET status = 'VOID', admin_note = :why, reviewed_by_user_id = :u, updated_at = now() WHERE id = :id",
                jdbc.params().addValue("why", BillingSupport.trimmed(reason, 500)).addValue("u", adminUserId).addValue("id", invoiceId));
        return invoice(invoiceId);
    }

    /**
     * Safepay charged the business's saved card: record a paid invoice for one month (reusing an open invoice
     * for the same plan) and extend the plan. Safe to call twice for the same transaction.
     */
    @Transactional
    public Map<String, Object> recordCardPayment(Long orgId, Long planId, BigDecimal amount, String currency,
                                                 String transactionId, LocalDate periodStart, LocalDate periodEnd) {
        if (transactionId != null && jdbc.exists(
                "SELECT COUNT(*) FROM subscription_invoices WHERE payment_method = 'CARD' AND payment_reference = :r",
                jdbc.params().addValue("r", transactionId))) {
            return Map.of("duplicate", true);
        }
        Long invoiceId = jdbc.jdbc().queryForList("""
                SELECT id FROM subscription_invoices
                 WHERE organization_id = :o AND plan_id = :p AND status IN ('ISSUED', 'PAYMENT_SUBMITTED')
                 ORDER BY created_at DESC LIMIT 1
                """, jdbc.params().addValue("o", orgId).addValue("p", planId), Long.class).stream().findFirst().orElse(null);
        if (invoiceId == null) {
            invoiceId = issue(orgId, planId, 1, amount, currency, null, false);
        }
        LocalDate start = periodStart != null ? periodStart : LocalDate.now();
        LocalDate end = periodEnd != null && periodEnd.isAfter(start) ? periodEnd : start.plusMonths(1);
        activate(orgId, planId, start, end);
        jdbc.update("""
                UPDATE subscription_invoices SET status = 'PAID', paid_at = now(), payment_method = 'CARD',
                       invoice_number = COALESCE(invoice_number, :n), payment_reference = :r, amount = :amt, months = 1, period_start = :ps, period_end = :pe,
                       submitted_at = COALESCE(submitted_at, now()), admin_note = 'Charged by Safepay.',
                       provisional_state = CASE WHEN provisional_state IS NULL THEN NULL ELSE 'CONFIRMED' END, updated_at = now()
                 WHERE id = :id
                """, jdbc.params().addValue("r", transactionId).addValue("n", support.nextNumber("invoice_number_seq", "INV"))
                .addValue("amt", amount).addValue("ps", start)
                .addValue("pe", end).addValue("id", invoiceId));
        // Unpaid bank requests for other plans are no longer needed once the card pays.
        jdbc.update("""
                UPDATE subscription_invoices SET status = 'VOID', admin_note = 'Replaced by a card payment.', updated_at = now()
                 WHERE organization_id = :o AND status = 'ISSUED' AND id <> :id
                """, jdbc.params().addValue("o", orgId).addValue("id", invoiceId));
        Map<String, Object> inv = invoice(invoiceId);
        support.notifyUsers(support.organizationMemberIds(orgId), "INVOICE_PAID", "Payment received",
                "Your card was charged " + inv.get("currency") + " " + inv.get("amount") + " for " + inv.get("planName")
                        + " (invoice " + inv.get("invoiceNumber") + "). Active until " + end + ".", invoiceId);
        return inv;
    }

    private void activate(Long orgId, Long planId, LocalDate start, LocalDate end) {
        var p = jdbc.params().addValue("o", orgId).addValue("p", planId)
                .addValue("ps", java.sql.Timestamp.valueOf(start.atStartOfDay()))
                .addValue("pe", end == null ? null : java.sql.Timestamp.valueOf(end.atStartOfDay()));
        int n = jdbc.update("""
                UPDATE organization_subscriptions SET plan_id = :p, status = 'ACTIVE', current_period_start = :ps,
                       current_period_end = :pe, cancel_at_period_end = FALSE, complimentary = FALSE, admin_note = NULL,
                       updated_at = now(), version = version + 1
                 WHERE id = (SELECT id FROM organization_subscriptions WHERE organization_id = :o ORDER BY id DESC LIMIT 1)
                """, p);
        if (n == 0) {
            jdbc.update("""
                    INSERT INTO organization_subscriptions (organization_id, plan_id, status, current_period_start, current_period_end)
                    VALUES (:o, :p, 'ACTIVE', :ps, :pe)
                    """, p);
        }
        planLimits.reconcile(orgId); // new plan: unfreeze or freeze to fit
    }

    // ---------------------------------------------------------------- renewals

    /** Daily: issue renewal invoices before a paid period ends, and drop to the free plan after the grace period. */
    @Scheduled(cron = "${duemet.billing.renewal-cron:0 30 6 * * *}")
    @Transactional
    public void renewals() {
        List<Map<String, Object>> due = jdbc.jdbc().queryForList("""
                SELECT s.organization_id, s.plan_id, p.price, p.currency
                  FROM organization_subscriptions s JOIN subscription_plans p ON p.id = s.plan_id
                 WHERE s.status = 'ACTIVE' AND p.price > 0 AND s.current_period_end IS NOT NULL AND NOT s.complimentary
                   AND NOT (s.auto_renew AND COALESCE(s.safepay_status, '') = 'ACTIVE')
                   AND s.current_period_end <= now() + make_interval(days => :days)
                   AND NOT EXISTS (SELECT 1 FROM subscription_invoices i WHERE i.organization_id = s.organization_id
                                     AND i.status IN ('ISSUED', 'PAYMENT_SUBMITTED'))
                   AND NOT EXISTS (SELECT 1 FROM subscription_invoices i WHERE i.organization_id = s.organization_id
                                     AND i.status = 'PAID' AND i.period_start >= s.current_period_end::date)
                """, jdbc.params().addValue("days", RENEWAL_NOTICE_DAYS));
        for (Map<String, Object> row : due) {
            issue(((Number) row.get("organization_id")).longValue(), ((Number) row.get("plan_id")).longValue(), 1,
                    (BigDecimal) row.get("price"), String.valueOf(row.get("currency")).trim(), null);
        }
        List<Long> lapsed = jdbc.jdbc().queryForList("""
                SELECT s.organization_id FROM organization_subscriptions s JOIN subscription_plans p ON p.id = s.plan_id
                 WHERE s.status = 'ACTIVE' AND p.price > 0 AND s.current_period_end IS NOT NULL AND NOT s.complimentary
                   AND s.current_period_end < now() - make_interval(days => :grace)
                """, jdbc.params().addValue("grace", GRACE_DAYS), Long.class);
        Long starter = jdbc.jdbc().queryForObject("SELECT id FROM subscription_plans WHERE code = 'STARTER'", jdbc.params(), Long.class);
        for (Long orgId : lapsed) {
            activate(orgId, starter, LocalDate.now(), null);
            support.notifyUsers(support.organizationMemberIds(orgId), "PLAN_LAPSED", "Plan moved to Starter",
                    "Your paid plan ended and the renewal invoice was not paid, so you are on Starter. Pay the open payment request in Billing to switch back.", null);
        }
        // Complimentary plans (granted by an admin) end on their end date, with no grace period or invoice.
        List<Long> compEnded = jdbc.jdbc().queryForList("""
                SELECT s.organization_id FROM organization_subscriptions s JOIN subscription_plans p ON p.id = s.plan_id
                 WHERE s.status = 'ACTIVE' AND s.complimentary AND p.code <> 'STARTER'
                   AND s.current_period_end IS NOT NULL AND s.current_period_end < now()
                """, jdbc.params(), Long.class);
        for (Long orgId : compEnded) {
            activate(orgId, starter, LocalDate.now(), null);
            support.notifyUsers(support.organizationMemberIds(orgId), "PLAN_LAPSED", "Complimentary plan ended",
                    "Your complimentary plan has ended and you are now on Starter. Choose a plan in Billing to keep your paid features.", null);
        }
        renewalReminders();

        // Provisional plans nobody verified in time: put the previous plan back and remind the admins.
        List<Long> unverified = jdbc.jdbc().queryForList("""
                SELECT id FROM subscription_invoices
                 WHERE provisional_state = 'ACTIVE' AND status = 'PAYMENT_SUBMITTED' AND provisional_until <= :today
                """, jdbc.params().addValue("today", LocalDate.now(PK)), Long.class);
        for (Long id : unverified) {
            Map<String, Object> inv = invoice(id);
            revertProvisional(inv, "We have not been able to verify your payment for " + inv.get("requestNumber")
                    + " yet, so your previous plan is back for now. It switches on again as soon as the payment is confirmed.");
            support.notifyUsers(support.superAdminIds(), "PROVISIONAL_EXPIRED", "Plan payment still unverified",
                    inv.get("businessName") + "'s payment for " + inv.get("requestNumber") + " was not verified within "
                            + provisionalDays + " days, so their plan was switched back. Confirm it in Billing to restore it.", id);
        }
        if (!unverified.isEmpty()) {
            log.info("Billing: {} unverified provisional plans reverted", unverified.size());
        }
        if (!due.isEmpty() || !lapsed.isEmpty()) {
            log.info("Billing renewals: {} invoices issued, {} plans lapsed", due.size(), lapsed.size());
        }
    }

    /**
     * Reminders for paid plans that are not on card auto-renew: 3 days before the period ends, on the day, and on
     * days 3 and 6 of the grace period. Each is sent once (plan_alerts_sent).
     */
    private void renewalReminders() {
        List<Map<String, Object>> rows = jdbc.jdbc().queryForList("""
                SELECT s.organization_id, p.name AS plan_name, s.current_period_end::date AS period_end,
                       (s.current_period_end::date - (now() AT TIME ZONE 'Asia/Karachi')::date) AS days_left
                  FROM organization_subscriptions s JOIN subscription_plans p ON p.id = s.plan_id
                 WHERE s.status = 'ACTIVE' AND p.price > 0 AND s.current_period_end IS NOT NULL AND NOT s.complimentary
                   AND NOT (s.auto_renew AND COALESCE(s.safepay_status, '') = 'ACTIVE')
                   AND s.current_period_end::date BETWEEN (now()::date - :grace) AND (now()::date + 3)
                """, jdbc.params().addValue("grace", GRACE_DAYS));
        for (Map<String, Object> r : rows) {
            int left = ((Number) r.get("days_left")).intValue();
            String level = left == 3 ? "D-3" : left == 0 ? "D0" : left == -3 ? "G+3" : left == -6 ? "G+6" : null;
            if (level == null) {
                continue;
            }
            long orgId = ((Number) r.get("organization_id")).longValue();
            int inserted = jdbc.update("""
                    INSERT INTO plan_alerts_sent (organization_id, alert_code, period_key, level)
                    VALUES (:o, 'renewal', :k, :l) ON CONFLICT DO NOTHING
                    """, jdbc.params().addValue("o", orgId).addValue("k", String.valueOf(r.get("period_end"))).addValue("l", level));
            if (inserted == 0) {
                continue;
            }
            String plan = String.valueOf(r.get("plan_name"));
            int graceLeft = GRACE_DAYS + left;
            String msg = switch (level) {
                case "D-3" -> "Your " + plan + " plan renews in 3 days. Pay the renewal in Billing to keep your features without a break.";
                case "D0" -> "Your " + plan + " plan ends today. You have " + GRACE_DAYS + " days to pay before moving to the free Starter plan.";
                default -> "Your " + plan + " plan payment is overdue. In " + graceLeft + (graceLeft == 1 ? " day" : " days")
                        + " you move to Starter and paid features switch off. Nothing is deleted.";
            };
            support.notifyUsers(support.organizationMemberIds(orgId), "PLAN_RENEWAL_REMINDER",
                    // null reference: plan_alerts_sent de-duplicates; a reference would let only the first ever reminder through.
                    level.startsWith("G") ? "Plan payment overdue" : "Plan renewal", msg, null);
        }
    }

    private static String blank(String s) {
        return s == null || s.isBlank() ? null : s.trim();
    }
}
