package com.duemet.web.controller;

import com.duemet.identity.dto.MessageResponse;
import com.duemet.booking.model.Booking;
import com.duemet.booking.repository.BookingRepository;
import com.duemet.booking.services.BookingService;
import com.duemet.booking.model.BookingStatus;
import com.duemet.booking.services.BookingStatusRules;
import com.duemet.organization.model.Branch;
import com.duemet.organization.repository.BranchRepository;
import com.duemet.organization.model.Business;
import com.duemet.organization.repository.BusinessRepository;
import com.duemet.identity.security.CustomUserDetails;
import com.duemet.catalog.model.CustomerPackage;
import com.duemet.catalog.repository.CustomerPackageRepository;
import com.duemet.notification.services.MailService;
import com.duemet.notification.services.NotificationService;
import com.duemet.organization.model.Staff;
import com.duemet.organization.repository.StaffRepository;
import com.duemet.organization.services.TenancyService;
import com.duemet.identity.model.User;
import com.duemet.identity.repository.UserRepository;
import com.duemet.identity.model.UserRole;
import lombok.Data;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;

@RestController
@RequestMapping("/api")
public class BookingController {

    @Autowired
    private com.duemet.organization.services.RbacService rbacServiceForCustomerCheck;

    @Autowired
    private BookingService bookingService;

    @Autowired
    private BookingRepository bookingRepository;

    @Autowired
    private TenancyService tenancyService;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private BusinessRepository businessRepository;

    @Autowired
    private BranchRepository branchRepository;

    @Autowired
    private StaffRepository staffRepository;

    @Autowired
    private NotificationService notificationService;

    @Autowired
    private CustomerPackageRepository customerPackageRepository;

    @Autowired
    private BookingStatusRules bookingStatusRules;

    @Autowired
    private com.duemet.booking.services.BookingPolicyService bookingPolicyService;

    @Autowired
    private com.duemet.booking.repository.BookingIncidentRepository bookingIncidentRepository;

    @Autowired
    private MailService mailService;

    @Data
    public static class BookingRequest {
        @NotNull
        private Long branchId;
        @NotNull
        private Long serviceId;
        private Long staffId;
        @NotNull
        private String bookingTime; // "yyyy-MM-dd'T'HH:mm:ss" or "yyyy-MM-dd HH:mm:ss"
        private Long customerId; // Optional: for Business Owner to book on behalf of client
        private String clientNotes;
        private Long customerPackageId;
        /** ONLINE | VENUE | PACKAGE — ONLINE creates PENDING until Stripe webhook confirms. */
        private String paymentMethod;
        /** Customer address for home-visit services (provider travels to the customer). */
        private Long addressId;
        /** Book against the provider's "available now" window; the service's urgent surcharge applies. */
        private boolean urgent;
        /** Optional business promo code. */
        private String promoCode;
    }

    @Data
    public static class StatusUpdate {
        @NotNull
        private String status; // CONFIRMED, COMPLETED, CANCELLED, NO_SHOW, RESCHEDULED, IN_PROGRESS
    }

