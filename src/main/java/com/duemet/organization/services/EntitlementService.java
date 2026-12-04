package com.duemet.organization.services;

import com.duemet.organization.model.Organization;
import com.duemet.organization.model.OrganizationSubscription;
import com.duemet.organization.model.PlanEntitlement;
import com.duemet.organization.model.SubscriptionPlan;
import com.duemet.organization.repository.BranchRepository;
import com.duemet.organization.repository.BusinessRepository;
import com.duemet.organization.repository.BusinessServiceAreaRepository;
import com.duemet.organization.repository.OrganizationSubscriptionRepository;
import com.duemet.organization.repository.PlanEntitlementRepository;
import com.duemet.organization.repository.StaffRepository;
import com.duemet.organization.repository.SubscriptionPlanRepository;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import com.duemet.shared.exception.PlanLimitException;

@Service
public class EntitlementService {

    public static final String MAX_BRANCHES = "max_branches";
    public static final String MAX_STAFF = "max_staff";
    public static final String MAX_BUSINESSES = "max_businesses";
    public static final String PEAK_PRICING = "peak_pricing";
    public static final String PACKAGES = "packages";
    public static final String WAITLIST = "waitlist";
    public static final String LAST_MINUTE_DEALS = "last_minute_deals";
    public static final String SMS_MONTHLY = "sms_monthly";
    public static final String YIELD_DASHBOARD = "yield_dashboard";
    public static final String WHITE_LABEL = "white_label";
    public static final String OWNER_REPLY = "owner_reply";
    public static final String HOME_SERVICE = "home_service";
    public static final String MAX_SERVICE_AREAS = "max_service_areas";
    public static final String MAX_QUOTES_MONTHLY = "max_quotes_monthly";
    public static final String MAX_BOOKINGS_MONTHLY = "max_bookings_monthly";
    public static final String PROMO_CODES = "promo_codes";
    public static final String CUSTOMER_RECORDS = "customer_records";
    public static final String FRONT_DESK = "front_desk";
    public static final String STAFF_TOOLS = "staff_tools";
    public static final String FULL_INSIGHTS = "full_insights";
    public static final String PRIORITY_SUPPORT = "priority_support";

    /** Business time zone for "this month" (all Duemet businesses are in Pakistan today). */
    public static final java.time.ZoneId BUSINESS_ZONE = java.time.ZoneId.of("Asia/Karachi");

    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    public static class OwnerPlanSnapshot {
        private String planCode;
        private String planName;
        private String status;
        private BigDecimal price;
        private String currency;
        private String billingInterval;
        private Map<String, Object> entitlements;
        private Map<String, Long> usage;
        private Map<String, String> unlocksAt;
        /** End of the paid period (null on Starter / no end); drives the renewal and grace banner. */
        private java.time.LocalDateTime periodEnd;
        /** Days after periodEnd before an unpaid plan drops to Starter. */
        private int graceDays;
    }

    private final SubscriptionPlanRepository subscriptionPlanRepository;
    private final PlanEntitlementRepository planEntitlementRepository;
    private final OrganizationSubscriptionRepository organizationSubscriptionRepository;
    private final BranchRepository branchRepository;
    private final StaffRepository staffRepository;
    private final BusinessRepository businessRepository;
    private final BusinessServiceAreaRepository businessServiceAreaRepository;
    private final com.duemet.shared.jdbc.JdbcSupport jdbc;

    public EntitlementService(
            SubscriptionPlanRepository subscriptionPlanRepository,
            PlanEntitlementRepository planEntitlementRepository,
            OrganizationSubscriptionRepository organizationSubscriptionRepository,
            BranchRepository branchRepository,
            StaffRepository staffRepository,
            BusinessRepository businessRepository,
            BusinessServiceAreaRepository businessServiceAreaRepository,
            com.duemet.shared.jdbc.JdbcSupport jdbc) {
        this.jdbc = jdbc;
        this.subscriptionPlanRepository = subscriptionPlanRepository;
        this.planEntitlementRepository = planEntitlementRepository;
        this.organizationSubscriptionRepository = organizationSubscriptionRepository;
        this.branchRepository = branchRepository;
        this.staffRepository = staffRepository;
        this.businessRepository = businessRepository;
        this.businessServiceAreaRepository = businessServiceAreaRepository;
    }

