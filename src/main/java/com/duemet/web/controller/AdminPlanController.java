package com.duemet.web.controller;

import com.duemet.identity.security.CustomUserDetails;
import com.duemet.organization.model.Organization;
import com.duemet.organization.services.EntitlementService;
import com.duemet.organization.services.PlanCatalogService;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.util.LinkedHashMap;
import java.util.Map;

/** Super admin: plans, the feature list, plan values, and one business's plan (overrides, complimentary plans). */
@RestController
@RequestMapping("/api/admin/plans")
@PreAuthorize("hasRole('SUPER_ADMIN')")
public class AdminPlanController {

    private final PlanCatalogService catalog;
    private final EntitlementService entitlements;

    public AdminPlanController(PlanCatalogService catalog, EntitlementService entitlements) {
        this.catalog = catalog;
        this.entitlements = entitlements;
    }

    /** Everything the Plans page needs in one call. */
    @GetMapping
    public ResponseEntity<?> catalogue() {
        return ResponseEntity.ok(Map.of("plans", catalog.plans(true), "features", catalog.adminFeatures(),
                "menus", catalog.menus()));
    }

    /** Which feature each owner menu needs, and LOCK or HIDE when the plan lacks it. */
    @PutMapping("/menus")
    public ResponseEntity<?> saveMenus(@RequestBody java.util.List<Map<String, Object>> rows,
                                       @AuthenticationPrincipal CustomUserDetails me) {
        catalog.saveMenus(rows, me.getId());
        return catalogue();
    }

    @PostMapping
    public ResponseEntity<?> createPlan(@RequestBody Map<String, Object> body, @AuthenticationPrincipal CustomUserDetails me) {
        return ResponseEntity.ok(catalog.createPlan(body, me.getId()));
    }

    @PutMapping("/{id}")
    public ResponseEntity<?> updatePlan(@PathVariable long id, @RequestBody Map<String, Object> body,
                                        @AuthenticationPrincipal CustomUserDetails me) {
        return ResponseEntity.ok(catalog.updatePlan(id, body, me.getId()));
    }

    @DeleteMapping("/{id}")
    public ResponseEntity<?> deletePlan(@PathVariable long id, @AuthenticationPrincipal CustomUserDetails me) {
        catalog.deletePlan(id, me.getId());
        return ResponseEntity.noContent().build();
    }

    /** The plan × feature grid: {planCode: {featureCode: value}}. */
    @PutMapping("/values")
    public ResponseEntity<?> saveValues(@RequestBody Map<String, Map<String, Object>> grid,
                                        @AuthenticationPrincipal CustomUserDetails me) {
        return ResponseEntity.ok(Map.of("plans", catalog.saveValues(grid, me.getId())));
    }

    @PostMapping("/features")
    public ResponseEntity<?> createFeature(@RequestBody Map<String, Object> body, @AuthenticationPrincipal CustomUserDetails me) {
        return ResponseEntity.ok(catalog.createFeature(body, me.getId()));
    }

    @PutMapping("/features/{code}")
    public ResponseEntity<?> updateFeature(@PathVariable String code, @RequestBody Map<String, Object> body,
                                           @AuthenticationPrincipal CustomUserDetails me) {
        return ResponseEntity.ok(catalog.updateFeature(code, body, me.getId()));
    }

    @DeleteMapping("/features/{code}")
    public ResponseEntity<?> deleteFeature(@PathVariable String code, @AuthenticationPrincipal CustomUserDetails me) {
        catalog.deleteFeature(code, me.getId());
        return ResponseEntity.noContent().build();
    }

    // ------------------------------------------------------------------ one business

    /** Plan, period, overrides and live usage for one organisation (Admin → Businesses → a business). */
    @GetMapping("/organizations/{orgId}")
    public ResponseEntity<?> organization(@PathVariable long orgId) {
        Organization org = new Organization();
        org.setId(orgId);
        Map<String, Object> out = new LinkedHashMap<>(catalog.organizationPlan(orgId));
        EntitlementService.OwnerPlanSnapshot snap = entitlements.snapshot(org);
        out.put("effective", snap.getEntitlements());
        out.put("usage", snap.getUsage());
        out.put("planCode", snap.getPlanCode());
        out.put("planName", snap.getPlanName());
        if (!out.containsKey("id")) {
            out.putAll(catalog.organizationPlan(orgId)); // snapshot just created the Starter row
        }
        return ResponseEntity.ok(out);
    }

    @PutMapping("/organizations/{orgId}/overrides")
    public ResponseEntity<?> overrides(@PathVariable long orgId, @RequestBody Map<String, Object> overrides,
                                       @AuthenticationPrincipal CustomUserDetails me) {
        Map<String, Object> current = catalog.organizationPlan(orgId);
        if (!(current.get("id") instanceof Number)) {
            organization(orgId); // creates the Starter subscription
            current = catalog.organizationPlan(orgId);
        }
        catalog.setOverrides(((Number) current.get("id")).longValue(), overrides, me.getId());
        return organization(orgId);
    }

    @PostMapping("/organizations/{orgId}/grant")
    public ResponseEntity<?> grant(@PathVariable long orgId, @RequestBody Map<String, Object> body,
                                   @AuthenticationPrincipal CustomUserDetails me) {
        int days = body.get("days") instanceof Number n ? n.intValue() : Integer.parseInt(String.valueOf(body.get("days")));
        catalog.grantPlan(orgId, String.valueOf(body.get("planCode")), days,
                body.get("note") == null ? null : String.valueOf(body.get("note")), me.getId());
        return organization(orgId);
    }

    // ------------------------------------------------------------------ same, by business id (admin business page)

    private long orgOfBusiness(long businessId) {
        Organization org = entitlements.organizationOfBusiness(businessId);
        if (org == null) {
            throw new IllegalArgumentException("This business has no organisation yet.");
        }
        return org.getId();
    }

    @GetMapping("/businesses/{businessId}")
    public ResponseEntity<?> business(@PathVariable long businessId) {
        long orgId = orgOfBusiness(businessId);
        ResponseEntity<?> r = organization(orgId);
        @SuppressWarnings("unchecked")
        Map<String, Object> body = new LinkedHashMap<>((Map<String, Object>) r.getBody());
        body.put("organizationId", orgId);
        return ResponseEntity.ok(body);
    }

    @PutMapping("/businesses/{businessId}/overrides")
    public ResponseEntity<?> businessOverrides(@PathVariable long businessId, @RequestBody Map<String, Object> overrides,
                                               @AuthenticationPrincipal CustomUserDetails me) {
        overrides(orgOfBusiness(businessId), overrides, me);
        return business(businessId);
    }

    @PostMapping("/businesses/{businessId}/grant")
    public ResponseEntity<?> businessGrant(@PathVariable long businessId, @RequestBody Map<String, Object> body,
                                           @AuthenticationPrincipal CustomUserDetails me) {
        grant(orgOfBusiness(businessId), body, me);
        return business(businessId);
    }
}
