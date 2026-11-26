package com.duemet.booking.model;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.duemet.identity.dto.CustomerView;
import jakarta.validation.constraints.NotNull;
import lombok.*;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import com.duemet.catalog.model.CustomerPackage;
import com.duemet.catalog.model.Service;
import com.duemet.identity.model.User;
import com.duemet.organization.model.Branch;
import com.duemet.organization.model.Business;
import com.duemet.organization.model.Organization;
import com.duemet.organization.model.Staff;

@Data
@NoArgsConstructor
@AllArgsConstructor
@Builder
@JsonIgnoreProperties({"hibernateLazyInitializer", "handler", "items", "customerUser", "organization"})
public class Booking {

    private Long id;

    private String publicCode;

    private User customerUser;

    private Organization organization;

    private Business business;

    private Branch branch;

    @NotNull
    private LocalDateTime bookingTime;

    @NotNull
    private LocalDateTime endTime;

    @NotNull
    private BookingStatus status;

    private BigDecimal totalPrice;

    @Builder.Default
    private String currency = "PKR";

    private String paymentStatus;

    private String paymentMethod;

    private String clientNotes;

    private String internalNotes;

    private Long serviceRequestId;
    private Long quoteId;

    @Builder.Default
    private String source = "DIRECT";

    private CustomerPackage customerPackage;

    @Builder.Default
    private List<BookingItem> items = new ArrayList<>();

    private Integer version;

    private LocalDateTime createdAt;

    private LocalDateTime updatedAt;

    @JsonIgnore
    private LocalDateTime deletedAt;

    /** Walk-in customers without an account (front desk). */
    private String guestName;
    private String guestPhone;

    @JsonProperty("customer")
    public CustomerView getCustomer() {
        if (customerUser == null) {
            if (guestName == null) {
                return null;
            }
            // Shown like an account holder so booking lists keep working; id stays null.
            User guest = new User();
            String[] parts = guestName.trim().split("\\s+", 2);
            guest.setFirstName(parts[0]);
            guest.setLastName(parts.length > 1 ? parts[1] : "");
            guest.setEmail("Walk-in");
            guest.setPhoneNumber(guestPhone);
            return new CustomerView(null, guest);
        }
        return new CustomerView(customerUser.getId(), customerUser);
    }

    @JsonProperty("service")
    public Service getService() {
        BookingItem item = primaryItem();
        return item == null ? null : item.getService();
    }

    @JsonProperty("staff")
    public Staff getStaff() {
        BookingItem item = primaryItem();
        return item == null ? null : item.getStaff();
    }

    @JsonProperty("price")
    public double getPrice() {
        return totalPrice == null ? 0.0 : totalPrice.doubleValue();
    }

    public void setPrice(double price) {
        this.totalPrice = BigDecimal.valueOf(price);
    }

    @JsonIgnore
    public Business resolvedBusiness() {
        if (business != null) {
            return business;
        }
        return branch == null ? null : branch.getBusiness();
    }

    @JsonIgnore
    public BookingItem primaryItem() {
        if (items == null || items.isEmpty()) {
            return null;
        }
        return items.stream()
                .min(Comparator.comparingInt(item -> item.getSortOrder() == null ? 0 : item.getSortOrder()))
                .orElse(items.get(0));
    }

    public void onCreate() {
        this.createdAt = LocalDateTime.now();
        this.updatedAt = LocalDateTime.now();
        if (this.currency == null) {
            this.currency = "PKR";
        }
        if (this.source == null) {
            this.source = "DIRECT";
        }
        if (this.publicCode == null) {
            this.publicCode = "TMP-" + System.nanoTime();
        }
    }

    public void onUpdate() {
        this.updatedAt = LocalDateTime.now();
    }
}
