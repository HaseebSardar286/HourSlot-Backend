package com.duemet.billing;

import com.duemet.identity.repository.UserRepository;
import com.duemet.notification.services.NotificationService;
import com.duemet.shared.jdbc.JdbcSupport;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Year;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** Shared helpers for the payments, invoices and support module. */
@Component
public class BillingSupport {
    private static final Logger log = LogManager.getLogger(BillingSupport.class);

    /** Ways money changes hands directly between people; Duemet never processes any of them. */
    public static final Set<String> METHOD_TYPES = Set.of(
            "CASH", "JAZZCASH", "EASYPAISA", "BANK_TRANSFER", "RAAST", "CARD_AT_VENUE", "OTHER");

    private final JdbcSupport jdbc;
    private final NotificationService notifications;
    private final UserRepository userRepository;

    public BillingSupport(JdbcSupport jdbc, NotificationService notifications, UserRepository userRepository) {
        this.jdbc = jdbc;
        this.notifications = notifications;
        this.userRepository = userRepository;
    }

    public JdbcSupport jdbc() {
        return jdbc;
    }

    /** snake_case column maps to camelCase JSON keys. */
    public static Map<String, Object> camel(Map<String, Object> row) {
        Map<String, Object> out = new LinkedHashMap<>();
        row.forEach((k, v) -> out.put(toCamel(k), v));
        return out;
    }

    public static List<Map<String, Object>> camel(List<Map<String, Object>> rows) {
        List<Map<String, Object>> out = new ArrayList<>(rows.size());
        rows.forEach(r -> out.add(camel(r)));
        return out;
    }

    private static String toCamel(String key) {
        StringBuilder sb = new StringBuilder(key.length());
        boolean up = false;
        for (char c : key.toCharArray()) {
            if (c == '_') {
                up = true;
            } else {
                sb.append(up ? Character.toUpperCase(c) : c);
                up = false;
            }
        }
        return sb.toString();
    }

    public static String method(String raw) {
        String m = raw == null ? "" : raw.trim().toUpperCase(Locale.ROOT);
        if (!METHOD_TYPES.contains(m)) {
            throw new IllegalArgumentException("Choose a payment method: " + String.join(", ", METHOD_TYPES) + ".");
        }
        return m;
    }

    public static BigDecimal money(BigDecimal value) {
        if (value == null || value.signum() <= 0) {
            throw new IllegalArgumentException("Enter an amount greater than zero.");
        }
        return value.setScale(2, RoundingMode.HALF_UP);
    }

    public static String trimmed(String value, int max) {
        if (value == null) {
            return null;
        }
        String t = value.trim();
        if (t.isEmpty()) {
            return null;
        }
        return t.length() > max ? t.substring(0, max) : t;
    }

    /** PREFIX-YYYY-NNNNNN from a database sequence, so numbers are unique and never reused. */
    public String nextNumber(String sequence, String prefix) {
        Long n = jdbc.jdbc().getJdbcOperations().queryForObject("SELECT nextval('" + sequence + "')", Long.class);
        return prefix + "-" + Year.now().getValue() + "-" + String.format("%06d", n);
    }

    public List<Long> businessMemberIds(Long businessId) {
        return jdbc.jdbc().queryForList("""
                SELECT DISTINCT om.user_id FROM organization_members om
                  JOIN businesses b ON b.organization_id = om.organization_id
                 WHERE b.id = :id AND om.deleted_at IS NULL
                """, jdbc.params().addValue("id", businessId), Long.class);
    }

    public List<Long> organizationMemberIds(Long organizationId) {
        return jdbc.jdbc().queryForList("""
                SELECT DISTINCT user_id FROM organization_members
                 WHERE organization_id = :id AND deleted_at IS NULL
                """, jdbc.params().addValue("id", organizationId), Long.class);
    }

    public List<Long> superAdminIds() {
        return jdbc.jdbc().queryForList("""
                SELECT DISTINCT mr.user_id FROM member_roles mr
                  JOIN roles r ON r.id = mr.role_id
                 WHERE r.code = 'SUPER_ADMIN' AND mr.deleted_at IS NULL
                """, jdbc.params(), Long.class);
    }

    public void notifyUsers(List<Long> userIds, String eventType, String title, String message, Long referenceId) {
        for (Long id : userIds) {
            userRepository.findById(id).ifPresent(u -> {
                try {
                    notifications.notify(u, eventType, title, message, referenceId);
                } catch (RuntimeException e) {
                    log.warn("Could not notify user {} ({}): {}", id, eventType, e.getMessage());
                }
            });
        }
    }
}
