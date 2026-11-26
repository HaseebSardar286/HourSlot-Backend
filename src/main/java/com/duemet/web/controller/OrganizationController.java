package com.duemet.web.controller;

import com.duemet.identity.dto.MessageResponse;
import com.duemet.organization.model.Organization;
import com.duemet.identity.model.User;
import com.duemet.organization.repository.OrganizationRepository;
import com.duemet.identity.repository.UserRepository;
import com.duemet.identity.security.CustomUserDetails;
import com.duemet.catalog.services.CatalogLocaleService;
import com.duemet.organization.services.TenancyService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import lombok.Data;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

@RestController
@RequestMapping("/api/business/organization")
@PreAuthorize("hasRole('BUSINESS_OWNER')")
public class OrganizationController {

    private final UserRepository userRepository;
    private final OrganizationRepository organizationRepository;
    private final TenancyService tenancyService;
    private final CatalogLocaleService catalogLocaleService;

    public OrganizationController(
            UserRepository userRepository,
            OrganizationRepository organizationRepository,
            TenancyService tenancyService,
            CatalogLocaleService catalogLocaleService) {
        this.userRepository = userRepository;
        this.organizationRepository = organizationRepository;
        this.tenancyService = tenancyService;
        this.catalogLocaleService = catalogLocaleService;
    }

    @GetMapping
    public ResponseEntity<?> get(@AuthenticationPrincipal CustomUserDetails userDetails) {
        Organization organization = orgFor(userDetails);
        return ResponseEntity.ok(toView(organization));
    }

    /** Currency, country and timezone only, so staff screens show prices and times like the owner's. */
    @GetMapping("/locale")
    @PreAuthorize("hasAnyRole('BUSINESS_OWNER', 'BUSINESS_STAFF')")
    public ResponseEntity<?> locale(@AuthenticationPrincipal CustomUserDetails userDetails) {
        Map<String, Object> full = toView(orgFor(userDetails));
        Map<String, Object> out = new LinkedHashMap<>();
        for (String k : new String[] {"id", "defaultCurrency", "countryCode", "region", "city", "timezone"}) {
            out.put(k, full.get(k));
        }
        return ResponseEntity.ok(out);
    }

    @PutMapping
    public ResponseEntity<?> update(
            @Valid @RequestBody OrganizationUpdateRequest request,
            @AuthenticationPrincipal CustomUserDetails userDetails) {
        Organization organization = orgFor(userDetails);
        organization.setName(request.getName().trim());
        if (request.getBillingEmail() != null && !request.getBillingEmail().isBlank()) {
            organization.setBillingEmail(request.getBillingEmail().trim().toLowerCase(Locale.ROOT));
        }
        String previousCurrency = organization.getDefaultCurrency();
        if (request.getDefaultCurrency() != null && !request.getDefaultCurrency().isBlank()) {
            organization.setDefaultCurrency(request.getDefaultCurrency().trim().toUpperCase(Locale.ROOT));
        }
        if (request.getCountryCode() != null) {
            organization.setCountryCode(request.getCountryCode().trim().isEmpty()
                    ? null
                    : request.getCountryCode().trim().toUpperCase(Locale.ROOT));
        }
        if (request.getRegion() != null) {
            organization.setRegion(request.getRegion().trim().isEmpty() ? null : request.getRegion().trim());
        }
        if (request.getCity() != null) {
            organization.setCity(request.getCity().trim().isEmpty() ? null : request.getCity().trim());
        }
        if (request.getTimezone() != null) {
            organization.setTimezone(request.getTimezone().trim().isEmpty() ? null : request.getTimezone().trim());
        }
        organizationRepository.save(organization);
        if (organization.getDefaultCurrency() != null
                && !organization.getDefaultCurrency().equalsIgnoreCase(previousCurrency)) {
            catalogLocaleService.applyCurrencyToCatalog(organization.getId(), organization.getDefaultCurrency());
        }
        catalogLocaleService.applyTimezoneToBusinesses(
                organization.getId(), organization.getTimezone(), organization.getCountryCode());
        return ResponseEntity.ok(toView(organization));
    }

    private Organization orgFor(CustomUserDetails userDetails) {
        User user = userRepository.findById(userDetails.getId()).orElseThrow();
        return tenancyService.requireOrganizationForUser(user);
    }

    private Map<String, Object> toView(Organization organization) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("id", organization.getId());
        view.put("name", organization.getName());
        view.put("slug", organization.getSlug());
        view.put("billingEmail", organization.getBillingEmail());
        view.put("status", organization.getStatus());
        view.put("defaultCurrency", organization.getDefaultCurrency());
        view.put("countryCode", organization.getCountryCode());
        view.put("region", organization.getRegion());
        view.put("city", organization.getCity());
        view.put("timezone", organization.getTimezone());
        view.put("createdAt", organization.getCreatedAt());
        view.put("updatedAt", organization.getUpdatedAt());
        return view;
    }

    @Data
    public static class OrganizationUpdateRequest {
        @NotBlank
        private String name;
        private String billingEmail;
        private String defaultCurrency;
        private String countryCode;
        private String region;
        private String city;
        private String timezone;
    }
}
