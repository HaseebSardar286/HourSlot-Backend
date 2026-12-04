package com.duemet.web.controller;

import com.duemet.billing.BookingPaymentService;
import com.duemet.billing.SubscriptionBillingService;
import com.duemet.identity.model.User;
import com.duemet.identity.repository.UserRepository;
import com.duemet.identity.security.CustomUserDetails;
import com.duemet.organization.model.Business;
import com.duemet.organization.model.Organization;
import com.duemet.organization.services.TenancyService;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

/**
 * Money tracking for both workspaces (multi-staff businesses and solo providers). Nothing here moves money:
 * customers pay the business directly and the business pays Duemet directly; these endpoints record it.
 */
@RestController
@RequestMapping("/api/workspace")
@PreAuthorize("hasAnyRole('BUSINESS_OWNER', 'BUSINESS_STAFF')")
public class WorkspaceMoneyController {
    private final BookingPaymentService payments;
    private final SubscriptionBillingService billing;
    private final TenancyService tenancy;
    private final UserRepository users;

    public WorkspaceMoneyController(BookingPaymentService payments, SubscriptionBillingService billing,
                                    TenancyService tenancy, UserRepository users) {
        this.payments = payments;
        this.billing = billing;
        this.tenancy = tenancy;
        this.users = users;
    }

    private User user(CustomUserDetails me) {
        return users.findById(me.getId()).orElseThrow();
    }

    private Business business(CustomUserDetails me) {
        return tenancy.requireBusinessForUser(user(me));
    }

    private Organization org(CustomUserDetails me) {
        return tenancy.requireOrganizationForUser(user(me));
    }

    // ---- how customers can pay this business

    @GetMapping("/payment-methods")
    public ResponseEntity<?> methods(@AuthenticationPrincipal CustomUserDetails me) {
        return ResponseEntity.ok(payments.methods(business(me).getId(), false));
    }

    @PostMapping("/payment-methods")
    @PreAuthorize("hasRole('BUSINESS_OWNER')")
    public ResponseEntity<?> addMethod(@RequestBody Map<String, Object> body, @AuthenticationPrincipal CustomUserDetails me) {
        return ResponseEntity.ok(payments.saveMethod(business(me).getId(), null, body));
    }

    @PutMapping("/payment-methods/{id}")
    @PreAuthorize("hasRole('BUSINESS_OWNER')")
    public ResponseEntity<?> updateMethod(@PathVariable Long id, @RequestBody Map<String, Object> body,
                                          @AuthenticationPrincipal CustomUserDetails me) {
        return ResponseEntity.ok(payments.saveMethod(business(me).getId(), id, body));
    }

    @DeleteMapping("/payment-methods/{id}")
    @PreAuthorize("hasRole('BUSINESS_OWNER')")
    public ResponseEntity<?> deleteMethod(@PathVariable Long id, @AuthenticationPrincipal CustomUserDetails me) {
        payments.deleteMethod(business(me).getId(), id);
        return ResponseEntity.noContent().build();
    }

    @PostMapping(value = "/payment-methods/{id}/qr", consumes = org.springframework.http.MediaType.MULTIPART_FORM_DATA_VALUE)
    @PreAuthorize("hasRole('BUSINESS_OWNER')")
    public ResponseEntity<?> uploadQr(@PathVariable Long id, @RequestPart("file") org.springframework.web.multipart.MultipartFile file,
                                      @AuthenticationPrincipal CustomUserDetails me) {
        return ResponseEntity.ok(payments.setMethodQr(business(me).getId(), id, file));
    }

    @DeleteMapping("/payment-methods/{id}/qr")
    @PreAuthorize("hasRole('BUSINESS_OWNER')")
    public ResponseEntity<?> removeQr(@PathVariable Long id, @AuthenticationPrincipal CustomUserDetails me) {
        return ResponseEntity.ok(payments.setMethodQr(business(me).getId(), id, null));
    }

    /** Pay-when-booking rules: off, optional or required, and how long an unpaid booking holds its slot. */
    @GetMapping("/payment-settings")
    public ResponseEntity<?> paymentSettings(@AuthenticationPrincipal CustomUserDetails me) {
        return ResponseEntity.ok(payments.settings(business(me).getId()));
    }

    @PutMapping("/payment-settings")
    @PreAuthorize("hasRole('BUSINESS_OWNER')")
    public ResponseEntity<?> savePaymentSettings(@RequestBody Map<String, Object> body, @AuthenticationPrincipal CustomUserDetails me) {
        return ResponseEntity.ok(payments.saveSettings(business(me).getId(), body));
    }

