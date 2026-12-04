package com.duemet.frontdesk;

import com.duemet.identity.model.User;
import com.duemet.identity.repository.UserRepository;
import com.duemet.notification.services.NotificationService;
import com.duemet.organization.repository.BusinessRepository;
import com.duemet.organization.services.TenancyService;
import com.duemet.shared.jdbc.JdbcSupport;
import org.springframework.stereotype.Component;

import java.time.DateTimeException;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Shared lookups for the front desk and staff operations: branch clocks, staff ownership, settings, notices. */
@Component
public class OpsSupport {

    private final JdbcSupport jdbc;
    private final UserRepository userRepository;
    private final BusinessRepository businessRepository;
    private final TenancyService tenancyService;
    private final NotificationService notificationService;

    public OpsSupport(JdbcSupport jdbc, UserRepository userRepository, BusinessRepository businessRepository,
                      TenancyService tenancyService, NotificationService notificationService) {
        this.jdbc = jdbc;
        this.userRepository = userRepository;
        this.businessRepository = businessRepository;
        this.tenancyService = tenancyService;
        this.notificationService = notificationService;
    }

    public JdbcSupport jdbc() {
        return jdbc;
    }

    /** Branch zone, then business zone, then the server zone (bookings are stored as branch wall-clock time). */
    public ZoneId zone(Long businessId, Long branchId) {
        List<String> zones = jdbc.jdbc().queryForList("""
                SELECT COALESCE(NULLIF(TRIM(br.timezone), ''), NULLIF(TRIM(bz.timezone), ''))
                FROM businesses bz LEFT JOIN branches br ON br.business_id = bz.id AND br.id = :br
                WHERE bz.id = :b
                ORDER BY br.id NULLS LAST LIMIT 1
                """, jdbc.params().addValue("b", businessId).addValue("br", branchId), String.class);
        String id = zones.isEmpty() ? null : zones.get(0);
        if (id != null) {
            try {
                return ZoneId.of(id);
            } catch (DateTimeException ignored) {
                // fall back
            }
        }
        return ZoneId.systemDefault();
    }

    public LocalDateTime now(Long businessId, Long branchId) {
        return LocalDateTime.now(zone(businessId, branchId)).withSecond(0).withNano(0);
    }

    public List<Map<String, Object>> branches(Long businessId) {
        return jdbc.jdbc().queryForList("""
                SELECT id, name FROM branches WHERE business_id = :b AND deleted_at IS NULL AND NOT plan_frozen
                ORDER BY sort_order, id
                """, Map.of("b", businessId));
    }

    /** A branch of this business, or the first one when none is given. Null if the business has none. */
    public Long branchOrDefault(Long businessId, Long branchId) {
        List<Map<String, Object>> all = branches(businessId);
        if (branchId != null) {
            for (Map<String, Object> b : all) {
                if (branchId.equals(((Number) b.get("id")).longValue())) {
                    return branchId;
                }
            }
            throw new IllegalArgumentException("That branch is not part of your business.");
        }
        return all.isEmpty() ? null : ((Number) all.get(0).get("id")).longValue();
    }

    /** Staff row (with business_id) when it belongs to this business, else an error. */
    public Map<String, Object> requireStaff(Long businessId, Long staffId) {
        List<Map<String, Object>> rows = jdbc.jdbc().queryForList("""
                SELECT s.id, s.display_name, s.branch_id, s.user_id, br.business_id
                FROM staff s JOIN branches br ON br.id = s.branch_id
                WHERE s.id = :s AND br.business_id = :b AND s.deleted_at IS NULL
                """, Map.of("s", staffId == null ? -1L : staffId, "b", businessId));
        if (rows.isEmpty()) {
            throw new IllegalArgumentException("Choose a member of your own team.");
        }
        return rows.get(0);
    }

