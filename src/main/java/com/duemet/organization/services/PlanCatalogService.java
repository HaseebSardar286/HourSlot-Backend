package com.duemet.organization.services;

import com.duemet.shared.jdbc.JdbcSupport;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.*;

/**
 * The plan catalogue: plans, the feature list, and each plan's value for each feature.
 * Super admins edit all of it (Admin → Billing → Plans); owners and the pricing page read it.
 *
 * Value rules: LIMIT features hold a whole number, -1 = unlimited; FEATURE features hold true/false.
 */
@Service
public class PlanCatalogService {

    public static final int UNLIMITED = -1;

    private final JdbcSupport jdbc;
    private final com.duemet.organization.repository.AuditEventRepository auditEvents;

    public PlanCatalogService(JdbcSupport jdbc, com.duemet.organization.repository.AuditEventRepository auditEvents) {
        this.jdbc = jdbc;
        this.auditEvents = auditEvents;
    }

    /** Every admin change to plans lands in the audit log (Admin → Audit logs), details in after_state. */
    private final Audit audit = new Audit();

    private final class Audit {
        void record(Long adminId, String action, String entityType, Long entityId, Map<String, ?> details) {
            auditEvents.save(com.duemet.organization.model.AuditEvent.builder()
                    .actor(adminId == null ? null : com.duemet.identity.model.User.builder().id(adminId).build())
                    .action(action)
                    .entityType(entityType)
                    .entityId(entityId)
                    .afterState(new LinkedHashMap<>(details))
                    .build());
        }
    }

    // ------------------------------------------------------------------ reads

    /** Feature list in display order. {@code visibleOnly} = what owners and the pricing page see. */
    public List<Map<String, Object>> features(boolean visibleOnly) {
        return jdbc.jdbc().queryForList("""
                SELECT code, label, kind, unit, description, sort_order AS "sortOrder", visible, enforced
                FROM plan_features
                """ + (visibleOnly ? " WHERE visible " : "") + " ORDER BY sort_order, label", Map.of());
    }

    /** Plans with their values. {@code includeHidden} = admin view (hidden plans too). */
    public List<Map<String, Object>> plans(boolean includeHidden) {
        List<Map<String, Object>> plans = jdbc.jdbc().queryForList("""
                SELECT p.id, p.code, p.name, p.description, p.price, p.yearly_price AS "yearlyPrice", p.currency,
                       p.billing_interval AS "billingInterval", p.is_active AS active, p.highlight,
                       p.sort_order AS "sortOrder", p.safepay_plan_id AS "safepayPlanId",
                       (SELECT count(*) FROM organization_subscriptions s
                         WHERE s.plan_id = p.id AND s.status IN ('ACTIVE', 'TRIALING')) AS subscribers
                FROM subscription_plans p
                """ + (includeHidden ? "" : " WHERE p.is_active ") + " ORDER BY p.sort_order, p.price", Map.of());
        Map<Long, Map<String, Object>> values = new HashMap<>();
        for (Map<String, Object> row : jdbc.jdbc().queryForList(
                "SELECT plan_id, entitlement_code, value_type, value FROM plan_entitlements", Map.of())) {
            values.computeIfAbsent(((Number) row.get("plan_id")).longValue(), k -> new LinkedHashMap<>())
                    .put((String) row.get("entitlement_code"), coerce((String) row.get("value_type"), (String) row.get("value")));
        }
        for (Map<String, Object> p : plans) {
            p.put("values", values.getOrDefault(((Number) p.get("id")).longValue(), new LinkedHashMap<>()));
        }
        return plans;
    }

    // ------------------------------------------------------------------ plans (admin)

    @Transactional
    public Map<String, Object> createPlan(Map<String, Object> body, Long adminId) {
        String code = requireCode(str(body.get("code")), "Plan code");
        if (jdbc.exists("SELECT count(*) FROM subscription_plans WHERE code = :c", jdbc.params().addValue("c", code))) {
            throw new IllegalArgumentException("A plan with code " + code + " already exists.");
        }
        String name = requireText(str(body.get("name")), "Plan name");
        Long id = jdbc.insert("""
                INSERT INTO subscription_plans (code, name, billing_interval, price, yearly_price, currency, is_active,
                                                sort_order, description, highlight, features)
                VALUES (:code, :name, 'MONTH', :price, :yearly, 'PKR', :active, :sort, :desc, :highlight, '{}'::jsonb)
                """, planParams(body).addValue("code", code).addValue("name", name));
        // A new plan starts with every feature off / zero so nothing is given away by accident.
        jdbc.update("""
                INSERT INTO plan_entitlements (plan_id, entitlement_code, value_type, value)
                SELECT :id, f.code, CASE f.kind WHEN 'LIMIT' THEN 'INT' ELSE 'BOOL' END,
                       CASE f.kind WHEN 'LIMIT' THEN '0' ELSE 'false' END
                FROM plan_features f
                ON CONFLICT (plan_id, entitlement_code) DO NOTHING
                """, jdbc.params().addValue("id", id));
        audit.record(adminId, "PLAN_CREATED", "subscription_plan", id, Map.of("code", code, "name", name));
        return plan(id);
    }

