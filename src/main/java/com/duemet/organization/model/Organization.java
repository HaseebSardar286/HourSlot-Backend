package com.duemet.organization.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import lombok.*;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

@Data
@NoArgsConstructor
@AllArgsConstructor
@Builder
@JsonIgnoreProperties({"hibernateLazyInitializer", "handler", "members"})
public class Organization {

    private Long id;

    private String name;

    private String slug;

    private String billingEmail;

    @Builder.Default
    private String status = "ACTIVE";

    private String stripeCustomerId;

    private String stripeConnectAccountId;

    // No built-in value: an id-only stub must read as "not loaded", so the real currency gets fetched.
    private String defaultCurrency;

    private String countryCode;

    private String region;

    private String city;

    private String timezone;

    /** BUSINESS | INDIVIDUAL */
    @Builder.Default
    private String listingMode = "BUSINESS";

    @Builder.Default
    private List<OrganizationMember> members = new ArrayList<>();

    private LocalDateTime createdAt;

    private LocalDateTime updatedAt;

    private LocalDateTime deletedAt;

    public void onCreate() {
        this.createdAt = LocalDateTime.now();
        this.updatedAt = LocalDateTime.now();
        if (this.status == null) {
            this.status = "ACTIVE";
        }
        if (this.defaultCurrency == null) {
            this.defaultCurrency = "PKR";
        }
    }

    public void onUpdate() {
        this.updatedAt = LocalDateTime.now();
    }
}