    @PostMapping("/bookings")
    @PreAuthorize("hasAnyRole('CUSTOMER', 'BUSINESS_OWNER', 'BUSINESS_STAFF')")
    public ResponseEntity<?> createBooking(
            @Valid @RequestBody BookingRequest request,
            @AuthenticationPrincipal CustomUserDetails userDetails) {

        User user = userRepository.findById(userDetails.getId()).orElseThrow();
        Long customerIdToUse = null;
        // An owner in "Customer mode" books for themselves: no customerId, at someone else's business.
        boolean ownerForSelf = userDetails.getRole() == UserRole.BUSINESS_OWNER && request.getCustomerId() == null;
        boolean bookedByCustomer = userDetails.getRole() == UserRole.CUSTOMER || ownerForSelf;

        if (userDetails.getRole() == UserRole.CUSTOMER) {
            // Customer booking themselves
            customerIdToUse = user.getId();
        } else if (ownerForSelf) {
            Business ownBusiness = tenancyService.findBusinessForUser(user).orElse(null);
            Branch targetBranch = branchRepository.findById(request.getBranchId()).orElse(null);
            if (ownBusiness != null && targetBranch != null && targetBranch.getBusiness() != null
                    && ownBusiness.getId().equals(targetBranch.getBusiness().getId())) {
                return ResponseEntity.badRequest().body(new MessageResponse(
                        "You can't book your own business as a customer. Add the booking from your Bookings page."));
            }
            customerIdToUse = user.getId();
        } else {
            // Business owner/staff booking on behalf of someone
            if (request.getCustomerId() == null) {
                return ResponseEntity.badRequest().body(new MessageResponse("Error: customerId is required for offline bookings."));
            }
            customerIdToUse = request.getCustomerId();
            User target = userRepository.findById(customerIdToUse).orElse(null);
            if (target != null) {
                java.util.List<User> one = new java.util.ArrayList<>(java.util.List.of(target));
                rbacServiceForCustomerCheck.attachAppRoles(one);
            }
            if (target == null || !"ACTIVE".equalsIgnoreCase(target.getStatus())
                    || target.getRole() != UserRole.CUSTOMER) {
                return ResponseEntity.badRequest().body(new MessageResponse("Error: customer not found."));
            }
            // Owners and staff may only create offline bookings at their own business.
            Business ownBusiness = tenancyService.findBusinessForUser(user).orElse(null);
            Branch targetBranch = branchRepository.findById(request.getBranchId()).orElse(null);
            if (ownBusiness == null || targetBranch == null || targetBranch.getBusiness() == null
                    || !ownBusiness.getId().equals(targetBranch.getBusiness().getId())) {
                return ResponseEntity.status(403).body(new MessageResponse(
                        "You can only create bookings for your own business."));
            }
        }

        try {
            Branch bookingBranch = branchRepository.findById(request.getBranchId()).orElse(null);
            LocalDateTime bookingTime = com.duemet.shared.util.BranchClock.parseToBranchLocal(
                    request.getBookingTime(), bookingBranch);
            Booking created = bookingService.createBooking(
                    customerIdToUse,
                    request.getBranchId(),
                    request.getServiceId(),
                    request.getStaffId(),
                    bookingTime,
                    request.getClientNotes(),
                    request.getCustomerPackageId(),
                    request.getPaymentMethod(),
                    new BookingService.VisitRequest(request.getAddressId(), request.isUrgent(),
                            bookedByCustomer, request.getPromoCode())
            );

            Booking booking = bookingRepository.findByIdWithDetails(created.getId()).orElse(created);

            User customerUser = userRepository.findById(customerIdToUse).orElse(null);
            boolean pending = booking.getStatus() == BookingStatus.PENDING;
            boolean awaitingTransfer = pending && "TRANSFER".equalsIgnoreCase(booking.getPaymentMethod());
            boolean awaitingOnline = pending && "ONLINE".equalsIgnoreCase(booking.getPaymentMethod());
            String serviceName = booking.getService() == null ? "your appointment" : booking.getService().getName();
            String businessName = booking.resolvedBusiness() == null ? "The business" : booking.resolvedBusiness().getName();

            if (!pending) {
                // Pay at the venue (or a package session, or booked by the business): confirmed now.
                // Both sides get the full details by email and in-app.
                sendConfirmedMessages(booking, customerUser, serviceName, businessName);
            } else if (awaitingOnline) {
                notificationService.notify(customerUser, "Booking pending payment",
                        "Complete payment to confirm your appointment for " + when(booking.getBookingTime()) + ".");
            } else if (awaitingTransfer && booking.resolvedBusiness() != null) {
                // Pay now: the customer hears from BookingPaymentService once the screenshot is uploaded;
                // the business is told a paid booking is on its way to be checked.
                tenancyService.findOwner(booking.resolvedBusiness()).ifPresent(owner -> notificationService.notify(owner,
                        "New paid booking to check",
                        "A booking for " + when(bookingTime) + " is waiting. Check the customer's payment in Payments to confirm it."));
            }

            return ResponseEntity.ok(booking);
        } catch (com.duemet.shared.exception.BookingConflictException
                 | com.duemet.shared.exception.PlanLimitException
                 | org.springframework.dao.DataAccessException e) {
            // Let GlobalExceptionHandler map these (409 SLOT_UNAVAILABLE etc.) without leaking SQL text.
            throw e;
        } catch (java.time.format.DateTimeParseException e) {
            return ResponseEntity.badRequest().body(new MessageResponse("Booking failed: invalid bookingTime."));
        } catch (RuntimeException e) {
            return ResponseEntity.badRequest().body(new MessageResponse("Booking failed: " + e.getMessage()));
        }
    }