    @Transactional
    public Map<String, Object> updatePlan(long id, Map<String, Object> body, Long adminId) {
        Map<String, Object> before = plan(id);
        String name = requireText(str(body.getOrDefault("name", before.get("name"))), "Plan name");
        MapSqlParams p = new MapSqlParams(planParams(body, before).addValue("id", id).addValue("name", name));
        boolean deactivating = Boolean.FALSE.equals(p.params.getValue("active")) && Boolean.TRUE.equals(before.get("active"));
        if (deactivating && "STARTER".equals(before.get("code"))) {
            throw new IllegalArgumentException("The free Starter plan can't be hidden: it's where businesses go when a plan ends.");
        }
        jdbc.update("""
                UPDATE subscription_plans SET name = :name, price = :price, yearly_price = :yearly, is_active = :active,
                       sort_order = :sort, description = :desc, highlight = :highlight
                WHERE id = :id
                """, p.params);
        audit.record(adminId, "PLAN_UPDATED", "subscription_plan", id, Map.of("before", summary(before), "after", summary(plan(id))));
        return plan(id);
    }

    /** Deletes a plan nobody has ever used; otherwise only hiding is allowed (keeps invoices and history valid). */
    @Transactional
    public void deletePlan(long id, Long adminId) {
        Map<String, Object> plan = plan(id);
        if ("STARTER".equals(plan.get("code"))) {
            throw new IllegalArgumentException("The free Starter plan can't be deleted.");
        }
        boolean used = jdbc.exists("SELECT count(*) FROM organization_subscriptions WHERE plan_id = :id", jdbc.params().addValue("id", id))
                || jdbc.exists("SELECT count(*) FROM subscription_invoices WHERE plan_id = :id", jdbc.params().addValue("id", id));
        if (used) {
            throw new IllegalArgumentException("This plan has been used by businesses, so it can only be hidden, not deleted.");
        }
        jdbc.update("DELETE FROM subscription_plans WHERE id = :id", jdbc.params().addValue("id", id));
        audit.record(adminId, "PLAN_DELETED", "subscription_plan", id, Map.of("code", plan.get("code")));
    }

    /** Saves the plan × feature grid in one go: {planCode: {featureCode: value}}. */
    @Transactional
    public List<Map<String, Object>> saveValues(Map<String, Map<String, Object>> grid, Long adminId) {
        Map<String, String> kinds = new HashMap<>();
        for (Map<String, Object> f : features(false)) {
            kinds.put((String) f.get("code"), (String) f.get("kind"));
        }
        int changed = 0;
        for (Map.Entry<String, Map<String, Object>> planEntry : grid.entrySet()) {
            Long planId = jdbc.findOne("SELECT id FROM subscription_plans WHERE code = :c",
                    jdbc.params().addValue("c", planEntry.getKey()), (rs, i) -> rs.getLong(1))
                    .orElseThrow(() -> new IllegalArgumentException("Unknown plan " + planEntry.getKey()));
            for (Map.Entry<String, Object> cell : planEntry.getValue().entrySet()) {
                String kind = kinds.get(cell.getKey());
                if (kind == null) {
                    throw new IllegalArgumentException("Unknown feature " + cell.getKey());
                }
                String type = "LIMIT".equals(kind) ? "INT" : "BOOL";
                String value = "LIMIT".equals(kind) ? String.valueOf(limitValue(cell.getValue(), cell.getKey())) : String.valueOf(boolValue(cell.getValue()));
                changed += jdbc.update("""
                        INSERT INTO plan_entitlements (plan_id, entitlement_code, value_type, value)
                        VALUES (:p, :c, :t, :v)
                        ON CONFLICT (plan_id, entitlement_code) DO UPDATE SET value_type = EXCLUDED.value_type, value = EXCLUDED.value
                        WHERE plan_entitlements.value IS DISTINCT FROM EXCLUDED.value
                        """, jdbc.params().addValue("p", planId).addValue("c", cell.getKey()).addValue("t", type).addValue("v", value));
            }
        }
        audit.record(adminId, "PLAN_VALUES_SAVED", "subscription_plan", null, Map.of("changedCells", changed, "grid", grid));
        return plans(true);
    }