    @Transactional
    public OrganizationSubscription ensureStarter(Organization organization) {
        return organizationSubscriptionRepository.findActive(organization)
                .orElseGet(() -> {
                    SubscriptionPlan starter = subscriptionPlanRepository.findByCode("STARTER")
                            .orElseThrow(() -> new IllegalStateException("STARTER plan is not seeded"));
                    OrganizationSubscription created = OrganizationSubscription.builder()
                            .organization(organization)
                            .plan(starter)
                            .status("ACTIVE")
                            .cancelAtPeriodEnd(false)
                            .build();
                    return organizationSubscriptionRepository.save(created);
                });
    }

    @Transactional
    public OwnerPlanSnapshot snapshot(Organization organization) {
        OrganizationSubscription subscription = ensureStarter(organization);
        SubscriptionPlan plan = subscription.getPlan();
        Map<String, Object> entitlements = entitlementsOf(plan, subscription.getEntitlementOverrides());
        Map<String, Long> usage = new LinkedHashMap<>();
        usage.put("branches", countBranches(organization));
        usage.put("staff", countStaff(organization));
        usage.put("businesses", countBusinesses(organization));
        usage.put("serviceAreas", countServiceAreasForOrganization(organization.getId()));
        usage.put("bookingsThisMonth", countBookingsThisMonth(organization));

        // Load the plan catalogue once (was one query per plan per lookup: ~60 queries per call).
        List<PlanRows> catalogue = loadCatalogue();
        // For every visible feature the plan lacks (or every limit), the cheapest plan that offers more.
        Map<String, String> unlocksAt = new LinkedHashMap<>();
        for (Map<String, Object> f : jdbc.jdbc().queryForList(
                "SELECT code, kind FROM plan_features WHERE visible OR code = 'home_service' ORDER BY sort_order", Map.of())) {
            String code = (String) f.get("code");
            if ("LIMIT".equals(f.get("kind"))) {
                int cur = asInt(entitlements.get(code), 0);
                if (!isUnlimited(cur)) {
                    unlocksAt.put(code, firstPlanWithHigherLimit(catalogue, code, cur));
                }
            } else if (!asBoolean(entitlements.get(code))) {
                unlocksAt.put(code, firstPlanUnlocking(catalogue, code));
            }
        }

        return new OwnerPlanSnapshot(
                plan.getCode(),
                plan.getName(),
                subscription.getStatus(),
                plan.getPrice(),
                plan.getCurrency(),
                plan.getBillingInterval(),
                entitlements,
                usage,
                unlocksAt,
                subscription.getCurrentPeriodEnd(),
                7
        );
    }

    @Transactional
    public Map<String, Object> resolve(Organization organization) {
        return resolve(organization, true);
    }

    @Transactional(readOnly = true)
    public boolean allows(Organization organization, String entitlementCode) {
        if (organization == null) {
            return false;
        }
        return asBoolean(resolve(organization, false).get(entitlementCode));
    }

    @Transactional
    public void requireFeature(Organization organization, String entitlementCode, String featureName) {
        Map<String, Object> values = resolve(organization, true);
        if (asBoolean(values.get(entitlementCode))) {
            return;
        }
        SubscriptionPlan currentPlan = ensureStarter(organization).getPlan();
        String current = currentPlan.getName();
        String target = firstPlanUnlocking(above(currentPlan), entitlementCode);
        throw new PlanLimitException(
                entitlementCode,
                "Your " + current + " plan does not include " + featureName
                        + ". Upgrade to " + target + " to unlock it."
        );
    }