    // ---- package purchases waiting for the customer's payment

    @org.springframework.beans.factory.annotation.Autowired
    private com.duemet.billing.PackagePurchaseService packagePurchases;

    @GetMapping("/package-purchases")
    public ResponseEntity<?> packagePurchases(@AuthenticationPrincipal CustomUserDetails me) {
        return ResponseEntity.ok(packagePurchases.waiting(business(me).getId()));
    }

    @PostMapping("/package-purchases/{id}/confirm")
    public ResponseEntity<?> confirmPackage(@PathVariable Long id, @AuthenticationPrincipal CustomUserDetails me) {
        return ResponseEntity.ok(packagePurchases.confirm(business(me).getId(), id));
    }

    @PostMapping("/package-purchases/{id}/decline")
    public ResponseEntity<?> declinePackage(@PathVariable Long id, @RequestBody Map<String, String> body,
                                            @AuthenticationPrincipal CustomUserDetails me) {
        return ResponseEntity.ok(packagePurchases.decline(business(me).getId(), id, body.get("reason")));
    }

    // ---- refunds the business owes for cancelled, paid bookings

    @GetMapping("/refunds-due")
    public ResponseEntity<?> refundsDue(@AuthenticationPrincipal CustomUserDetails me) {
        return ResponseEntity.ok(payments.refundsDue(business(me).getId()));
    }

    @PostMapping("/refunds-due/{bookingId}/sent")
    public ResponseEntity<?> refundSent(@PathVariable Long bookingId, @RequestBody(required = false) Map<String, String> body,
                                        @AuthenticationPrincipal CustomUserDetails me) {
        payments.markRefunded(business(me).getId(), bookingId, body == null ? null : body.get("reference"));
        return ResponseEntity.ok(Map.of("ok", true));
    }

    // ---- customer payments ledger

    @GetMapping("/payment-records/{id}/proof")
    public ResponseEntity<byte[]> proof(@PathVariable Long id, @AuthenticationPrincipal CustomUserDetails me) {
        return CustomerMoneyController.image(payments.proof(id, null, business(me).getId()));
    }

    @GetMapping("/payment-records")
    public ResponseEntity<?> ledger(@RequestParam(required = false) String status,
                                    @AuthenticationPrincipal CustomUserDetails me) {
        return ResponseEntity.ok(payments.ledger(business(me).getId(), status));
    }

    @PostMapping("/bookings/{bookingId}/payment-records")
    public ResponseEntity<?> record(@PathVariable Long bookingId, @RequestBody Map<String, Object> body,
                                    @AuthenticationPrincipal CustomUserDetails me) {
        return ResponseEntity.ok(payments.businessRecord(business(me).getId(), me.getId(), bookingId, body));
    }

    @PostMapping("/payment-records/{id}/confirm")
    public ResponseEntity<?> confirm(@PathVariable Long id, @AuthenticationPrincipal CustomUserDetails me) {
        return ResponseEntity.ok(payments.review(business(me).getId(), me.getId(), id, true, null));
    }

    @PostMapping("/payment-records/{id}/reject")
    public ResponseEntity<?> reject(@PathVariable Long id, @RequestBody Map<String, String> body,
                                    @AuthenticationPrincipal CustomUserDetails me) {
        return ResponseEntity.ok(payments.review(business(me).getId(), me.getId(), id, false, body.get("reason")));
    }

    @GetMapping("/receipts/{id}")
    public ResponseEntity<?> receipt(@PathVariable Long id, @AuthenticationPrincipal CustomUserDetails me) {
        return ResponseEntity.ok(payments.receiptFor(id, null, business(me).getId()));
    }

    /** Check a customer's booking ticket at the counter by its code. */
    @GetMapping("/tickets/{code}")
    public ResponseEntity<?> ticket(@PathVariable String code, @AuthenticationPrincipal CustomUserDetails me) {
        return ResponseEntity.ok(payments.ticketForBusiness(business(me).getId(), code));
    }

    // ---- Duemet plan billing (owner only)

    @GetMapping("/billing")
    @PreAuthorize("hasRole('BUSINESS_OWNER')")
    public ResponseEntity<?> billing(@AuthenticationPrincipal CustomUserDetails me) {
        return ResponseEntity.ok(billing.overview(org(me)));
    }

