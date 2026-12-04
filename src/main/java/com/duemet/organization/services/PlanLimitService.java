package com.duemet.organization.services;

import com.duemet.organization.model.Organization;
import com.duemet.shared.jdbc.JdbcSupport;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.*;

/**
 * Keeps branches, staff and home-service areas within the plan's limits. When a business is over a limit
 * (downgrade, expiry, unconfirmed payment) the extras are frozen: not bookable and hidden publicly, but kept,
 * along with their existing bookings. By default the newest extras freeze; the owner can choose which stay
 * active. When the limit allows more again, frozen items are unfrozen automatically (oldest first).
 */
@Service
public class PlanLimitService {

    private static final Logger log = LogManager.getLogger(PlanLimitService.class);

    /** One limited resource. "Live" = in use; "frozen" = frozen by the plan; others (owner-paused) are left alone. */
    record Kind(String key, String limitCode, String label, String list, String freeze, String unfreeze) {}

    static final List<Kind> KINDS = List.of(
            new Kind("branches", EntitlementService.MAX_BRANCHES, "branches", """
                    SELECT br.id, br.name, b.name AS business, br.created_at,
                           (br.is_active AND NOT br.plan_frozen) AS live, br.plan_frozen AS frozen
                      FROM branches br JOIN businesses b ON b.id = br.business_id
                     WHERE b.organization_id = :o AND br.deleted_at IS NULL AND b.deleted_at IS NULL
                       AND NOT COALESCE(br.is_implicit, FALSE)
                     ORDER BY br.created_at, br.id
                    """,
                    "UPDATE branches SET plan_frozen = TRUE, is_active = FALSE, updated_at = NOW() WHERE id IN (:ids)",
                    "UPDATE branches SET plan_frozen = FALSE, is_active = TRUE, updated_at = NOW() WHERE id IN (:ids) AND plan_frozen"),
            new Kind("staff", EntitlementService.MAX_STAFF, "staff members", """
                    SELECT s.id, s.display_name AS name, br.name AS business, s.created_at,
                           (s.is_active AND NOT s.plan_frozen) AS live, s.plan_frozen AS frozen
                      FROM staff s JOIN branches br ON br.id = s.branch_id JOIN businesses b ON b.id = br.business_id
                     WHERE b.organization_id = :o AND s.deleted_at IS NULL AND br.deleted_at IS NULL
                       AND NOT COALESCE(s.is_implicit, FALSE)
                     ORDER BY s.created_at, s.id
                    """,
                    "UPDATE staff SET plan_frozen = TRUE, is_active = FALSE, updated_at = NOW() WHERE id IN (:ids)",
                    "UPDATE staff SET plan_frozen = FALSE, is_active = TRUE, updated_at = NOW() WHERE id IN (:ids) AND plan_frozen"),
            new Kind("areas", EntitlementService.MAX_SERVICE_AREAS, "home-service areas", """
                    SELECT sa.id, COALESCE(ga.name, sa.area_name, 'Area') AS name, b.name AS business, sa.created_at,
                           (UPPER(COALESCE(sa.status, 'ACTIVE')) = 'ACTIVE') AS live, (sa.status = 'PLAN_FROZEN') AS frozen
                      FROM business_service_areas sa JOIN businesses b ON b.id = sa.business_id
                      LEFT JOIN geo_areas ga ON ga.id = sa.geo_area_id
                     WHERE b.organization_id = :o AND sa.deleted_at IS NULL AND b.deleted_at IS NULL
                     ORDER BY sa.created_at, sa.id
                    """,
                    "UPDATE business_service_areas SET status = 'PLAN_FROZEN', updated_at = NOW() WHERE id IN (:ids)",
                    "UPDATE business_service_areas SET status = 'ACTIVE', updated_at = NOW() WHERE id IN (:ids) AND status = 'PLAN_FROZEN'"));

    private final JdbcSupport jdbc;
    private final EntitlementService entitlements;

    public PlanLimitService(JdbcSupport jdbc, EntitlementService entitlements) {
        this.jdbc = jdbc;
        this.entitlements = entitlements;
    }

    private static Organization org(Long id) {
        Organization o = new Organization();
        o.setId(id);
        return o;
    }

    private List<Map<String, Object>> items(Kind k, Long orgId) {
        return jdbc.jdbc().queryForList(k.list(), jdbc.params().addValue("o", orgId));
    }

    private static boolean flag(Map<String, Object> row, String key) {
        return Boolean.TRUE.equals(row.get(key));
    }

    private static Long id(Map<String, Object> row) {
        return ((Number) row.get("id")).longValue();
    }