    @Transactional
    public void requireHeadroom(Organization organization, String limitCode, long currentCount, String unit) {
        Map<String, Object> values = resolve(organization, true);
        int max = asInt(values.get(limitCode), 0);
        if (isUnlimited(max) || currentCount < max) {
            return;
        }
        SubscriptionPlan currentPlan = ensureStarter(organization).getPlan();
        String current = currentPlan.getName();
        String target = firstPlanWithHigherLimit(above(currentPlan), limitCode, max);
        throw new PlanLimitException(
                limitCode,
                "Your " + current + " plan allows " + max + " " + unit
                        + ". Upgrade to " + target + " to add more."
        );
    }

    /** The organisation behind a business, as an id-only stub (enough for entitlement lookups). */
    public Organization organizationOfBusiness(Long businessId) {
        Long orgId = jdbc.findOne("SELECT organization_id FROM businesses WHERE id = :b",
                jdbc.params().addValue("b", businessId), (rs, i) -> com.duemet.shared.jdbc.JdbcSupport.getLong(rs, "organization_id"))
                .orElse(null);
        if (orgId == null) {
            return null;
        }
        Organization org = new Organization();
        org.setId(orgId);
        return org;
    }

    @Transactional
    public void requireFeatureForBusiness(Long businessId, String entitlementCode, String featureName) {
        Organization org = organizationOfBusiness(businessId);
        if (org != null) {
            requireFeature(org, entitlementCode, featureName);
        }
    }

    @Transactional(readOnly = true)
    public boolean allowsForBusiness(Long businessId, String entitlementCode) {
        Organization org = organizationOfBusiness(businessId);
        return org != null && allows(org, entitlementCode);
    }

    /** -1 means unlimited (old 999 values were converted to -1 by V46). */
    public static boolean isUnlimited(int value) {
        return value < 0;
    }

    /** The limit for this organisation (overrides applied), or -1 when unlimited. */
    @Transactional(readOnly = true)
    public int limitOf(Organization organization, String limitCode) {
        int v = asInt(resolve(organization, false).get(limitCode), 0);
        return isUnlimited(v) ? -1 : v;
    }

    /** Bookings created this calendar month (Pakistan time) for all of the organisation's branches; cancelled ones excluded. */
    public long countBookingsThisMonth(Organization organization) {
        java.time.ZonedDateTime start = java.time.LocalDate.now(BUSINESS_ZONE).withDayOfMonth(1).atStartOfDay(BUSINESS_ZONE);
        return jdbc.count("""
                SELECT count(*) FROM bookings bk
                JOIN branches br ON br.id = bk.branch_id
                JOIN businesses b ON b.id = br.business_id
                WHERE b.organization_id = :org
                  AND bk.created_at >= :start
                  AND bk.status NOT IN ('CANCELLED', 'CANCELED', 'REJECTED', 'EXPIRED')
                """, jdbc.params().addValue("org", organization.getId())
                .addValue("start", java.sql.Timestamp.from(start.toInstant())));
    }

    public long countBranches(Organization organization) {
        return branchRepository.countByOrganizationId(organization.getId());
    }

    public long countStaff(Organization organization) {
        return staffRepository.countByOrganizationId(organization.getId());
    }

    public long countBusinesses(Organization organization) {
        return businessRepository.countByOrganizationId(organization.getId());
    }

    public long countServiceAreas(com.duemet.organization.model.Business business) {
        return businessServiceAreaRepository.countByBusinessId(business.getId());
    }

    public long countServiceAreasForOrganization(Long organizationId) {
        return businessServiceAreaRepository.countByOrganizationId(organizationId);
    }

    private Map<String, Object> resolve(Organization organization, boolean persistStarter) {
        return organizationSubscriptionRepository.findActive(organization)
                .map(subscription -> entitlementsOf(subscription.getPlan(), subscription.getEntitlementOverrides()))
                .orElseGet(() -> {
                    if (persistStarter) {
                        OrganizationSubscription created = ensureStarter(organization);
                        return entitlementsOf(created.getPlan(), created.getEntitlementOverrides());
                    }
                    SubscriptionPlan starter = subscriptionPlanRepository.findByCodeWithEntitlements("STARTER")
                            .orElseThrow(() -> new IllegalStateException("STARTER plan is not seeded"));
                    return entitlementsOf(starter, null);
                });
    }

