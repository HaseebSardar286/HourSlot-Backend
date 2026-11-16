package com.duemet.shared.config;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.annotation.Profile;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * Fails fast when the app starts under the prod profile with unsafe or missing settings,
 * instead of silently running with insecure defaults.
 */
@Component
@Profile("prod")
public class ProductionConfigGuard {

    private static final Logger log = LogManager.getLogger(ProductionConfigGuard.class);

    @Value("${app.security.cookie-secure:false}")
    private boolean cookieSecure;
    @Value("${app.security.jwt.secret:}")
    private String jwtSecret;
    @Value("${app.cors.allowed-origins:}")
    private String corsOrigins;
    @Value("${app.frontend-base-url:}")
    private String frontendBaseUrl;
    @Value("${app.r2.endpoint:}")
    private String r2Endpoint;
    @Value("${app.otp.log-codes:false}")
    private boolean otpLogCodes;
    @Value("${app.stripe.secret-key:}")
    private String stripeKey;
    @Value("${app.stripe.webhook-secret:}")
    private String stripeWebhookSecret;

    @EventListener(ApplicationReadyEvent.class)
    public void verify() {
        List<String> problems = new ArrayList<>();
        if (!cookieSecure) {
            problems.add("COOKIE_SECURE must be true (session cookies would be sent over plain HTTP)");
        }
        if (jwtSecret == null || jwtSecret.length() < 32) {
            problems.add("JWT_SECRET must be set and at least 32 characters");
        }
        if (corsOrigins.contains("localhost") || frontendBaseUrl.contains("localhost")) {
            problems.add("CORS_ALLOWED_ORIGINS / FRONTEND_BASE_URL still point at localhost");
        }
        if (r2Endpoint == null || r2Endpoint.isBlank()) {
            problems.add("R2_* object storage must be configured (local /uploads is world-readable and not durable)");
        }
        if (otpLogCodes) {
            problems.add("app.otp.log-codes must be false");
        }
        if (!stripeKey.isBlank() && stripeWebhookSecret.isBlank()) {
            problems.add("STRIPE_WEBHOOK_SECRET is required when STRIPE_SECRET_KEY is set");
        }
        if (!problems.isEmpty()) {
            problems.forEach(p -> log.error("Unsafe production configuration: {}", p));
            throw new IllegalStateException("Refusing to start with unsafe production configuration: " + problems);
        }
    }
}