    // ------------------------------------------------------------------ features (admin)

    @Transactional
    public Map<String, Object> createFeature(Map<String, Object> body, Long adminId) {
        String code = requireCode(str(body.get("code")), "Feature code");
        if (jdbc.exists("SELECT count(*) FROM plan_features WHERE code = :c", jdbc.params().addValue("c", code))) {
            throw new IllegalArgumentException("A feature with code " + code + " already exists.");
        }
        String kind = "LIMIT".equalsIgnoreCase(str(body.get("kind"))) ? "LIMIT" : "FEATURE";
        jdbc.update("""
                INSERT INTO plan_features (code, label, kind, unit, description, sort_order, visible, enforced)
                VALUES (:code, :label, :kind, :unit, :desc, :sort, :visible, FALSE)
                """, featureParams(body, null).addValue("code", code).addValue("kind", kind));
        // Every plan gets the feature switched off / zero until the admin sets it.
        jdbc.update("""
                INSERT INTO plan_entitlements (plan_id, entitlement_code, value_type, value)
                SELECT id, :code, :type, :value FROM subscription_plans
                ON CONFLICT (plan_id, entitlement_code) DO NOTHING
                """, jdbc.params().addValue("code", code)
                .addValue("type", "LIMIT".equals(kind) ? "INT" : "BOOL")
                .addValue("value", "LIMIT".equals(kind) ? "0" : "false"));
        audit.record(adminId, "PLAN_FEATURE_CREATED", "plan_feature", null, Map.of("code", code, "kind", kind));
        return feature(code);
    }

    @Transactional
    public Map<String, Object> updateFeature(String code, Map<String, Object> body, Long adminId) {
        Map<String, Object> before = feature(code);
        jdbc.update("""
                UPDATE plan_features SET label = :label, unit = :unit, description = :desc, sort_order = :sort,
                       visible = :visible, updated_at = now()
                WHERE code = :code
                """, featureParams(body, before).addValue("code", code));
        audit.record(adminId, "PLAN_FEATURE_UPDATED", "plan_feature", null, Map.of("code", code));
        return feature(code);
    }

    /** Only admin-added (not enforced) features can be deleted; built-in ones can be hidden instead. */
    @Transactional
    public void deleteFeature(String code, Long adminId) {
        Map<String, Object> f = feature(code);
        if (Boolean.TRUE.equals(f.get("enforced"))) {
            throw new IllegalArgumentException("Built-in features can be hidden but not deleted.");
        }
        jdbc.update("DELETE FROM plan_entitlements WHERE entitlement_code = :c", jdbc.params().addValue("c", code));
        jdbc.update("DELETE FROM plan_features WHERE code = :c", jdbc.params().addValue("c", code));
        audit.record(adminId, "PLAN_FEATURE_DELETED", "plan_feature", null, Map.of("code", code));
    }

    // ------------------------------------------------------------------ one business (admin)

    /** Plan, period, overrides and usage of one organisation. */
    public Map<String, Object> organizationPlan(long organizationId) {
        Map<String, Object> out = new LinkedHashMap<>();
        jdbc.jdbc().queryForList("""
                SELECT s.id, p.code AS "planCode", p.name AS "planName", s.status,
                       s.current_period_start AS "periodStart", s.current_period_end AS "periodEnd",
                       s.complimentary, s.admin_note AS "adminNote", s.entitlement_overrides::text AS overrides
                FROM organization_subscriptions s JOIN subscription_plans p ON p.id = s.plan_id
                WHERE s.organization_id = :o AND s.status IN ('ACTIVE', 'TRIALING')
                ORDER BY s.created_at DESC LIMIT 1
                """, Map.of("o", organizationId)).stream().findFirst().ifPresent(out::putAll);
        return out;
    }