    private Map<String, Object> entitlementsOf(SubscriptionPlan plan, Map<String, Object> overrides) {
        Map<String, Object> values = new LinkedHashMap<>();
        List<PlanEntitlement> rows = plan.getEntitlements();
        if (rows == null || rows.isEmpty()) {
            rows = planEntitlementRepository.findByPlan(plan);
        }
        for (PlanEntitlement row : rows) {
            values.put(row.getEntitlementCode(), coerce(row.getValueType(), row.getValue()));
        }
        if (overrides != null) {
            values.putAll(overrides);
        }
        return values;
    }

    private record PlanRows(SubscriptionPlan plan, List<PlanEntitlement> rows) {}

    private List<PlanRows> loadCatalogue() {
        return subscriptionPlanRepository.findByActiveTrueOrderBySortOrderAsc().stream()
                .map(p -> new PlanRows(p, planEntitlementRepository.findByPlan(p)))
                .toList();
    }

    /** Plans that cost more than the current one: never suggest "upgrading" to a cheaper plan. */
    private List<PlanRows> above(SubscriptionPlan current) {
        java.math.BigDecimal price = current == null || current.getPrice() == null ? java.math.BigDecimal.ZERO : current.getPrice();
        return loadCatalogue().stream()
                .filter(pr -> pr.plan().getPrice() != null && pr.plan().getPrice().compareTo(price) > 0)
                .toList();
    }

    private String firstPlanUnlocking(String entitlementCode) {
        return firstPlanUnlocking(loadCatalogue(), entitlementCode);
    }

    private String firstPlanWithHigherLimit(String limitCode, int currentMax) {
        return firstPlanWithHigherLimit(loadCatalogue(), limitCode, currentMax);
    }

    private static String firstPlanUnlocking(List<PlanRows> catalogue, String entitlementCode) {
        for (PlanRows pr : catalogue) {
            for (PlanEntitlement row : pr.rows()) {
                if (entitlementCode.equals(row.getEntitlementCode())
                        && asBoolean(coerce(row.getValueType(), row.getValue()))) {
                    return pr.plan().getName();
                }
            }
        }
        return "a paid plan";
    }

    private static String firstPlanWithHigherLimit(List<PlanRows> catalogue, String limitCode, int currentMax) {
        for (PlanRows pr : catalogue) {
            SubscriptionPlan plan = pr.plan();
            for (PlanEntitlement row : pr.rows()) {
                int v = limitCode.equals(row.getEntitlementCode()) ? asInt(coerce(row.getValueType(), row.getValue()), 0) : 0;
                if (limitCode.equals(row.getEntitlementCode())
                        && (isUnlimited(v) || (!isUnlimited(currentMax) && v > currentMax))) {
                    return plan.getName();
                }
            }
        }
        return "a higher plan";
    }

    private static Object coerce(String valueType, String raw) {
        if (raw == null) {
            return null;
        }
        String type = valueType == null ? "STRING" : valueType.toUpperCase(Locale.ROOT);
        return switch (type) {
            case "BOOL", "BOOLEAN" -> Boolean.parseBoolean(raw);
            case "INT", "INTEGER" -> {
                try {
                    yield Integer.parseInt(raw.trim());
                } catch (NumberFormatException e) {
                    yield 0;
                }
            }
            default -> raw;
        };
    }

    private static boolean asBoolean(Object value) {
        if (value instanceof Boolean bool) {
            return bool;
        }
        return value != null && Boolean.parseBoolean(String.valueOf(value));
    }

    private static int asInt(Object value, int fallback) {
        if (value instanceof Number number) {
            return number.intValue();
        }
        if (value == null) {
            return fallback;
        }
        try {
            return Integer.parseInt(String.valueOf(value).trim());
        } catch (NumberFormatException e) {
            return fallback;
        }
    }
}