    @GetMapping("/bookings/branch/{branchId}")
    @PreAuthorize("hasAnyRole('BUSINESS_OWNER', 'BUSINESS_STAFF')")
    public ResponseEntity<?> getBranchBookings(
            @PathVariable Long branchId,
            @AuthenticationPrincipal CustomUserDetails userDetails) {

        Branch branch = branchRepository.findById(branchId)
                .orElseThrow(() -> new RuntimeException("Branch not found."));

        User user = userRepository.findById(userDetails.getId()).orElseThrow();
        if (userDetails.getRole() == UserRole.BUSINESS_OWNER) {
            Business business = tenancyService.findBusinessForUser(user)
                    .orElseThrow(() -> new RuntimeException("Business not found."));
            if (!tenancyService.branchBelongsToBusiness(branch, business)) {
                return ResponseEntity.status(403).body(new MessageResponse("Error: Unauthorized branch access."));
            }
        } else if (userDetails.getRole() == UserRole.BUSINESS_STAFF) {
            Staff staff = staffRepository.findByUser(user)
                    .orElseThrow(() -> new RuntimeException("Staff account not found."));
            if (!staff.getBranch().getId().equals(branchId)) {
                return ResponseEntity.status(403).body(new MessageResponse("Error: Unauthorized branch access for staff."));
            }
        }

        List<Booking> bookings = bookingRepository.findByBranchWithDetails(branch);
        return ResponseEntity.ok(bookings);
    }

    private static final java.time.format.DateTimeFormatter WHEN =
            java.time.format.DateTimeFormatter.ofPattern("EEE d MMM yyyy, h:mm a", java.util.Locale.ENGLISH);

    /** "Mon 23 Nov 2026, 5:30 PM" for messages and emails. */
    static String when(LocalDateTime t) {
        return t == null ? "" : WHEN.format(t);
    }

    /** A confirmed booking: the customer and the business each get every detail, by email and notification. */
    private void sendConfirmedMessages(Booking booking, User customerUser, String serviceName, String businessName) {
        String when = when(booking.getBookingTime());
        String staff = booking.getStaff() == null ? null : booking.getStaff().getName();
        String place = booking.getBranch() == null ? businessName
                : booking.getBranch().getName() + (booking.getBranch().getAddress() == null ? "" : ", " + booking.getBranch().getAddress());
        String price = (booking.getCurrency() == null ? "PKR" : booking.getCurrency().trim()) + " "
                + (booking.getTotalPrice() == null ? "0" : booking.getTotalPrice().stripTrailingZeros().toPlainString());
        String payment = "PACKAGE".equalsIgnoreCase(booking.getPaymentMethod()) ? "Paid with a package session"
                : "TRANSFER".equalsIgnoreCase(booking.getPaymentMethod()) ? "Paid by bank or wallet"
                : "Pay at the venue: " + price;
        String customerName = customerUser == null ? "A customer"
                : ((customerUser.getFirstName() == null ? "" : customerUser.getFirstName()) + " "
                        + (customerUser.getLastName() == null ? "" : customerUser.getLastName())).trim();

        if (customerUser != null) {
            notificationService.notify(customerUser, "Booking confirmed",
                    "Your " + serviceName + " at " + businessName + " on " + when + " is confirmed. Code " + booking.getPublicCode() + ".");
            mailService.sendNoticeEmail(customerUser.getEmail(), "Booking confirmed - " + businessName, "Your booking is confirmed",
                    java.util.Arrays.asList(
                            "Hi " + (customerUser.getFirstName() == null ? "there" : customerUser.getFirstName()) + ",",
                            "Your booking at " + businessName + " is confirmed.",
                            "Service: " + serviceName + (staff == null ? "" : " with " + staff),
                            "When: " + when,
                            "Where: " + place,
                            "Payment: " + payment,
                            "Booking code: " + booking.getPublicCode() + ". Show it when you arrive.",
                            "Need to change it? Open your booking to reschedule or cancel."),
                    "View booking", "/profile/bookings/" + booking.getId());
        }
        if (booking.resolvedBusiness() != null) {
            String note = customerName + " booked " + serviceName + (staff == null ? "" : " with " + staff) + " on " + when + ".";
            // findOwner returns an id-only user; load the full record for the email address.
            tenancyService.findOwner(booking.resolvedBusiness())
                    .flatMap(o -> userRepository.findById(o.getId()))
                    .ifPresent(owner -> {
                notificationService.notify(owner, "New confirmed booking", note + " " + payment + ".");
                mailService.sendNoticeEmail(owner.getEmail(), "New booking: " + booking.getPublicCode() + " - " + when,
                        "New confirmed booking",
                        java.util.Arrays.asList(
                                note,
                                "Customer: " + customerName
                                        + (customerUser == null || customerUser.getPhoneNumber() == null ? "" : ", " + customerUser.getPhoneNumber())
                                        + (customerUser == null || customerUser.getEmail() == null ? "" : ", " + customerUser.getEmail()),
                                "Where: " + place,
                                "Payment: " + payment,
                                "Booking code: " + booking.getPublicCode(),
                                booking.getClientNotes() == null || booking.getClientNotes().isBlank() ? null
                                        : "Customer's note: " + booking.getClientNotes()),
                        "Open bookings", "/business/bookings");
            });
        }
    }