    /** Custom values for one business on top of its plan: {featureCode: value}; null/"" removes an override. */
    @Transactional
    public void setOverrides(long subscriptionId, Map<String, Object> overrides, Long adminId) {
        Map<String, String> kinds = new HashMap<>();
        for (Map<String, Object> f : features(false)) {
            kinds.put((String) f.get("code"), (String) f.get("kind"));
        }
        Map<String, Object> clean = new LinkedHashMap<>();
        for (Map.Entry<String, Object> e : overrides.entrySet()) {
            String kind = kinds.get(e.getKey());
            if (kind == null) {
                throw new IllegalArgumentException("Unknown feature " + e.getKey());
            }
            if (e.getValue() == null || "".equals(e.getValue())) {
                continue;
            }
            clean.put(e.getKey(), "LIMIT".equals(kind) ? limitValue(e.getValue(), e.getKey()) : boolValue(e.getValue()));
        }
        jdbc.update("""
                UPDATE organization_subscriptions SET entitlement_overrides = :o, updated_at = now(), version = version + 1
                WHERE id = :id
                """, jdbc.params().addValue("id", subscriptionId).addValue("o", clean.isEmpty() ? null : jdbc.jsonb(clean)));
        audit.record(adminId, "PLAN_OVERRIDES_SET", "organization_subscription", subscriptionId, Map.of("overrides", clean));
    }

    /**
     * Moves a business to a plan for {@code days} at no charge (trial, partner, apology). No renewal invoice is
     * raised; the daily billing job puts it back on Starter when the period ends.
     */
    @Transactional
    public void grantPlan(long organizationId, String planCode, int days, String note, Long adminId) {
        if (days < 1 || days > 730) {
            throw new IllegalArgumentException("Days must be between 1 and 730.");
        }
        Long planId = jdbc.findOne("SELECT id FROM subscription_plans WHERE code = :c",
                jdbc.params().addValue("c", planCode), (rs, i) -> rs.getLong(1))
                .orElseThrow(() -> new IllegalArgumentException("Unknown plan " + planCode));
        Long subId = jdbc.findOne("""
                SELECT id FROM organization_subscriptions WHERE organization_id = :o AND status IN ('ACTIVE', 'TRIALING')
                ORDER BY created_at DESC LIMIT 1
                """, jdbc.params().addValue("o", organizationId), (rs, i) -> rs.getLong(1)).orElse(null);
        LocalDateTime now = LocalDateTime.now();
        var params = jdbc.params().addValue("o", organizationId).addValue("p", planId)
                .addValue("ps", JdbcSupport.ts(now)).addValue("pe", JdbcSupport.ts(now.plusDays(days)))
                .addValue("note", note == null || note.isBlank() ? null : note.trim());
        if (subId == null) {
            jdbc.update("""
                    INSERT INTO organization_subscriptions (organization_id, plan_id, status, current_period_start,
                                                            current_period_end, complimentary, admin_note)
                    VALUES (:o, :p, 'ACTIVE', :ps, :pe, TRUE, :note)
                    """, params);
        } else {
            jdbc.update("""
                    UPDATE organization_subscriptions SET plan_id = :p, status = 'ACTIVE', current_period_start = :ps,
                           current_period_end = :pe, complimentary = TRUE, admin_note = :note, cancel_at_period_end = FALSE,
                           updated_at = now(), version = version + 1
                    WHERE id = :id
                    """, params.addValue("id", subId));
        }
        audit.record(adminId, "PLAN_GRANTED", "organization", organizationId,
                Map.of("plan", planCode, "days", days, "note", note == null ? "" : note));
    }

    // ------------------------------------------------------------------ helpers

