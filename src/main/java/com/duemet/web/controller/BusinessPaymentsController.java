package com.duemet.web.controller;

import com.duemet.identity.security.CustomUserDetails;
import com.duemet.organization.services.ProviderOpsService;
import com.duemet.organization.services.TenancyService;
import com.duemet.identity.repository.UserRepository;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** Payments for a multi-staff business (the solo equivalent is /api/provider/ops/payments). */
@RestController
@org.springframework.web.bind.annotation.RequestMapping("/api/business")
@org.springframework.security.access.prepost.PreAuthorize("hasRole('BUSINESS_OWNER')")
public class BusinessPaymentsController {
    private final ProviderOpsService opsService;
    private final TenancyService tenancyService;
    private final UserRepository userRepository;

    public BusinessPaymentsController(ProviderOpsService opsService, TenancyService tenancyService,
                                      UserRepository userRepository) {
        this.opsService = opsService;
        this.tenancyService = tenancyService;
        this.userRepository = userRepository;
    }

    @GetMapping("/payments")
    public ResponseEntity<?> payments(@AuthenticationPrincipal CustomUserDetails me) {
        if (me.getRole() == null || !"BUSINESS_OWNER".equals(me.getRole().name())) {
            throw new AccessDeniedException("Only the business owner can see payments.");
        }
        var business = tenancyService.requireBusinessForUser(userRepository.findById(me.getId()).orElseThrow());
        return ResponseEntity.ok(opsService.payments(business));
    }
}