    /**
     * The role to apply to this booking: an owner looking at their own booking at another business
     * (made in "Customer mode") is that booking's customer.
     */
    private UserRole actingRole(Booking booking, User user, UserRole role) {
        if (role != UserRole.BUSINESS_OWNER || booking.getCustomer() == null
                || !java.util.Objects.equals(booking.getCustomer().getId(), user.getId())) {
            return role;
        }
        Business own = tenancyService.findBusinessForUser(user).orElse(null);
        return own != null && tenancyService.bookingBelongsToBusiness(booking, own) ? role : UserRole.CUSTOMER;
    }

    @GetMapping("/bookings/{id}")
    @PreAuthorize("isAuthenticated()")
    public ResponseEntity<?> getBookingDetail(
            @PathVariable Long id,
            @AuthenticationPrincipal CustomUserDetails userDetails) {

        Booking booking = bookingRepository.findByIdWithDetails(id)
                .orElseThrow(() -> new RuntimeException("Booking not found."));

        User user = userRepository.findById(userDetails.getId()).orElseThrow();
        UserRole role = actingRole(booking, user, userDetails.getRole());

        // Check Authorization
        boolean isAuthorized = false;
        if (role == UserRole.SUPER_ADMIN) {
            isAuthorized = true;
        } else if (role == UserRole.CUSTOMER && java.util.Objects.equals(booking.getCustomer() == null ? null : booking.getCustomer().getId(), user.getId())) {
            isAuthorized = true;
        } else if (role == UserRole.BUSINESS_OWNER) {
            Business business = tenancyService.findBusinessForUser(user)
                    .orElseThrow(() -> new RuntimeException("Business not found."));
            if (tenancyService.bookingBelongsToBusiness(booking, business)) {
                isAuthorized = true;
            }
        } else if (userDetails.getRole() == UserRole.BUSINESS_STAFF) {
            Staff staff = staffRepository.findByUser(user)
                    .orElseThrow(() -> new RuntimeException("Staff account not found."));
            if (booking.getBranch() != null && staff.getBranch() != null
                    && booking.getBranch().getId().equals(staff.getBranch().getId())) {
                isAuthorized = true;
            }
        }

        if (!isAuthorized) {
            return ResponseEntity.status(403).body(new MessageResponse("Error: Unauthorized access to this booking."));
        }

        return ResponseEntity.ok(booking);
    }

