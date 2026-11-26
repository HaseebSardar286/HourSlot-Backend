package com.duemet.billing;

import com.duemet.notification.services.MailService;
import com.duemet.shared.jdbc.JdbcSupport;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;

/**
 * Package purchases are paid to the business directly. A purchase waits (WAITING_PAYMENT, sessions unusable)
 * until the business confirms it received the money; only then is the package ACTIVE and its expiry started.
 */
@Service
public class PackagePurchaseService {

    public static final String WAITING = "WAITING_PAYMENT";

    private static final String SELECT = """
            SELECT cp.id, cp.status, cp.sessions_remaining, cp.created_at, cp.customer_user_id, cp.business_id,
                   sp.name AS package_name, sp.price, sp.currency, sp.sessions_count, sp.expiry_days,
                   bz.name AS business_name,
                   TRIM(COALESCE(u.first_name, '') || ' ' || COALESCE(u.last_name, '')) AS customer_name,
                   u.email AS customer_email, u.first_name AS customer_first_name
              FROM customer_packages cp
              JOIN service_packages sp ON sp.id = cp.package_id
              JOIN businesses bz ON bz.id = cp.business_id
              LEFT JOIN users u ON u.id = cp.customer_user_id
            """;

    private final BillingSupport support;
    private final JdbcSupport jdbc;
    private final MailService mail;

    public PackagePurchaseService(BillingSupport support, MailService mail) {
        this.support = support;
        this.jdbc = support.jdbc();
        this.mail = mail;
    }

    public List<Map<String, Object>> waiting(Long businessId) {
        return BillingSupport.camel(jdbc.jdbc().queryForList(SELECT
                + " WHERE cp.business_id = :b AND cp.status = :w ORDER BY cp.created_at",
                jdbc.params().addValue("b", businessId).addValue("w", WAITING)));
    }

    private Map<String, Object> row(Long id) {
        return jdbc.jdbc().queryForList(SELECT + " WHERE cp.id = :id", jdbc.params().addValue("id", id))
                .stream().findFirst().orElseThrow(() -> new NoSuchElementException("Package purchase not found."));
    }

    /** Tells the business a customer wants a package and will pay them. */
    public void notifyRequested(Long customerPackageId) {
        Map<String, Object> r = row(customerPackageId);
        Long businessId = ((Number) r.get("business_id")).longValue();
        support.notifyUsers(support.businessMemberIds(businessId), "PACKAGE_REQUESTED", "Package to confirm",
                r.get("customer_name") + " wants the package " + r.get("package_name") + " (" + money(r)
                        + "). Confirm it on the Payments page once they have paid you.", customerPackageId);
        mail.sendNoticeEmail(str(r.get("customer_email")), "Package request sent - " + r.get("business_name"),
                "Your package request was sent",
                List.of("Hi " + first(r) + ",",
                        "You asked for " + r.get("package_name") + " at " + r.get("business_name") + " (" + money(r) + ").",
                        "Pay " + r.get("business_name") + " directly. Your sessions become usable as soon as they confirm the payment."),
                "View my packages", "/profile/packages");
    }

    /** The business received the money: the package becomes usable and its expiry starts now. */
    @Transactional
    public Map<String, Object> confirm(Long businessId, Long id) {
        int n = jdbc.update("""
                UPDATE customer_packages cp SET status = 'ACTIVE', updated_at = now(),
                       version = COALESCE(cp.version, 1) + 1,
                       expires_at = CASE WHEN sp.expiry_days > 0 THEN now() + make_interval(days => sp.expiry_days) END
                  FROM service_packages sp
                 WHERE sp.id = cp.package_id AND cp.id = :id AND cp.business_id = :b AND cp.status = :w
                """, jdbc.params().addValue("id", id).addValue("b", businessId).addValue("w", WAITING));
        if (n == 0) {
            throw new IllegalStateException("This package request was already handled.");
        }
        Map<String, Object> r = row(id);
        Long customerId = r.get("customer_user_id") instanceof Number c ? c.longValue() : null;
        if (customerId != null) {
            support.notifyUsers(List.of(customerId), "PACKAGE_ACTIVE", "Package ready to use",
                    r.get("business_name") + " confirmed your payment. " + r.get("package_name") + " is ready: "
                            + r.get("sessions_count") + " sessions.", id);
        }
        List<String> lines = new ArrayList<>(List.of("Hi " + first(r) + ",",
                r.get("business_name") + " confirmed your payment of " + money(r) + ".",
                r.get("package_name") + " is ready to use: " + r.get("sessions_count") + " sessions."));
        if (((Number) r.get("expiry_days")).intValue() > 0) {
            lines.add("Use them within " + r.get("expiry_days") + " days.");
        }
        mail.sendNoticeEmail(str(r.get("customer_email")), "Package ready - " + r.get("business_name"),
                "Your package is ready", lines, "Book a session", "/profile/packages");
        return BillingSupport.camel(r);
    }

    /** No payment arrived: the request is cancelled and the customer is told why. */
    @Transactional
    public Map<String, Object> decline(Long businessId, Long id, String reason) {
        String why = BillingSupport.trimmed(reason, 300);
        if (why == null) {
            throw new IllegalArgumentException("Tell the customer why the package was not confirmed.");
        }
        int n = jdbc.update("""
                UPDATE customer_packages SET status = 'CANCELLED', updated_at = now()
                 WHERE id = :id AND business_id = :b AND status = :w
                """, jdbc.params().addValue("id", id).addValue("b", businessId).addValue("w", WAITING));
        if (n == 0) {
            throw new IllegalStateException("This package request was already handled.");
        }
        Map<String, Object> r = row(id);
        Long customerId = r.get("customer_user_id") instanceof Number c ? c.longValue() : null;
        if (customerId != null) {
            support.notifyUsers(List.of(customerId), "PACKAGE_DECLINED", "Package not confirmed",
                    r.get("business_name") + " did not confirm " + r.get("package_name") + ": " + why, id);
        }
        mail.sendNoticeEmail(str(r.get("customer_email")), "Package not confirmed - " + r.get("business_name"),
                "Your package was not confirmed",
                List.of("Hi " + first(r) + ",", r.get("business_name") + " did not confirm " + r.get("package_name") + ".",
                        "Their note: " + why),
                null, null);
        return BillingSupport.camel(r);
    }

    private static String money(Map<String, Object> r) {
        Object c = r.get("currency");
        Object p = r.get("price");
        String amount = p instanceof Number n ? new java.math.BigDecimal(n.toString()).stripTrailingZeros().toPlainString() : "0";
        return (c == null ? "PKR" : c.toString().trim()) + " " + amount;
    }

    private static String first(Map<String, Object> r) {
        Object f = r.get("customer_first_name");
        return f == null || f.toString().isBlank() ? "there" : f.toString();
    }

    private static String str(Object o) {
        return o == null ? null : o.toString();
    }
}
