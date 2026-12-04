package com.duemet.booking.jobs;

import com.duemet.billing.BillingSupport;
import com.duemet.notification.services.MailService;
import com.duemet.shared.jdbc.JdbcSupport;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Booking requests the business hasn't confirmed: a reminder to the business as the appointment gets close,
 * and release of requests still unconfirmed when the appointment starts (so slots don't stay blocked).
 * Pay-now bookings are left alone: unpaid ones expire with their pay window, and paid ones wait for the
 * business to check the payment (the business is reminded about those too).
 */
@Component
public class PendingRequestJob {

    @org.springframework.beans.factory.annotation.Autowired
    private com.duemet.organization.services.SystemSettingService platformSettings;


    private static final Logger log = LogManager.getLogger(PendingRequestJob.class);
    private static final DateTimeFormatter WHEN = DateTimeFormatter.ofPattern("EEE d MMM, h:mm a", Locale.ENGLISH);

    private static final String ROW = """
            SELECT b.id, b.public_code, b.business_id, b.customer_user_id, b.booking_time, b.payment_method,
                   bz.name AS business_name, bz.slug AS business_slug, s.name AS service_name,
                   TRIM(COALESCE(u.first_name, '') || ' ' || COALESCE(u.last_name, '')) AS customer_name,
                   u.first_name, u.email AS customer_email
              FROM bookings b
              JOIN businesses bz ON bz.id = b.business_id
              LEFT JOIN LATERAL (SELECT bi.service_id FROM booking_items bi WHERE bi.booking_id = b.id ORDER BY bi.sort_order, bi.id LIMIT 1) fi ON TRUE
              LEFT JOIN services s ON s.id = fi.service_id
              LEFT JOIN users u ON u.id = b.customer_user_id
            """;

    private final JdbcSupport jdbc;
    private final BillingSupport support;
    private final MailService mail;

    public PendingRequestJob(JdbcSupport jdbc, BillingSupport support, MailService mail) {
        this.jdbc = jdbc;
        this.support = support;
        this.mail = mail;
    }

    @Scheduled(fixedDelayString = "${duemet.pending-requests.ms:600000}", initialDelay = 90_000)
    public void run() {
        try {
            remind();
            release();
        } catch (RuntimeException e) {
            log.warn("Pending request job failed: {}", e.getMessage());
        }
    }

    /** Requests within the next 24 hours that nobody has confirmed: remind the business once. */
    @Transactional
    public void remind() {
        LocalDateTime now = LocalDateTime.now();
        List<Map<String, Object>> rows = jdbc.jdbc().queryForList(ROW + """
                 WHERE b.deleted_at IS NULL AND b.status = 'PENDING' AND b.customer_user_id IS NOT NULL
                   AND b.confirm_nudged_at IS NULL
                   AND b.booking_time > :now AND b.booking_time <= :soon
                   AND NOT (b.payment_method = 'TRANSFER' AND b.payment_status = 'UNPAID')
                """, jdbc.params().addValue("now", JdbcSupport.ts(now)).addValue("soon", JdbcSupport.ts(now.plusHours(
                        platformSettings == null ? 24 : platformSettings.integer("booking.pendingReminderHours")))));
        for (Map<String, Object> r : rows) {
            Long id = ((Number) r.get("id")).longValue();
            jdbc.update("UPDATE bookings SET confirm_nudged_at = now() WHERE id = :id", jdbc.params().addValue("id", id));
            boolean paid = "TRANSFER".equals(r.get("payment_method"));
            String what = paid ? "check the payment for" : "confirm";
            String msg = r.get("customer_name") + "'s booking " + r.get("public_code") + " (" + r.get("service_name") + ", "
                    + when(r.get("booking_time")) + ") is still waiting. Please " + what + " it, or cancel it so the customer knows.";
            Long businessId = ((Number) r.get("business_id")).longValue();
            support.notifyUsers(support.businessMemberIds(businessId), "REQUEST_WAITING",
                    paid ? "Payment still to check" : "Booking still to confirm", msg, id);
        }
        if (!rows.isEmpty()) log.info("Reminded businesses about {} unconfirmed booking(s)", rows.size());
    }

    /** Pay-at-venue requests still unconfirmed when the appointment starts are released. */
    @Transactional
    public void release() {
        LocalDateTime now = LocalDateTime.now();
        List<Map<String, Object>> rows = jdbc.jdbc().queryForList(ROW + """
                 WHERE b.deleted_at IS NULL AND b.status = 'PENDING' AND b.customer_user_id IS NOT NULL
                   AND COALESCE(b.payment_method, 'VENUE') <> 'TRANSFER'
                   AND b.booking_time <= :now
                """, jdbc.params().addValue("now", JdbcSupport.ts(now)));
        for (Map<String, Object> r : rows) {
            Long id = ((Number) r.get("id")).longValue();
            int n = jdbc.update("""
                    UPDATE bookings SET status = 'CANCELLED', updated_at = now() WHERE id = :id AND status = 'PENDING'
                    """, jdbc.params().addValue("id", id));
            if (n == 0) continue;
            jdbc.update("""
                    INSERT INTO booking_status_history (booking_id, from_status, to_status, reason, created_at)
                    VALUES (:id, 'PENDING', 'CANCELLED', 'NOT_CONFIRMED_IN_TIME', now())
                    """, jdbc.params().addValue("id", id));
            Long customerId = r.get("customer_user_id") instanceof Number c ? c.longValue() : null;
            if (customerId != null) {
                support.notifyUsers(List.of(customerId), "BOOKING_NOT_CONFIRMED", "Booking not confirmed",
                        r.get("business_name") + " didn't confirm your " + r.get("service_name") + " request for "
                                + when(r.get("booking_time")) + ", so it was released.", id);
            }
            mail.sendNoticeEmail(r.get("customer_email") == null ? null : r.get("customer_email").toString(),
                    "Booking not confirmed - " + r.get("business_name"), "Your request wasn't confirmed",
                    List.of("Hi " + (r.get("first_name") == null ? "there" : r.get("first_name")) + ",",
                            r.get("business_name") + " didn't confirm your " + r.get("service_name") + " request for "
                                    + when(r.get("booking_time")) + ", so it was released.",
                            "You can book another time."),
                    "Book again", r.get("business_slug") == null ? "/profile/explore" : "/b/" + r.get("business_slug"));
            Long businessId = ((Number) r.get("business_id")).longValue();
            support.notifyUsers(support.businessMemberIds(businessId), "REQUEST_RELEASED", "Unconfirmed booking released",
                    r.get("customer_name") + "'s request " + r.get("public_code") + " for " + when(r.get("booking_time"))
                            + " was never confirmed, so it was released and the customer was told.", id);
        }
        if (!rows.isEmpty()) log.info("Released {} unconfirmed booking request(s)", rows.size());
    }

    private static String when(Object t) {
        return t instanceof Timestamp ts ? WHEN.format(ts.toLocalDateTime()) : String.valueOf(t);
    }
}
