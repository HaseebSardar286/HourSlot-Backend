package com.duemet.web.controller;

import com.duemet.identity.security.CustomUserDetails;
import com.duemet.organization.services.TestBusinessService;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

/** Super admin: seed the four test businesses (one per plan), show or hide them, and reset their owner logins. */
@RestController
@RequestMapping("/api/admin/test-businesses")
@PreAuthorize("hasRole('SUPER_ADMIN')")
public class AdminTestBusinessController {

    private final TestBusinessService tests;

    public AdminTestBusinessController(TestBusinessService tests) {
        this.tests = tests;
    }

    @GetMapping
    public ResponseEntity<?> list() {
        return ResponseEntity.ok(tests.list());
    }

    @PostMapping("/seed")
    public ResponseEntity<?> seed(@AuthenticationPrincipal CustomUserDetails me) {
        return ResponseEntity.ok(Map.of("created", tests.seed(me.getId()), "businesses", tests.list()));
    }

    @PutMapping("/{id}/visibility")
    public ResponseEntity<?> visibility(@PathVariable Long id, @RequestBody Map<String, Boolean> body,
                                        @AuthenticationPrincipal CustomUserDetails me) {
        tests.setVisible(id, Boolean.TRUE.equals(body.get("visible")), me.getId());
        return ResponseEntity.ok(tests.list());
    }

    @PostMapping("/{id}/reset-password")
    public ResponseEntity<?> resetPassword(@PathVariable Long id, @AuthenticationPrincipal CustomUserDetails me) {
        return ResponseEntity.ok(tests.resetPassword(id, me.getId()));
    }
}
