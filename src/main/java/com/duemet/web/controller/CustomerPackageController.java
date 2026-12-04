package com.duemet.web.controller;

import com.duemet.identity.dto.MessageResponse;
import com.duemet.identity.security.CustomUserDetails;
import com.duemet.catalog.model.CustomerPackage;
import com.duemet.catalog.repository.CustomerPackageRepository;
import com.duemet.catalog.model.Service;
import com.duemet.catalog.model.ServicePackage;
import com.duemet.catalog.repository.ServicePackageRepository;
import com.duemet.catalog.repository.ServiceRepository;
import com.duemet.identity.model.User;
import com.duemet.identity.repository.UserRepository;
import com.duemet.billing.PackagePurchaseService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api")
public class CustomerPackageController {

    @Autowired
    private CustomerPackageRepository customerPackageRepository;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private ServicePackageRepository servicePackageRepository;

    @Autowired
    private ServiceRepository serviceRepository;

    @Autowired
    private com.duemet.billing.PackagePurchaseService packagePurchases;

    @Autowired
    private com.duemet.organization.services.EntitlementService entitlementService;

    @GetMapping("/customer/packages")
    @PreAuthorize("hasAnyRole('CUSTOMER', 'BUSINESS_OWNER')")
    public ResponseEntity<?> getCustomerPackages(@AuthenticationPrincipal CustomUserDetails userDetails) {
        User customer = userRepository.findById(userDetails.getId())
                .orElseThrow(() -> new RuntimeException("Customer not found."));
        List<CustomerPackage> pkgs = customerPackageRepository.findByCustomerUserOrderByCreatedAtDesc(customer);
        return ResponseEntity.ok(pkgs);
    }

    @GetMapping("/customer/packages/eligible")
    @PreAuthorize("hasAnyRole('CUSTOMER', 'BUSINESS_OWNER')")
    public ResponseEntity<?> getEligiblePackages(
            @RequestParam Long serviceId,
            @AuthenticationPrincipal CustomUserDetails userDetails) {
        
        User customer = userRepository.findById(userDetails.getId())
                .orElseThrow(() -> new RuntimeException("Customer not found."));

        com.duemet.catalog.model.Service service = serviceRepository.findById(serviceId)
                .orElseThrow(() -> new RuntimeException("Service not found."));

        List<CustomerPackage> allActive = customerPackageRepository.findByCustomerUserAndStatus(customer, "ACTIVE");
        List<CustomerPackage> eligible = new ArrayList<>();

        for (CustomerPackage cp : allActive) {
            // Check expiry
            if (cp.getExpiresAt() != null && LocalDateTime.now().isAfter(cp.getExpiresAt())) {
                cp.setStatus("EXPIRED");
                customerPackageRepository.save(cp);
                continue;
            }
            if (cp.getSessionsRemaining() <= 0) {
                cp.setStatus("EXHAUSTED");
                customerPackageRepository.save(cp);
                continue;
            }

            // Check if service is included in this package
            ServicePackage sp = cp.getServicePackage();
            boolean isIncluded = sp.getServices().stream().anyMatch(s -> s.getId().equals(serviceId));
            if (isIncluded) {
                eligible.add(cp);
            }
        }

        return ResponseEntity.ok(eligible);
    }

    @PostMapping("/packages/{id}/purchase")
    @PreAuthorize("hasAnyRole('CUSTOMER', 'BUSINESS_OWNER')")
    public ResponseEntity<?> purchasePackage(
            @PathVariable Long id,
            @RequestParam(required = false, defaultValue = "VENUE") String paymentMethod,
            @AuthenticationPrincipal CustomUserDetails userDetails) {

        User customer = userRepository.findById(userDetails.getId())
                .orElseThrow(() -> new RuntimeException("Customer not found."));

        ServicePackage servicePackage = servicePackageRepository.findById(id)
                .orElseThrow(() -> new RuntimeException("Service Package not found."));

        if (!servicePackage.isActive() || servicePackage.getDeletedAt() != null) {
            return ResponseEntity.badRequest().body(new MessageResponse("This package is no longer on sale."));
        }
        // Packages are a plan feature: if the business's plan no longer includes them, new sales stop
        // (packages customers already bought keep working).
        if (servicePackage.getBusiness() == null || !entitlementService.allowsForBusiness(servicePackage.getBusiness().getId(),
                com.duemet.organization.services.EntitlementService.PACKAGES)) {
            return ResponseEntity.badRequest().body(new MessageResponse("This package is no longer on sale."));
        }

        // The customer pays the business directly. Until the business confirms that payment (on its Payments
        // page) the package is WAITING_PAYMENT and its sessions cannot be booked. The expiry starts on confirmation.
        CustomerPackage cp = CustomerPackage.builder()
                .customerUser(customer)
                .servicePackage(servicePackage)
                .business(servicePackage.getBusiness())
                .sessionsRemaining(servicePackage.getSessionsCount())
                .expiresAt(null)
                .status(PackagePurchaseService.WAITING)
                .build();

        customerPackageRepository.save(cp);
        packagePurchases.notifyRequested(cp.getId());
        return ResponseEntity.ok(cp);
    }
}