    @PutMapping("/bookings/{id}/status")
    @PreAuthorize("isAuthenticated()")
    public ResponseEntity<?> updateBookingStatus(
            @PathVariable Long id,
            @Valid @RequestBody StatusUpdate request,
            @AuthenticationPrincipal CustomUserDetails userDetails) {

        Booking booking = bookingRepository.findByIdWithDetails(id)
                .orElseThrow(() -> new RuntimeException("Booking not found."));

        User user = userRepository.findById(userDetails.getId()).orElseThrow();
        BookingStatus newStatus;
        try {
            newStatus = BookingStatus.valueOf(request.getStatus().toUpperCase());
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(new MessageResponse("Error: Invalid booking status."));
        }
        UserRole role = actingRole(booking, user, userDetails.getRole());

        // Check Authorization
        boolean isAuthorized = false;
        if (role == UserRole.BUSINESS_OWNER) {
            Business business = tenancyService.findBusinessForUser(user)
                    .orElseThrow(() -> new RuntimeException("Business not found."));
            if (tenancyService.bookingBelongsToBusiness(booking, business)) {
                isAuthorized = true;
            }
        } else if (userDetails.getRole() == UserRole.BUSINESS_STAFF) {
            Staff staff = staffRepository.findByUser(user)
                    .orElseThrow(() -> new RuntimeException("Staff account not found."));
            if (booking.getBranch() != null && staff.getBranch() != null
                    && booking.getBranch().getId().equals(staff.getBranch().getId())) {
                isAuthorized = true;
            }
        } else if (role == UserRole.CUSTOMER && java.util.Objects.equals(booking.getCustomer() == null ? null : booking.getCustomer().getId(), user.getId())) {
            // Customer can ONLY transition to CANCELLED
            if (newStatus == BookingStatus.CANCELLED) {
                isAuthorized = true;
            } else {
                return ResponseEntity.status(403).body(new MessageResponse("Error: Customers can only cancel their bookings."));
            }
        }

        if (!isAuthorized) {
            return ResponseEntity.status(403).body(new MessageResponse("Error: Unauthorized status modification."));
        }

        BookingStatus previousStatus = booking.getStatus();
        if (!bookingStatusRules.isValidTransition(booking.getStatus(), newStatus, role)) {
            return ResponseEntity.badRequest().body(new MessageResponse(
                    "Error: Invalid status transition from " + booking.getStatus() + " to " + newStatus));
        }

        // A pay-now booking is confirmed by confirming its payment, never directly.
        if (newStatus == BookingStatus.CONFIRMED && booking.getStatus() == BookingStatus.PENDING
                && "TRANSFER".equalsIgnoreCase(booking.getPaymentMethod())
                && !"PAID".equalsIgnoreCase(booking.getPaymentStatus())) {
            return ResponseEntity.badRequest().body(new MessageResponse(
                    "This customer chose to pay now. Check their payment in Payments; confirming it confirms the booking."));
        }

        if (newStatus == BookingStatus.CANCELLED && booking.getStatus() != BookingStatus.CANCELLED) {
            if (role == UserRole.CUSTOMER) {
                bookingPolicyService.cancelByCustomer(booking, user, null);
            } else {
                bookingPolicyService.cancelByProvider(booking, user, null);
            }
        } else if (newStatus == BookingStatus.NO_SHOW) {
            bookingPolicyService.markNoShow(booking, user);
        } else {
            booking.setStatus(newStatus);
            bookingRepository.save(booking);
        }
        User customerUser = booking.getCustomer() != null
                ? userRepository.findById(booking.getCustomer().getId()).orElse(null)
                : null;
        if (previousStatus == BookingStatus.PENDING && newStatus == BookingStatus.CONFIRMED) {
            String businessName = booking.resolvedBusiness() == null ? "The business" : booking.resolvedBusiness().getName();
            String serviceName = booking.getService() == null ? "Your appointment" : booking.getService().getName();
            notificationService.notify(customerUser, "Booking confirmed",
                    businessName + " confirmed your " + serviceName + " on " + when(booking.getBookingTime()) + ".");
            if (customerUser != null) {
                mailService.sendNoticeEmail(customerUser.getEmail(), "Booking confirmed - " + businessName,
                        "Your booking is confirmed",
                        java.util.List.of("Hi " + (customerUser.getFirstName() == null ? "there" : customerUser.getFirstName()) + ",",
                                businessName + " confirmed your booking.",
                                "Service: " + serviceName,
                                "When: " + when(booking.getBookingTime()),
                                "Where: " + (booking.getBranch() == null ? businessName : booking.getBranch().getName()
                                        + (booking.getBranch().getAddress() == null ? "" : ", " + booking.getBranch().getAddress())),
                                "Booking code: " + booking.getPublicCode() + ". Show it when you arrive."),
                        "View booking", "/profile/bookings/" + booking.getId());
            }
            return ResponseEntity.ok(new MessageResponse("Booking confirmed. The customer was emailed."));
        }
        notificationService.notify(
                customerUser,
                "Booking updated",
                "Your booking status is now " + newStatus + "."
        );
        if (customerUser != null) {
            mailService.sendBookingStatusEmail(
                    customerUser.getEmail(),
                    customerUser.getFirstName(),
                    booking.getService().getName(),
                    when(booking.getBookingTime()),
                    newStatus.name()
            );
        }

        return ResponseEntity.ok(new MessageResponse("Booking status updated to " + newStatus));
    }

