package com.duemet.billing;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Map;

/**
 * Thin REST client for Safepay (https://safepay-docs.netlify.app). Server calls authenticate with the
 * {@code X-SFPY-MERCHANT-SECRET} header; webhooks are signed with HMAC-SHA512 in {@code X-SFPY-SIGNATURE}.
 */
@Component
public class SafepayClient {
    private static final ObjectMapper JSON = new ObjectMapper();

    @Value("${app.safepay.environment:sandbox}") private String envEnvironment;
    @Value("${app.safepay.secret-key:}") private String envSecretKey;
    @Value("${app.safepay.webhook-secret:}") private String envWebhookSecret;
    @Value("${app.safepay.cancel-path:/client/subscriptions/v1/{id}/cancel}") private String cancelPath;
    @Value("${app.safepay.subscribe-path:/checkout/subscribe}") private String subscribePath;

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    private final GatewaySettingsService settings;
    private String cachedToken;
    private Instant tokenExpires = Instant.EPOCH;

    public SafepayClient(GatewaySettingsService settings) {
        this.settings = settings;
        settings.onChange(this::forgetToken);
    }

    private synchronized void forgetToken() {
        cachedToken = null;
        tokenExpires = Instant.EPOCH;
    }

    // Values a super admin saved in Admin > Billing win; server env vars are the fallback.
    private String environment() {
        return pick(settings.get(GatewaySettingsService.ENVIRONMENT), envEnvironment);
    }

    private String secretKey() {
        return pick(settings.get(GatewaySettingsService.SECRET_KEY), envSecretKey);
    }

    private String webhookSecret() {
        return pick(settings.get(GatewaySettingsService.WEBHOOK_SECRET), envWebhookSecret);
    }

    private static String pick(String saved, String fallback) {
        return saved != null && !saved.isBlank() ? saved : fallback == null ? "" : fallback;
    }

    /** For the admin page: which values come from server config. */
    public Map<String, Object> adminView() {
        return settings.adminView(!envSecretKey.isBlank(), !envWebhookSecret.isBlank(), envEnvironment);
    }

    /** Checks the saved keys by asking Safepay for a checkout token. */
    public Map<String, Object> testConnection() {
        if (!enabled()) {
            return Map.of("ok", false, "message", "Add the secret key first.");
        }
        try {
            forgetToken();
            passport();
            return Map.of("ok", true, "message", "Connected to Safepay " + env() + "."
                    + (webhookSecret().isBlank() ? " Add the webhook secret so payments are confirmed automatically." : ""));
        } catch (RuntimeException e) {
            return Map.of("ok", false, "message", "Safepay rejected the key: " + e.getMessage());
        }
    }

    public boolean enabled() {
        return !secretKey().isBlank();
    }

    public boolean canCancel() {
        return enabled() && !cancelPath.isBlank();
    }

    private boolean production() {
        return "production".equalsIgnoreCase(environment().trim());
    }

    private String apiBase() {
        return production() ? "https://api.getsafepay.com" : "https://sandbox.api.getsafepay.com";
    }

    private String env() {
        return production() ? "production" : "sandbox";
    }

    /** Short-lived checkout auth token (valid about an hour; renewed 5 minutes early). */
    private synchronized String passport() {
        if (cachedToken != null && Instant.now().isBefore(tokenExpires)) {
            return cachedToken;
        }
        JsonNode res = send(HttpRequest.newBuilder(URI.create(apiBase() + "/client/passport/v1/token"))
                .POST(HttpRequest.BodyPublishers.noBody()));
        String token = res.path("data").asText("");
        if (token.isBlank()) {
            throw new IllegalStateException("Safepay did not return a checkout token.");
        }
        cachedToken = token;
        tokenExpires = Instant.now().plus(Duration.ofMinutes(55));
        return token;
    }

    /** Hosted page where the business approves the card for a Safepay subscription plan. */
    public String subscriptionCheckoutUrl(String safepayPlanId, String redirectUrl, String cancelUrl, String reference) {
        // Same URL Safepay's own SDK builds (SubscriptionsCheckout::constructURL). `reference` is echoed in the
        // subscription.created webhook, which is how we tie the new subscription to the business.
        String checkoutHost = production() ? "https://getsafepay.com" : "https://sandbox.api.getsafepay.com";
        return checkoutHost + subscribePath + "?env=" + env()
                + "&plan_id=" + enc(safepayPlanId)
                + "&auth_token=" + enc(passport())
                + "&cancel_url=" + enc(cancelUrl)
                + "&redirect_url=" + enc(redirectUrl)
                + (reference == null ? "" : "&reference=" + enc(reference));
    }

    /** Stops future renewals at Safepay. Only call when {@link #canCancel()}. */
    public void cancelSubscription(String subscriptionId) {
        String path = cancelPath.replace("{id}", enc(subscriptionId));
        send(HttpRequest.newBuilder(URI.create(apiBase() + (path.startsWith("/") ? path : "/" + path)))
                .POST(HttpRequest.BodyPublishers.noBody()));
    }

    /** True when the raw body was signed with our webhook secret. */
    public boolean validSignature(byte[] rawBody, String signature) {
        String webhookSecret = webhookSecret();
        if (webhookSecret.isBlank() || signature == null || signature.isBlank()) {
            return false;
        }
        try {
            Mac mac = Mac.getInstance("HmacSHA512");
            mac.init(new SecretKeySpec(webhookSecret.getBytes(StandardCharsets.UTF_8), "HmacSHA512"));
            String expected = HexFormat.of().formatHex(mac.doFinal(rawBody));
            return MessageDigest.isEqual(expected.getBytes(StandardCharsets.US_ASCII),
                    signature.trim().toLowerCase().getBytes(StandardCharsets.US_ASCII));
        } catch (Exception e) {
            return false;
        }
    }

    private JsonNode send(HttpRequest.Builder req) {
        try {
            HttpResponse<String> res = http.send(req.header("X-SFPY-MERCHANT-SECRET", secretKey())
                    .header("Content-Type", "application/json").timeout(Duration.ofSeconds(20)).build(),
                    HttpResponse.BodyHandlers.ofString());
            if (res.statusCode() >= 300) {
                throw new IllegalStateException("Safepay returned " + res.statusCode() + ".");
            }
            return res.body() == null || res.body().isBlank() ? JSON.createObjectNode() : JSON.readTree(res.body());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Safepay could not be reached.");
        } catch (java.io.IOException e) {
            throw new IllegalStateException("Safepay could not be reached.");
        }
    }

    private static String enc(String s) {
        return URLEncoder.encode(s == null ? "" : s, StandardCharsets.UTF_8);
    }
}
