package com.duemet.web.controller;

import com.duemet.identity.repository.UserRepository;
import com.duemet.identity.security.CustomUserDetails;
import com.duemet.organization.services.PlanLimitService;
import com.duemet.organization.services.TenancyService;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

/** Owner: see what is frozen by the plan's limits, and choose which branches/staff/areas stay active. */
@RestController
@RequestMapping("/api/business/plan-limits")
public class PlanLimitController {

    private final PlanLimitService planLimits;
    private final TenancyService tenancy;
    private final UserRepository users;

    public PlanLimitController(PlanLimitService planLimits, TenancyService tenancy, UserRepository users) {
        this.planLimits = planLimits;
        this.tenancy = tenancy;
        this.users = users;
    }

    private Long orgId(CustomUserDetails me) {
        return tenancy.requireOrganizationForUser(users.findById(me.getId()).orElseThrow()).getId();
    }

    @GetMapping
    @PreAuthorize("hasRole('BUSINESS_OWNER')")
    public ResponseEntity<?> overview(@AuthenticationPrincipal CustomUserDetails me) {
        return ResponseEntity.ok(planLimits.overview(orgId(me)));
    }

    @PutMapping("/{kind}")
    @PreAuthorize("hasRole('BUSINESS_OWNER')")
    public ResponseEntity<?> choose(@PathVariable String kind, @RequestBody Map<String, List<Long>> body,
                                    @AuthenticationPrincipal CustomUserDetails me) {
        Long org = orgId(me);
        planLimits.choose(org, kind, body.get("keepIds"));
        return ResponseEntity.ok(planLimits.overview(org));
    }
}
