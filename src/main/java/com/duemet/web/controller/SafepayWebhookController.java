package com.duemet.web.controller;

import com.duemet.billing.SafepaySubscriptionService;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

/**
 * Safepay webhook endpoint (public; trust comes from the HMAC signature, not the session).
 * Register https://&lt;api-host&gt;/api/public/safepay/webhook in Safepay > Developers > Endpoints (events 2.0.0).
 */
@RestController
public class SafepayWebhookController {
    private final SafepaySubscriptionService service;

    public SafepayWebhookController(SafepaySubscriptionService service) {
        this.service = service;
    }

    @PostMapping("/api/public/safepay/webhook")
    public ResponseEntity<Void> webhook(@RequestBody byte[] body,
                                        @RequestHeader(value = "X-SFPY-SIGNATURE", required = false) String signature) {
        return service.handleWebhook(body, signature) ? ResponseEntity.ok().build() : ResponseEntity.status(400).build();
    }
}