    /** Freeze the newest extras over each limit; unfreeze (oldest first) while there is room. Returns changes made. */
    @Transactional
    public int reconcile(Long orgId) {
        int changes = 0;
        for (Kind k : KINDS) {
            int limit = entitlements.limitOf(org(orgId), k.limitCode());
            List<Map<String, Object>> rows = items(k, orgId);
            List<Long> live = rows.stream().filter(r -> flag(r, "live")).map(PlanLimitService::id).toList();
            List<Long> frozen = rows.stream().filter(r -> flag(r, "frozen")).map(PlanLimitService::id).toList();
            if (limit < 0) {
                changes += apply(k.unfreeze(), frozen);
            } else if (live.size() > limit) {
                changes += apply(k.freeze(), live.subList(limit, live.size())); // keep the oldest
            } else if (live.size() < limit && !frozen.isEmpty()) {
                changes += apply(k.unfreeze(), frozen.subList(0, Math.min(frozen.size(), limit - live.size())));
            }
        }
        if (changes > 0) {
            log.info("Plan limits: {} item(s) frozen/unfrozen for organization {}", changes, orgId);
        }
        return changes;
    }

    private int apply(String sql, List<Long> ids) {
        return ids.isEmpty() ? 0 : jdbc.update(sql, jdbc.params().addValue("ids", ids));
    }

    /** Per resource: the limit and every item with its state, for the owner's "choose what stays active" screen. */
    @Transactional
    public List<Map<String, Object>> overview(Long orgId) {
        reconcile(orgId);
        List<Map<String, Object>> out = new ArrayList<>();
        for (Kind k : KINDS) {
            int limit = entitlements.limitOf(org(orgId), k.limitCode());
            List<Map<String, Object>> rows = items(k, orgId);
            List<Map<String, Object>> list = new ArrayList<>();
            for (Map<String, Object> r : rows) {
                if (!flag(r, "live") && !flag(r, "frozen")) continue; // owner-paused: not part of the choice
                Map<String, Object> v = new LinkedHashMap<>();
                v.put("id", id(r));
                v.put("name", r.get("name"));
                v.put("where", r.get("business"));
                v.put("frozen", flag(r, "frozen"));
                list.add(v);
            }
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("kind", k.key());
            m.put("label", k.label());
            m.put("limit", limit);
            m.put("frozenCount", list.stream().filter(v -> Boolean.TRUE.equals(v.get("frozen"))).count());
            m.put("items", list);
            out.add(m);
        }
        return out;
    }

    /** The owner picks which items stay active (at most the limit); the rest of the in-use or frozen ones freeze. */
    @Transactional
    public void choose(Long orgId, String kind, List<Long> keepIds) {
        Kind k = KINDS.stream().filter(x -> x.key().equals(kind)).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("Unknown item type."));
        int limit = entitlements.limitOf(org(orgId), k.limitCode());
        Set<Long> keep = new LinkedHashSet<>(keepIds == null ? List.of() : keepIds);
        if (limit >= 0 && keep.size() > limit) {
            throw new IllegalArgumentException("Your plan allows " + limit + " " + k.label() + ". Choose up to " + limit + ".");
        }
        List<Long> candidates = items(k, orgId).stream().filter(r -> flag(r, "live") || flag(r, "frozen"))
                .map(PlanLimitService::id).toList();
        if (!candidates.containsAll(keep)) {
            throw new IllegalArgumentException("One of those isn't yours.");
        }
        apply(k.freeze(), candidates.stream().filter(id -> !keep.contains(id)).toList());
        apply(k.unfreeze(), new ArrayList<>(keep));
    }

    /** Can a paused item be resumed without going over the limit? */
    public boolean hasRoom(Long orgId, String kind) {
        Kind k = KINDS.stream().filter(x -> x.key().equals(kind)).findFirst().orElseThrow();
        int limit = entitlements.limitOf(org(orgId), k.limitCode());
        return limit < 0 || items(k, orgId).stream().filter(r -> flag(r, "live")).count() < limit;
    }

    /** Safety sweep: catches plan changes made by time (expiry, unconfirmed payments) and any missed hook. */
    @Scheduled(fixedDelayString = "${duemet.plan-limits.sweep-ms:300000}", initialDelay = 120_000)
    public void sweep() {
        List<Long> orgs = jdbc.jdbc().queryForList("SELECT id FROM organizations WHERE deleted_at IS NULL",
                jdbc.params(), Long.class);
        for (Long o : orgs) {
            try {
                reconcile(o);
            } catch (RuntimeException ex) {
                log.warn("Plan limit sweep failed for organization {}: {}", o, ex.getMessage());
            }
        }
    }
}