    @GetMapping("/customer/bookings")
    @PreAuthorize("hasAnyRole('CUSTOMER', 'BUSINESS_OWNER')")
    public ResponseEntity<?> getCustomerBookings(@AuthenticationPrincipal CustomUserDetails userDetails) {
        User customer = userRepository.findById(userDetails.getId())
                .orElseThrow(() -> new RuntimeException("Customer not found."));
        List<Booking> bookings = bookingRepository.findByCustomerUserWithDetails(customer);
        return ResponseEntity.ok(bookings);
    }

    @PutMapping("/customer/bookings/{id}/cancel")
    @PreAuthorize("hasAnyRole('CUSTOMER', 'BUSINESS_OWNER')")
    public ResponseEntity<?> cancelBookingByCustomer(
            @PathVariable Long id,
            @AuthenticationPrincipal CustomUserDetails userDetails) {

        Booking booking = bookingRepository.findByIdWithDetails(id)
                .orElseThrow(() -> new RuntimeException("Booking not found."));

        if (!java.util.Objects.equals(booking.getCustomer() == null ? null : booking.getCustomer().getId(), userDetails.getId())) {
            return ResponseEntity.status(403).body(new MessageResponse("Error: Unauthorized booking cancellation."));
        }

        if (!bookingStatusRules.isValidTransition(booking.getStatus(), BookingStatus.CANCELLED, UserRole.CUSTOMER)) {
            return ResponseEntity.badRequest().body(new MessageResponse(
                    "Error: Cannot cancel a booking in status " + booking.getStatus()));
        }

        com.duemet.booking.services.BookingPolicyService.CancelResult result = null;
        if (booking.getStatus() != BookingStatus.CANCELLED) {
            User customerUser = userRepository.findById(userDetails.getId()).orElse(null);
            result = bookingPolicyService.cancelByCustomer(booking, customerUser, null);
            String serviceName = booking.getService() != null ? booking.getService().getName() : "your appointment";
            String branchName = booking.getBranch() != null ? booking.getBranch().getName() : "the venue";
            notificationService.notify(
                    customerUser,
                    "Booking cancelled",
                    "Your booking for " + serviceName + " has been cancelled."
            );
            if (customerUser != null) {
                mailService.sendBookingCancelledEmail(
                        customerUser.getEmail(),
                        customerUser.getFirstName(),
                        serviceName,
                        when(booking.getBookingTime()),
                        branchName
                );
            }
        }

        if (result != null && result.late()) {
            java.util.Map<String, Object> body = new java.util.LinkedHashMap<>();
            body.put("message", result.fee().signum() > 0
                    ? "Booking cancelled. This was inside the free-cancellation window, so a late-cancellation fee of "
                        + result.currency() + " " + result.fee() + " is due to the provider."
                    : "Booking cancelled (late cancellation).");
            body.put("late", true);
            body.put("fee", result.fee());
            return ResponseEntity.ok(body);
        }
        return ResponseEntity.ok(new MessageResponse("Booking cancelled successfully."));
    }

    /** What cancelling now would mean under the business's policy, so the customer can decide first. */
    @GetMapping("/customer/bookings/{id}/cancel-preview")
    @PreAuthorize("hasAnyRole('CUSTOMER', 'BUSINESS_OWNER')")
    public ResponseEntity<?> cancelPreview(@PathVariable Long id, @AuthenticationPrincipal CustomUserDetails userDetails) {
        Booking booking = bookingRepository.findByIdWithDetails(id)
                .orElseThrow(() -> new RuntimeException("Booking not found."));
        if (booking.getCustomer() == null || !java.util.Objects.equals(booking.getCustomer() == null ? null : booking.getCustomer().getId(), userDetails.getId())) {
            return ResponseEntity.status(403).body(new MessageResponse("Error: Unauthorized."));
        }
        var preview = bookingPolicyService.previewCustomerCancel(booking);
        var policy = bookingPolicyService.policyFor(booking.resolvedBusiness().getId());
        java.util.Map<String, Object> body = new java.util.LinkedHashMap<>();
        body.put("late", preview.late());
        body.put("fee", preview.fee());
        body.put("currency", preview.currency());
        body.put("freeCancelHours", policy.freeCancelHours());
        body.put("policyText", policy.policyText());
        return ResponseEntity.ok(body);
    }