    @PostMapping("/billing/invoices")
    @PreAuthorize("hasRole('BUSINESS_OWNER')")
    public ResponseEntity<?> requestPlan(@RequestBody Map<String, Object> body, @AuthenticationPrincipal CustomUserDetails me) {
        int months = body.get("months") instanceof Number n ? n.intValue() : 1;
        return ResponseEntity.ok(billing.requestPlan(org(me), me.getId(), String.valueOf(body.get("planCode")), months));
    }

    /**
     * Pay-by-bank/wallet window: the owner paid Duemet and submits their account, transaction ID and a screenshot of
     * the payment in one step (multipart form; the screenshot is the "proof" file).
     */
    @PostMapping(value = "/billing/pay", consumes = org.springframework.http.MediaType.MULTIPART_FORM_DATA_VALUE)
    @PreAuthorize("hasRole('BUSINESS_OWNER')")
    public ResponseEntity<?> payByTransfer(@RequestParam Map<String, String> form,
                                           @RequestParam(value = "proof", required = false) org.springframework.web.multipart.MultipartFile proof,
                                           @AuthenticationPrincipal CustomUserDetails me) {
        Map<String, Object> body = new java.util.LinkedHashMap<>(form);
        body.remove("proof");
        if (form.get("months") != null && !form.get("months").isBlank()) {
            body.put("months", Integer.parseInt(form.get("months").trim()));
        }
        if (form.get("invoiceId") != null && !form.get("invoiceId").isBlank()) {
            body.put("invoiceId", Long.parseLong(form.get("invoiceId").trim()));
        } else {
            body.remove("invoiceId");
        }
        return ResponseEntity.ok(billing.payByTransfer(org(me), me.getId(), body, proof));
    }

    /** The screenshot the owner uploaded for one plan payment. */
    @GetMapping("/billing/invoices/{id}/proof")
    @PreAuthorize("hasRole('BUSINESS_OWNER')")
    public ResponseEntity<byte[]> planProof(@PathVariable Long id, @AuthenticationPrincipal CustomUserDetails me) {
        var file = billing.proof(org(me).getId(), id);
        return ResponseEntity.ok().header("Cache-Control", "private, no-store")
                .contentType(org.springframework.http.MediaType.parseMediaType(file.contentType())).body(file.bytes());
    }

    @GetMapping("/billing/invoices/{id}")
    @PreAuthorize("hasRole('BUSINESS_OWNER')")
    public ResponseEntity<?> invoice(@PathVariable Long id, @AuthenticationPrincipal CustomUserDetails me) {
        return ResponseEntity.ok(billing.invoiceForOrg(org(me).getId(), id));
    }

    @PostMapping("/billing/invoices/{id}/payment")
    @PreAuthorize("hasRole('BUSINESS_OWNER')")
    public ResponseEntity<?> submitPayment(@PathVariable Long id, @RequestBody Map<String, Object> body,
                                           @AuthenticationPrincipal CustomUserDetails me) {
        return ResponseEntity.ok(billing.submitPayment(org(me).getId(), id, body));
    }

    @org.springframework.beans.factory.annotation.Autowired
    private com.duemet.billing.SafepaySubscriptionService cardBilling;

    /** One tap: returns Safepay's page where the owner approves the card; renewals are then automatic. */
    @PostMapping("/billing/card/checkout")
    @PreAuthorize("hasRole('BUSINESS_OWNER')")
    public ResponseEntity<?> cardCheckout(@RequestBody Map<String, Object> body, @AuthenticationPrincipal CustomUserDetails me) {
        if (!billing.cardEnabled()) {
            return ResponseEntity.status(410).body(Map.of("code", "CARD_OFF",
                    "message", "Card payment is switched off. Pay by bank or wallet and upload a screenshot."));
        }
        User u = user(me);
        Object ret = body.get("returnPath");
        return ResponseEntity.ok(cardBilling.startCheckout(org(me), u.getId(), u.getEmail(),
                String.valueOf(body.get("planCode")), ret == null ? null : String.valueOf(ret)));
    }

    @PostMapping("/billing/card/stop")
    @PreAuthorize("hasRole('BUSINESS_OWNER')")
    public ResponseEntity<?> cardStop(@AuthenticationPrincipal CustomUserDetails me) {
        return ResponseEntity.ok(cardBilling.stopAutoRenew(org(me)));
    }

    @PostMapping("/billing/invoices/{id}/cancel")
    @PreAuthorize("hasRole('BUSINESS_OWNER')")
    public ResponseEntity<?> cancel(@PathVariable Long id, @AuthenticationPrincipal CustomUserDetails me) {
        return ResponseEntity.ok(billing.cancelByOwner(org(me).getId(), id));
    }
}
