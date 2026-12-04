package com.duemet.web.config;

import com.duemet.identity.repository.UserRepository;
import com.duemet.identity.security.CustomUserDetails;
import com.duemet.identity.model.User;
import com.duemet.organization.model.Business;
import com.duemet.organization.model.Organization;
import com.duemet.organization.repository.BusinessRepository;
import com.duemet.organization.services.EntitlementService;
import com.duemet.organization.services.PlanCatalogService;
import com.duemet.organization.services.TenancyService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.util.AntPathMatcher;
import org.springframework.web.servlet.HandlerInterceptor;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * Plan gates for whole pages. Nothing is fixed here: each owner menu in Admin → Plans & limits → Menus names the
 * feature it needs and the server addresses its page uses (plan_menus). A business whose plan lacks that feature
 * gets the standard PLAN_LIMIT error (403, "Upgrade to … to unlock it"), which the owner app turns into the
 * upgrade prompt. Single actions inside open pages (promo codes, customer notes, packages…) are checked in code.
 */
@Component
public class PlanFeatureInterceptor implements HandlerInterceptor {

    private static final String PUBLIC_QUEUE = "/api/public/queue/";

    private final AntPathMatcher matcher = new AntPathMatcher();
    private final EntitlementService entitlements;
    private final PlanCatalogService catalog;
    private final TenancyService tenancy;
    private final UserRepository users;
    private final BusinessRepository businesses;

    public PlanFeatureInterceptor(EntitlementService entitlements, PlanCatalogService catalog, TenancyService tenancy,
                                  UserRepository users, BusinessRepository businesses) {
        this.entitlements = entitlements;
        this.catalog = catalog;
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
            return true; // shared page context (staff, branches), not a tool
        }

        // Menus whose page uses this address and that need a feature: {feature -> menu label}, per audience.
        Map<String, String> business = new LinkedHashMap<>();
        Map<String, String> provider = new LinkedHashMap<>();
        for (Map<String, Object> menu : catalog.menus()) {
            String feature = (String) menu.get("featureCode");
            String paths = (String) menu.get("apiPaths");
            if (feature == null || paths == null || paths.isBlank()) {
                continue;
            }
            for (String pattern : paths.split(",")) {
                if (matcher.match(pattern.trim(), path)) {
                    ("PROVIDER".equals(menu.get("audience")) ? provider : business)
                            .putIfAbsent(feature, String.valueOf(menu.get("label")).toLowerCase());
                    break;
                }
            }
        }
        if (business.isEmpty() && provider.isEmpty()) {
            return true;
        }

        // The business decides the audience (solo provider or business); its organisation holds the plan.
        Optional<Business> owner;
        Optional<Organization> org;
        if (path.startsWith(PUBLIC_QUEUE)) {
            owner = businesses.findBySlug(path.substring(PUBLIC_QUEUE.length()));
            org = owner.map(Business::getOrganization);
        } else {
            Authentication auth = SecurityContextHolder.getContext().getAuthentication();
            if (auth == null || !(auth.getPrincipal() instanceof CustomUserDetails me)) {
                return true; // not signed in: Spring Security answers 401 on its own
            }
            Optional<User> user = users.findById(me.getId());
            owner = user.flatMap(tenancy::findBusinessForUser);
            org = user.flatMap(tenancy::findOrganizationForUser);
        }
        if (org.isEmpty() || org.get().getId() == null) {
            return true; // no business yet
        }
        boolean solo = owner.map(TenancyService::isIndividual).orElse(false);
        Map<String, String> needed = solo ? provider : business;
        for (Map.Entry<String, String> gate : needed.entrySet()) {
            entitlements.requireFeature(org.get(), gate.getKey(), gate.getValue());
        }
        return true;
    }
}