    public Map<String, Object> plan(long id) {
        return plans(true).stream().filter(p -> ((Number) p.get("id")).longValue() == id).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("Plan not found."));
    }

    public Map<String, Object> feature(String code) {
        return features(false).stream().filter(f -> code.equals(f.get("code"))).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("Feature not found."));
    }

    private static Map<String, Object> summary(Map<String, Object> p) {
        Map<String, Object> s = new LinkedHashMap<>();
        for (String k : List.of("name", "price", "yearlyPrice", "active", "highlight", "sortOrder", "description")) {
            s.put(k, p.get(k));
        }
        return s;
    }

    private org.springframework.jdbc.core.namedparam.MapSqlParameterSource planParams(Map<String, Object> body) {
        return planParams(body, Map.of());
    }

    private org.springframework.jdbc.core.namedparam.MapSqlParameterSource planParams(Map<String, Object> body, Map<String, Object> before) {
        BigDecimal price = money(body.containsKey("price") ? body.get("price") : before.get("price"), "Monthly price");
        Object yearlyRaw = body.containsKey("yearlyPrice") ? body.get("yearlyPrice") : before.get("yearlyPrice");
        BigDecimal yearly = yearlyRaw == null || "".equals(yearlyRaw) ? null : money(yearlyRaw, "Yearly price");
        Object desc = body.containsKey("description") ? body.get("description") : before.get("description");
        String description = desc == null ? null : String.valueOf(desc).trim();
        if (description != null && description.length() > 300) {
            throw new IllegalArgumentException("Description must be 300 characters or fewer.");
        }
        return jdbc.params()
                .addValue("price", price)
                .addValue("yearly", yearly)
                .addValue("active", boolValue(body.containsKey("active") ? body.get("active") : before.getOrDefault("active", true)))
                .addValue("highlight", boolValue(body.containsKey("highlight") ? body.get("highlight") : before.getOrDefault("highlight", false)))
                .addValue("sort", intValue(body.containsKey("sortOrder") ? body.get("sortOrder") : before.getOrDefault("sortOrder", 100)))
                .addValue("desc", description == null || description.isEmpty() ? null : description);
    }

    private org.springframework.jdbc.core.namedparam.MapSqlParameterSource featureParams(Map<String, Object> body, Map<String, Object> before) {
        Map<String, Object> b = before == null ? Map.of() : before;
        String label = requireText(str(body.containsKey("label") ? body.get("label") : b.get("label")), "Feature name");
        Object unit = body.containsKey("unit") ? body.get("unit") : b.get("unit");
        Object desc = body.containsKey("description") ? body.get("description") : b.get("description");
        return jdbc.params()
                .addValue("label", label)
                .addValue("unit", unit == null || String.valueOf(unit).isBlank() ? null : String.valueOf(unit).trim())
                .addValue("desc", desc == null || String.valueOf(desc).isBlank() ? null : String.valueOf(desc).trim())
                .addValue("sort", intValue(body.containsKey("sortOrder") ? body.get("sortOrder") : b.getOrDefault("sortOrder", 500)))
                .addValue("visible", boolValue(body.containsKey("visible") ? body.get("visible") : b.getOrDefault("visible", true)));
    }

    static Object coerce(String type, String raw) {
        if (raw == null) return null;
        if ("BOOL".equalsIgnoreCase(type) || "BOOLEAN".equalsIgnoreCase(type)) return Boolean.parseBoolean(raw);
        if ("INT".equalsIgnoreCase(type) || "INTEGER".equalsIgnoreCase(type)) {
            try {
                int n = Integer.parseInt(raw.trim());
                return n < 0 ? UNLIMITED : n;
            } catch (NumberFormatException e) {
                return 0;
            }
        }
        return raw;
    }

    private static int limitValue(Object v, String code) {
        if (v == null) throw new IllegalArgumentException(code + ": enter a number or Unlimited.");
        String s = String.valueOf(v).trim();
        if (s.equalsIgnoreCase("unlimited") || s.equals("-1")) return UNLIMITED;
        try {
            int n = new BigDecimal(s).intValueExact();
            if (n < 0) throw new IllegalArgumentException(code + ": use 0 or more, or Unlimited.");
            return n;
        } catch (ArithmeticException | NumberFormatException e) {
            throw new IllegalArgumentException(code + ": enter a whole number or Unlimited.");
        }
    }

    private static boolean boolValue(Object v) {
        return v instanceof Boolean b ? b : Boolean.parseBoolean(String.valueOf(v));
    }

    private static int intValue(Object v) {
        if (v instanceof Number n) return n.intValue();
        try {
            return Integer.parseInt(String.valueOf(v).trim());
        } catch (NumberFormatException e) {
            return 100;
        }
    }

    private static BigDecimal money(Object v, String what) {
        try {
            BigDecimal d = new BigDecimal(String.valueOf(v).trim());
            if (d.signum() < 0) throw new IllegalArgumentException(what + " can't be negative.");
            return d.setScale(2, java.math.RoundingMode.HALF_UP);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(what + " must be a number.");
        }
    }

    private static String str(Object v) {
        return v == null ? null : String.valueOf(v).trim();
    }

    private static String requireText(String v, String what) {
        if (v == null || v.isBlank()) throw new IllegalArgumentException(what + " is required.");
        if (v.length() > 120) throw new IllegalArgumentException(what + " must be 120 characters or fewer.");
        return v;
    }

    private static String requireCode(String v, String what) {
        String code = v == null ? "" : v.trim();
        if (!code.matches("[A-Za-z][A-Za-z0-9_]{1,40}")) {
            throw new IllegalArgumentException(what + ": letters, numbers and _ only (e.g. PRO or online_store).");
        }
        return what.startsWith("Plan") ? code.toUpperCase(Locale.ROOT) : code.toLowerCase(Locale.ROOT);
    }

    private record MapSqlParams(org.springframework.jdbc.core.namedparam.MapSqlParameterSource params) {}
}
