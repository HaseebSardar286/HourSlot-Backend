package com.duemet.web.controller;

import com.duemet.billing.SubscriptionBillingService;
import com.duemet.billing.SupportTicketService;
import com.duemet.identity.security.CustomUserDetails;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

/** Super admin: confirm plan payments received in Duemet's account, and answer support tickets. */
@RestController
@RequestMapping("/api/admin")
@PreAuthorize("hasRole('SUPER_ADMIN')")
public class AdminBillingController {
    private final SubscriptionBillingService billing;
    private final SupportTicketService support;
    private final com.duemet.billing.SafepayClient safepay;
    private final com.duemet.billing.GatewaySettingsService gateway;

    public AdminBillingController(SubscriptionBillingService billing, SupportTicketService support,
                                  com.duemet.billing.SafepayClient safepay, com.duemet.billing.GatewaySettingsService gateway) {
        this.billing = billing;
        this.support = support;
        this.safepay = safepay;
        this.gateway = gateway;
    }

    /** Duemet's Safepay account: environment, masked keys and the Safepay plan ID for each paid plan. */
    @GetMapping("/billing/gateway")
    public ResponseEntity<?> gateway() {
        return ResponseEntity.ok(safepay.adminView());
    }

    @PutMapping("/billing/gateway")
    public ResponseEntity<?> saveGateway(@RequestBody Map<String, Object> body, @AuthenticationPrincipal CustomUserDetails me) {
        gateway.save(body, me.getId());
        return ResponseEntity.ok(safepay.adminView());
    }

    @PostMapping("/billing/gateway/test")
    public ResponseEntity<?> testGateway() {
        return ResponseEntity.ok(safepay.testConnection());
    }

    /** Duemet's bank/wallet details that businesses pay plans into. */
    @GetMapping("/billing/payee")
    public ResponseEntity<?> payee() {
        return ResponseEntity.ok(billing.payee());
    }

    @PutMapping("/billing/payee")
    public ResponseEntity<?> savePayee(@RequestBody Map<String, Object> body, @AuthenticationPrincipal CustomUserDetails me) {
        return ResponseEntity.ok(billing.savePayee(body, me.getId()));
    }

    @PostMapping(value = "/billing/payee/qr", consumes = org.springframework.http.MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<?> payeeQr(@RequestParam("file") org.springframework.web.multipart.MultipartFile file,
                                     @AuthenticationPrincipal CustomUserDetails me) {
        return ResponseEntity.ok(billing.savePayeeQr(file, me.getId()));
    }

    @DeleteMapping("/billing/payee/qr")
    public ResponseEntity<?> removePayeeQr(@AuthenticationPrincipal CustomUserDetails me) {
        return ResponseEntity.ok(billing.savePayeeQr(null, me.getId()));
    }

    /** The payment screenshot a business uploaded, to check before confirming. */
    @GetMapping("/billing/invoices/{id}/proof")
    public ResponseEntity<byte[]> proof(@PathVariable Long id) {
        var file = billing.proof(null, id);
        return ResponseEntity.ok().header("Cache-Control", "private, no-store")
                .contentType(org.springframework.http.MediaType.parseMediaType(file.contentType())).body(file.bytes());
    }

    @GetMapping("/billing/invoices")
    public ResponseEntity<?> invoices(@RequestParam(required = false) String status) {
        return ResponseEntity.ok(billing.adminList(status));
    }

    @GetMapping("/billing/invoices/{id}")
    public ResponseEntity<?> invoice(@PathVariable Long id) {
        return ResponseEntity.ok(billing.invoice(id));
    }

    @PostMapping("/billing/invoices")
    public ResponseEntity<?> create(@RequestBody Map<String, Object> body, @AuthenticationPrincipal CustomUserDetails me) {
        Long orgId = body.get("organizationId") instanceof Number n ? n.longValue() : null;
        if (orgId == null) {
            throw new IllegalArgumentException("organizationId is required.");
        }
        int months = body.get("months") instanceof Number n ? n.intValue() : 1;
        return ResponseEntity.ok(billing.adminCreate(orgId, String.valueOf(body.get("planCode")), months, me.getId()));
    }

    @PostMapping("/billing/invoices/{id}/confirm")
    public ResponseEntity<?> confirm(@PathVariable Long id, @RequestBody(required = false) Map<String, String> body,
                                     @AuthenticationPrincipal CustomUserDetails me) {
        return ResponseEntity.ok(billing.adminConfirm(id, me.getId(), body == null ? null : body.get("note")));
    }

    @PostMapping("/billing/invoices/{id}/reject")
    public ResponseEntity<?> reject(@PathVariable Long id, @RequestBody Map<String, String> body,
                                    @AuthenticationPrincipal CustomUserDetails me) {
        return ResponseEntity.ok(billing.adminReject(id, me.getId(), body.get("reason")));
    }

    @PostMapping("/billing/invoices/{id}/void")
    public ResponseEntity<?> voidInvoice(@PathVariable Long id, @RequestBody(required = false) Map<String, String> body,
                                         @AuthenticationPrincipal CustomUserDetails me) {
        return ResponseEntity.ok(billing.adminVoid(id, me.getId(), body == null ? null : body.get("reason")));
    }

    @GetMapping("/support/tickets")
    public ResponseEntity<?> tickets(@RequestParam(required = false) String status,
                                     @RequestParam(required = false) String category) {
        return ResponseEntity.ok(Map.of("tickets", support.adminList(status, category), "counts", support.adminCounts()));
    }

    @GetMapping("/support/tickets/{id}")
    public ResponseEntity<?> ticket(@PathVariable Long id, @AuthenticationPrincipal CustomUserDetails me) {
        return ResponseEntity.ok(support.get(id, me.getId(), true));
    }

    @PostMapping("/support/tickets/{id}/messages")
    public ResponseEntity<?> reply(@PathVariable Long id, @RequestBody Map<String, String> body,
                                   @AuthenticationPrincipal CustomUserDetails me) {
        return ResponseEntity.ok(support.reply(id, me.getId(), true, body.get("message")));
    }

    @PatchMapping("/support/tickets/{id}")
    public ResponseEntity<?> update(@PathVariable Long id, @RequestBody Map<String, String> body,
                                    @AuthenticationPrincipal CustomUserDetails me) {
        return ResponseEntity.ok(support.setStatus(id, me.getId(), true, body.get("status"), body.get("priority")));
    }
}
