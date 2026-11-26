package com.duemet.web.controller;

import com.duemet.billing.BookingPaymentService;
import com.duemet.billing.PaymentFiles;
import com.duemet.identity.security.CustomUserDetails;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

/** A customer's booking ticket, how to pay the business, reporting a payment, and receipts. */
@RestController
@RequestMapping("/api/customer")
public class CustomerMoneyController {
    private final BookingPaymentService payments;

    public CustomerMoneyController(BookingPaymentService payments) {
        this.payments = payments;
    }

    @GetMapping("/bookings/{id}/ticket")
    public ResponseEntity<?> ticket(@PathVariable Long id, @AuthenticationPrincipal CustomUserDetails me) {
        return ResponseEntity.ok(payments.ticketForCustomer(me.getId(), id));
    }

    /** "I paid": the screenshot is required, the transaction ID is optional. */
    @PostMapping(value = "/bookings/{id}/payments", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<?> reportPayment(@PathVariable Long id,
                                           @RequestParam String methodType,
                                           @RequestParam String amount,
                                           @RequestParam(required = false) String reference,
                                           @RequestParam(required = false) String note,
                                           @RequestPart(value = "proof", required = false) MultipartFile proof,
                                           @AuthenticationPrincipal CustomUserDetails me) {
        return ResponseEntity.ok(payments.customerSubmit(me.getId(), id, methodType, amount, reference, note, proof));
    }

    /** The business's bank and wallet accounts, shown on the booking screen when paying now. */
    @GetMapping("/businesses/{businessId}/payment-methods")
    public ResponseEntity<?> accounts(@PathVariable Long businessId) {
        return ResponseEntity.ok(payments.methods(businessId, true).stream()
                .filter(m -> BookingPaymentService.REMOTE_METHODS.contains(String.valueOf(m.get("methodType"))))
                .toList());
    }

    @GetMapping("/payment-records/{id}/proof")
    public ResponseEntity<byte[]> proof(@PathVariable Long id, @AuthenticationPrincipal CustomUserDetails me) {
        return image(payments.proof(id, me.getId(), null));
    }

    static ResponseEntity<byte[]> image(PaymentFiles.Loaded f) {
        return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType(f.contentType()))
                .header(HttpHeaders.CACHE_CONTROL, "private, max-age=300")
                .header("X-Content-Type-Options", "nosniff")
                .body(f.bytes());
    }

    @GetMapping("/receipts/{id}")
    public ResponseEntity<?> receipt(@PathVariable Long id, @AuthenticationPrincipal CustomUserDetails me) {
        return ResponseEntity.ok(payments.receiptFor(id, me.getId(), null));
    }
}