    /** Customer's track record, shown to the provider on a booking. */
    @GetMapping("/bookings/{id}/customer-reliability")
    @PreAuthorize("hasAnyRole('BUSINESS_OWNER', 'BUSINESS_STAFF')")
    public ResponseEntity<?> customerReliability(@PathVariable Long id,
                                                 @AuthenticationPrincipal CustomUserDetails userDetails) {
        Booking booking = bookingRepository.findByIdWithDetails(id)
                .orElseThrow(() -> new RuntimeException("Booking not found."));
        User user = userRepository.findById(userDetails.getId()).orElseThrow();
        Business own = tenancyService.findBusinessForUser(user).orElse(null);
        if (own == null || !tenancyService.bookingBelongsToBusiness(booking, own) || booking.getCustomer() == null) {
            return ResponseEntity.status(403).body(new MessageResponse("Error: Unauthorized."));
        }
        var r = bookingIncidentRepository.customerReliability(booking.getCustomer().getId());
        java.util.Map<String, Object> body = new java.util.LinkedHashMap<>();
        body.put("score", r.score());
        body.put("completed", r.completed());
        body.put("noShows", r.noShows());
        body.put("lateCancels", r.lateCancels());
        body.put("cancels", r.cancels());
        bookingIncidentRepository.findByBooking(id).ifPresent(incident -> body.put("incident", incident));
        return ResponseEntity.ok(body);
    }

    @PutMapping("/bookings/{id}/reschedule")
    @PreAuthorize("isAuthenticated()")
    public ResponseEntity<?> rescheduleBooking(
            @PathVariable Long id,
            @RequestParam String bookingTime,
            @AuthenticationPrincipal CustomUserDetails userDetails) {

        try {
            Booking existing = bookingRepository.findByIdWithDetails(id).orElse(null);
            LocalDateTime newTime = com.duemet.shared.util.BranchClock.parseToBranchLocal(
                    bookingTime, existing == null ? null : existing.getBranch());
            User user = userRepository.findById(userDetails.getId()).orElseThrow();
            UserRole role = existing == null ? userDetails.getRole() : actingRole(existing, user, userDetails.getRole());
            Booking updated = bookingService.rescheduleBooking(id, newTime, role, userDetails.getId());

            Booking booking = bookingRepository.findByIdWithDetails(updated.getId()).orElse(updated);
            boolean needsConfirm = role == UserRole.CUSTOMER && booking.getStatus() == BookingStatus.PENDING;
            String when = when(newTime);

            Long customerId = booking.getCustomer() != null ? booking.getCustomer().getId() : null;
            String serviceName = booking.getService() != null ? booking.getService().getName() : "your appointment";
            notificationService.notify(
                    customerId != null ? userRepository.findById(customerId).orElse(null) : null,
                    needsConfirm ? "New time requested" : "Appointment rescheduled",
                    needsConfirm
                            ? "You asked to move " + serviceName + " to " + when + ". The business will confirm the new time."
                            : "Your appointment for " + serviceName + " has been rescheduled to " + when + "."
            );

            // Tell the business too.
            if (booking.resolvedBusiness() != null) {
                tenancyService.findOwner(booking.resolvedBusiness()).ifPresent(owner ->
                        notificationService.notify(owner, needsConfirm ? "New time to confirm" : "Booking rescheduled",
                                needsConfirm
                                        ? "A customer moved " + serviceName + " to " + when + ". Confirm it in Bookings."
                                        : "A booking for " + serviceName + " was moved to " + when + "."));
            }
            return ResponseEntity.ok(booking);
        } catch (com.duemet.shared.exception.BookingConflictException
                 | com.duemet.shared.exception.PlanLimitException
                 | org.springframework.dao.DataAccessException e) {
            throw e;
        } catch (java.time.format.DateTimeParseException e) {
            return ResponseEntity.badRequest().body(new MessageResponse("Rescheduling failed: invalid bookingTime."));
        } catch (RuntimeException e) {
            return ResponseEntity.badRequest().body(new MessageResponse("Rescheduling failed: " + e.getMessage()));
        }
    }

}
