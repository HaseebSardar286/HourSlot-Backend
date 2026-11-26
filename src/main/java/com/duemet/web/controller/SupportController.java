package com.duemet.web.controller;

import com.duemet.billing.SupportTicketService;
import com.duemet.identity.repository.UserRepository;
import com.duemet.identity.security.CustomUserDetails;
import com.duemet.organization.model.Business;
import com.duemet.organization.services.TenancyService;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

/** Any signed-in user's own support tickets. */
@RestController
@RequestMapping("/api/support")
@PreAuthorize("isAuthenticated()")
public class SupportController {
    private final SupportTicketService support;
    private final TenancyService tenancy;
    private final UserRepository users;

    public SupportController(SupportTicketService support, TenancyService tenancy, UserRepository users) {
        this.support = support;
        this.tenancy = tenancy;
        this.users = users;
    }

    @GetMapping("/tickets")
    public ResponseEntity<?> mine(@AuthenticationPrincipal CustomUserDetails me) {
        return ResponseEntity.ok(support.mine(me.getId()));
    }

    @PostMapping("/tickets")
    public ResponseEntity<?> open(@RequestBody Map<String, Object> body, @AuthenticationPrincipal CustomUserDetails me) {
        Long businessId = users.findById(me.getId()).flatMap(tenancy::findBusinessForUser).map(Business::getId).orElse(null);
        return ResponseEntity.ok(support.open(me.getId(), businessId, body));
    }

    @GetMapping("/tickets/{id}")
    public ResponseEntity<?> get(@PathVariable Long id, @AuthenticationPrincipal CustomUserDetails me) {
        return ResponseEntity.ok(support.get(id, me.getId(), false));
    }

    @PostMapping("/tickets/{id}/messages")
    public ResponseEntity<?> reply(@PathVariable Long id, @RequestBody Map<String, String> body,
                                   @AuthenticationPrincipal CustomUserDetails me) {
        return ResponseEntity.ok(support.reply(id, me.getId(), false, body.get("message")));
    }

    @PatchMapping("/tickets/{id}")
    public ResponseEntity<?> update(@PathVariable Long id, @RequestBody Map<String, String> body,
                                    @AuthenticationPrincipal CustomUserDetails me) {
        return ResponseEntity.ok(support.setStatus(id, me.getId(), false, body.get("status"), null));
    }
}
