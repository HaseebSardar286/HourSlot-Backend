package com.duemet.web.config;

import com.duemet.identity.repository.UserRepository;
import com.duemet.identity.security.CustomUserDetails;
import com.duemet.organization.model.Business;
import com.duemet.organization.model.Organization;
import com.duemet.organization.repository.BusinessRepository;
import com.duemet.organization.services.EntitlementService;
import com.duemet.organization.services.TenancyService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.util.AntPathMatcher;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.HandlerMapping;

import java.util.List;
import java.util.Map;

/**
 * Plan gates for whole tools, by URL. A business on a plan without the tool gets the standard PLAN_LIMIT error
 * (403, "Upgrade to … to unlock it"); the owner app turns that into the upgrade prompt.
 * Single actions inside free pages (customer notes/tags, promo codes) are gated where they happen instead.
 */
@Component
public class PlanFeatureInterceptor implements HandlerInterceptor {

    private record Gate(String pattern, String feature, String name) {}

    private static final List<Gate> GATES = List.of(
            new Gate("/api/front-desk/**", EntitlementService.FRONT_DESK, "the front desk"),
            new Gate("/api/provider-tools/queue/**", EntitlementService.FRONT_DESK, "the walk-in queue"),
            new Gate("/api/provider-tools/queue", EntitlementService.FRONT_DESK, "the walk-in queue"),
            new Gate("/api/public/queue/{slug}", EntitlementService.FRONT_DESK, "the walk-in queue"),
            new Gate("/api/staff-ops/**", EntitlementService.STAFF_TOOLS, "staff tools"),
            new Gate("/api/business/insights/team", EntitlementService.FULL_INSIGHTS, "full insights"),
            new Gate("/api/business/insights/customers", EntitlementService.FULL_INSIGHTS, "full insights"),
            new Gate("/api/business/insights/export", EntitlementService.FULL_INSIGHTS, "insights export")
    );

    private final AntPathMatcher matcher = new AntPathMatcher();
    private final EntitlementService entitlements;
    private final TenancyService tenancy;
    private final UserRepository users;
    private final BusinessRepository businesses;

    public PlanFeatureInterceptor(EntitlementService entitlements, TenancyService tenancy,
                                  UserRepository users, BusinessRepository businesses) {
        this.entitlements = entitlements;
        this.tenancy = tenancy;
        this.users = users;
        this.businesses = businesses;
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
        if ("OPTIONS".equalsIgnoreCase(request.getMethod())) {
            return true;
        }
        String path = request.getRequestURI().substring(request.getContextPath().length());
        if (path.equals("/api/front-desk/me")) {
            return true; // shared page context (staff, branches), not the tool itself
        }
        for (Gate gate : GATES) {
            if (!matcher.match(gate.pattern(), path)) {
                continue;
            }
            Organization org = organizationFor(request, gate);
            if (org != null) {
                entitlements.requireFeature(org, gate.feature(), gate.name());
            }
            return true;
        }
        return true;
    }

    private Organization organizationFor(HttpServletRequest request, Gate gate) {
        if (gate.pattern().startsWith("/api/public/queue/")) {
            @SuppressWarnings("unchecked")
            Map<String, String> vars = (Map<String, String>) request.getAttribute(HandlerMapping.URI_TEMPLATE_VARIABLES_ATTRIBUTE);
            String slug = vars == null ? null : vars.get("slug");
            if (slug == null) {
                slug = request.getRequestURI().substring(request.getRequestURI().lastIndexOf('/') + 1);
            }
            return businesses.findBySlug(slug).map(Business::getOrganization).orElse(null);
        }
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth == null || !(auth.getPrincipal() instanceof CustomUserDetails me)) {
            return null; // not signed in: Spring Security answers 401 on its own
        }
        return users.findById(me.getId()).flatMap(tenancy::findOrganizationForUser).orElse(null);
    }
}