    /** The staff profile linked to a login, if any. */
    public Map<String, Object> staffForUser(Long userId) {
        List<Map<String, Object>> rows = jdbc.jdbc().queryForList("""
                SELECT s.id, s.display_name, s.branch_id, br.business_id
                FROM staff s JOIN branches br ON br.id = s.branch_id
                WHERE s.user_id = :u AND s.deleted_at IS NULL
                """, Map.of("u", userId));
        return rows.isEmpty() ? null : rows.get(0);
    }

    public boolean isOwner(Long userId, Long businessId) {
        // Owners and managers only; staff are organisation members too.
        return businessRepository.findFirstManagedByUserId(userId)
                .map(b -> b.getId().equals(businessId)).orElse(false);
    }

    public Settings settings(Long businessId) {
        List<Map<String, Object>> rows = jdbc.jdbc().queryForList(
                "SELECT * FROM front_desk_settings WHERE business_id = :b", Map.of("b", businessId));
        if (rows.isEmpty()) {
            return Settings.DEFAULTS;
        }
        Map<String, Object> r = rows.get(0);
        return new Settings(((Number) r.get("late_grace_minutes")).intValue(), (Boolean) r.get("auto_no_show"),
                (Boolean) r.get("reminder_24h"), (Boolean) r.get("reminder_2h"), (Boolean) r.get("ask_confirmation"),
                (Boolean) r.get("self_join_queue"), ((Number) r.get("late_clock_in_minutes")).intValue());
    }

    public void notifyUser(Long userId, String type, String title, String message, Long refId) {
        if (userId == null) {
            return;
        }
        User user = userRepository.findById(userId).orElse(null);
        if (user != null) {
            notificationService.notify(user, type, title, message, refId);
        }
    }

    public void notifyOwner(Long businessId, String type, String title, String message, Long refId) {
        businessRepository.findById(businessId).flatMap(tenancyService::findOwner)
                .ifPresent(owner -> notificationService.notify(owner, type, title, message, refId));
    }

    public void notifyStaff(Long staffId, String type, String title, String message, Long refId) {
        List<Long> users = jdbc.jdbc().queryForList("SELECT user_id FROM staff WHERE id = :s AND user_id IS NOT NULL",
                Map.of("s", staffId), Long.class);
        if (!users.isEmpty()) {
            notifyUser(users.get(0), type, title, message, refId);
        }
    }

    public record Settings(int lateGraceMinutes, boolean autoNoShow, boolean reminder24h, boolean reminder2h,
                           boolean askConfirmation, boolean selfJoinQueue, int lateClockInMinutes) {
        public static final Settings DEFAULTS = new Settings(15, false, true, true, true, true, 10);

        public Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("lateGraceMinutes", lateGraceMinutes);
            m.put("autoNoShow", autoNoShow);
            m.put("reminder24h", reminder24h);
            m.put("reminder2h", reminder2h);
            m.put("askConfirmation", askConfirmation);
            m.put("selfJoinQueue", selfJoinQueue);
            m.put("lateClockInMinutes", lateClockInMinutes);
            return m;
        }
    }

    /**
     * Rows go to the browser as local wall-clock strings ("2026-11-22T14:30"), the same way the times were
     * written, instead of UTC instants that would shift the date.
     */
    public static List<Map<String, Object>> local(List<Map<String, Object>> rows) {
        for (Map<String, Object> row : rows) {
            local(row);
        }
        return rows;
    }

    public static Map<String, Object> local(Map<String, Object> row) {
        row.replaceAll((k, v) -> {
            if (v instanceof java.sql.Timestamp t) return t.toLocalDateTime().withNano(0).toString();
            if (v instanceof java.sql.Date d) return d.toLocalDate().toString();
            if (v instanceof java.sql.Time t) return t.toLocalTime().toString();
            return v;
        });
        return row;
    }

    public static String token() {
        byte[] bytes = new byte[18];
        new java.security.SecureRandom().nextBytes(bytes);
        return java.util.HexFormat.of().formatHex(bytes);
    }
}
