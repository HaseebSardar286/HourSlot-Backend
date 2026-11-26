package com.duemet.billing;

import com.duemet.organization.model.Organization;
import com.duemet.shared.jdbc.JdbcSupport;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * One-tap plan payments. The owner taps "Pay with card", approves the card once on Safepay's hosted page,
 * and from then on Safepay charges every month. Safepay's webhooks (never the browser redirect) mark the
 * invoice paid and extend the plan.
 */
@Service
public class SafepaySubscriptionService {
    private static final Logger log = LogManager.getLogger(SafepaySubscriptionService.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final ZoneId PK = ZoneId.of("Asia/Karachi");
    private static final String REF_PREFIX = "duemet-chk-";

    private final SafepayClient safepay;
    private final SubscriptionBillingService billing;
    private final BillingSupport support;
    private final JdbcSupport jdbc;

    @Value("${app.frontend-base-url:http://localhost:3000}") private String frontendBase;

    public SafepaySubscriptionService(SafepayClient safepay, SubscriptionBillingService billing, BillingSupport support) {
        this.safepay = safepay;
        this.billing = billing;
        this.support = support;
        this.jdbc = support.jdbc();
    }

    @Value("${app.safepay.plans:}") private String planMap;

    public boolean enabled() {
        return safepay.enabled();
    }

    /** Applies SAFEPAY_PLANS ("PRO:plan_abc,BUSINESS:plan_def") to the plans table on startup. */
    @org.springframework.context.event.EventListener(org.springframework.boot.context.event.ApplicationReadyEvent.class)
    public void syncPlanIds() {
        if (planMap == null || planMap.isBlank()) {
            return;
        }
        for (String pair : planMap.split(",")) {
            String[] kv = pair.split(":", 2);
            if (kv.length == 2 && !kv[0].isBlank() && kv[1].trim().matches("[A-Za-z0-9_-]{3,64}")) {
                // Only fills gaps: plan IDs a super admin saved in Admin > Billing are never overwritten.
                jdbc.update("""
                        UPDATE subscription_plans SET safepay_plan_id = :id
                         WHERE code = :c AND (safepay_plan_id IS NULL OR safepay_plan_id = '')
                        """,
                        jdbc.params().addValue("id", kv[1].trim()).addValue("c", kv[0].trim().toUpperCase(Locale.ROOT)));
            }
        }
    }

    /** Starts card checkout for a paid plan and returns the Safepay page to send the owner to. */
    @Transactional
    public Map<String, Object> startCheckout(Organization org, Long actorUserId, String actorEmail, String planCode, String returnPath) {
        if (!safepay.enabled()) {
            throw new IllegalStateException("Card payments are not switched on yet. Pay by bank or wallet for now.");
        }
        Map<String, Object> plan = jdbc.jdbc().queryForList("""
                SELECT id, price, safepay_plan_id FROM subscription_plans WHERE code = :c AND is_active = TRUE
                """, jdbc.params().addValue("c", planCode == null ? "" : planCode.trim().toUpperCase(Locale.ROOT)))
                .stream().findFirst().orElseThrow(() -> new IllegalArgumentException("That plan is not available."));
        if (((BigDecimal) plan.get("price")).signum() == 0) {
            throw new IllegalArgumentException("The free plan needs no payment.");
        }
        String sfPlan = plan.get("safepay_plan_id") == null ? "" : String.valueOf(plan.get("safepay_plan_id")).trim();
        if (sfPlan.isEmpty()) {
            throw new IllegalStateException("Card payment is not set up for this plan yet. Pay by bank or wallet for now.");
        }
        boolean alreadyOn = jdbc.exists("""
                SELECT COUNT(*) FROM organization_subscriptions WHERE organization_id = :o AND auto_renew
                   AND safepay_status = 'ACTIVE' AND plan_id = :p
                """, jdbc.params().addValue("o", org.getId()).addValue("p", plan.get("id")));
        if (alreadyOn) {
            throw new IllegalStateException("This plan already renews automatically on your card.");
        }
        // Older unfinished checkouts for this business no longer count.
        jdbc.update("UPDATE safepay_checkouts SET status = 'EXPIRED' WHERE organization_id = :o AND status = 'OPEN'",
                jdbc.params().addValue("o", org.getId()));
        Long checkoutId = jdbc.insert("""
                INSERT INTO safepay_checkouts (organization_id, plan_id, safepay_plan_id, email, created_by_user_id)
                VALUES (:o, :p, :sp, :e, :u) RETURNING id
                """, jdbc.params().addValue("o", org.getId()).addValue("p", plan.get("id")).addValue("sp", sfPlan)
                .addValue("e", actorEmail == null ? null : actorEmail.trim().toLowerCase(Locale.ROOT)).addValue("u", actorUserId));
        boolean safePath = returnPath != null && returnPath.matches("^/(business|provider)/[A-Za-z0-9/_-]*$");
        String back = frontendBase.replaceAll("/+$", "") + (safePath ? returnPath : "/business/plan");
        String sep = back.contains("?") ? "&" : "?";
        return Map.of("checkoutUrl", safepay.subscriptionCheckoutUrl(sfPlan, back + sep + "card=done",
                back + sep + "card=cancelled", REF_PREFIX + checkoutId));
    }

    /** Owner turns off automatic renewal; the plan stays active until the paid period ends. */
    @Transactional
    public Map<String, Object> stopAutoRenew(Organization org) {
        if (!stopAutoRenew(org.getId(), org.getName())) {
            throw new IllegalStateException("Automatic renewal is already off.");
        }
        return Map.of("autoRenew", false);
    }

    /**
     * A bank/wallet payment moved the business to a different plan: stop charging the card for the old one,
     * otherwise the next card charge would switch the business back.
     */
    @org.springframework.transaction.event.TransactionalEventListener
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.REQUIRES_NEW)
    public void onBankPlanSwitched(SubscriptionBillingService.BankPlanSwitched e) {
        List<Map<String, Object>> rows = jdbc.jdbc().queryForList("""
                SELECT o.name, c.plan_id AS card_plan_id
                  FROM organization_subscriptions s JOIN organizations o ON o.id = s.organization_id
                  LEFT JOIN safepay_checkouts c ON c.safepay_subscription_id = s.safepay_subscription_id
                 WHERE s.organization_id = :o AND s.auto_renew ORDER BY s.id DESC, c.id DESC LIMIT 1
                """, jdbc.params().addValue("o", e.organizationId()));
        if (rows.isEmpty()) {
            return;
        }
        Object cardPlan = rows.get(0).get("card_plan_id");
        if (cardPlan instanceof Number n && n.longValue() == e.planId()) {
            return; // paid ahead for the same plan by bank; the card keeps renewing it
        }
        if (stopAutoRenew(e.organizationId(), String.valueOf(rows.get(0).get("name")))) {
            support.notifyUsers(support.organizationMemberIds(e.organizationId()), "AUTO_RENEW_STOPPED",
                    "Card auto-renew turned off",
                    "You moved to a new plan by bank or wallet, so we stopped renewing your old plan on your card. "
                            + "Tap Pay with card on the new plan if you want it to renew automatically.", e.organizationId());
        }
    }

    /** Turns automatic card renewal off. Returns false when it was already off. */
    private boolean stopAutoRenew(Long orgId, String orgName) {
        List<Map<String, Object>> rows = jdbc.jdbc().queryForList("""
                SELECT id, safepay_subscription_id FROM organization_subscriptions
                 WHERE organization_id = :o AND auto_renew ORDER BY id DESC LIMIT 1
                """, jdbc.params().addValue("o", orgId));
        if (rows.isEmpty()) {
            return false;
        }
        String subId = (String) rows.get(0).get("safepay_subscription_id");
        boolean cancelledAtSafepay = false;
        if (subId != null && safepay.canCancel()) {
            try {
                safepay.cancelSubscription(subId);
                cancelledAtSafepay = true;
            } catch (RuntimeException e) {
                log.warn("Safepay cancel failed for {}: {}", subId, e.getMessage());
            }
        }
        jdbc.update("""
                UPDATE organization_subscriptions SET auto_renew = FALSE, cancel_at_period_end = TRUE,
                       safepay_status = CASE WHEN :c THEN 'CANCELED' ELSE safepay_status END, updated_at = now()
                 WHERE id = :id
                """, jdbc.params().addValue("c", cancelledAtSafepay).addValue("id", rows.get(0).get("id")));
        if (!cancelledAtSafepay && subId != null) {
            support.notifyUsers(support.superAdminIds(), "SAFEPAY_CANCEL_NEEDED", "Cancel a Safepay subscription",
                    orgName + " turned off automatic renewal. Cancel Safepay subscription " + subId
                            + " in the Safepay dashboard so the card is not charged again.", orgId);
        }
        return true;
    }

    // ---------------------------------------------------------------- webhooks

    /** Verifies and applies one Safepay webhook. Returns false when the signature is wrong. */
    public boolean handleWebhook(byte[] rawBody, String signature) {
        if (!safepay.validSignature(rawBody, signature)) {
            return false;
        }
        JsonNode event;
        try {
            event = JSON.readTree(rawBody);
        } catch (Exception e) {
            return false;
        }
        String type = event.path("type").asText("");
        String token = event.path("token").asText(event.path("id").asText(""));
        if (!token.isEmpty() && jdbc.update(
                "INSERT INTO safepay_events (token, type) VALUES (:t, :ty) ON CONFLICT (token) DO NOTHING",
                jdbc.params().addValue("t", token).addValue("ty", type)) == 0) {
            return true; // already processed
        }
        try {
            apply(type, event.path("data"));
        } catch (RuntimeException e) {
            // Let Safepay retry: forget the event so the retry is processed.
            if (!token.isEmpty()) {
                jdbc.update("DELETE FROM safepay_events WHERE token = :t", jdbc.params().addValue("t", token));
            }
            throw e;
        }
        return true;
    }

    void apply(String type, JsonNode d) {
        String subId = d.path("id").asText("");
        if (subId.isEmpty() || !type.startsWith("subscription.")) {
            return;
        }
        Long orgId = organizationFor(subId, d);
        if (orgId == null) {
            log.warn("Safepay {} for unknown subscription {}", type, subId);
            return;
        }
        String status = d.path("status").asText("").toUpperCase(Locale.ROOT);
        switch (type) {
            case "subscription.created", "subscription.resumed", "subscription.updated" -> setStatus(orgId, subId, status, true);
            case "subscription.payment.succeeded" -> {
                Long planId = planFor(d.path("plan_id").asText(""), orgId);
                BigDecimal amount = BigDecimal.valueOf(d.path("amount").asLong(0)).movePointLeft(2).setScale(2, RoundingMode.HALF_UP);
                billing.recordCardPayment(orgId, planId, amount, d.path("currency").asText("PKR"),
                        d.path("transaction_id").asText(null), date(d.path("current_period_start_date")),
                        date(d.path("current_period_end_date")));
                setStatus(orgId, subId, "ACTIVE", true);
            }
            case "subscription.payment.failed", "subscription.unpaid" -> {
                setStatus(orgId, subId, "UNPAID", true);
                String why = d.path("transaction_error_message").asText("");
                support.notifyUsers(support.organizationMemberIds(orgId), "CARD_PAYMENT_FAILED", "Card payment failed",
                        "We could not charge your card for your Duemet plan" + (why.isBlank() ? "" : " (" + why + ")")
                                + ". Open Plan & billing and tap Pay with card to use another card.", orgId);
            }
            case "subscription.canceled", "subscription.ended", "subscription.paused" ->
                    setStatus(orgId, subId, status.isEmpty() ? "CANCELED" : status, false);
            default -> { }
        }
    }

    /** The business behind a Safepay subscription: known already, or the latest open checkout it came from. */
    private Long organizationFor(String subId, JsonNode d) {
        List<Long> known = jdbc.jdbc().queryForList(
                "SELECT organization_id FROM organization_subscriptions WHERE safepay_subscription_id = :s",
                jdbc.params().addValue("s", subId), Long.class);
        if (!known.isEmpty()) {
            return known.get(0);
        }
        // 1) Our own reference, passed on the checkout URL and returned by Safepay with the new subscription.
        Map<String, Object> match = null;
        String ref = d.path("reference").asText("");
        if (ref.startsWith(REF_PREFIX) && ref.substring(REF_PREFIX.length()).matches("\\d{1,18}")) {
            match = jdbc.jdbc().queryForList("""
                    SELECT id, organization_id FROM safepay_checkouts WHERE id = :id AND status <> 'LINKED'
                    """, jdbc.params().addValue("id", Long.parseLong(ref.substring(REF_PREFIX.length()))))
                    .stream().findFirst().orElse(null);
        }
        // 2) Fallback: the latest open checkout for the same Safepay plan and billing email.
        if (match == null) {
            String plan = d.path("plan_id").asText("");
            String email = d.path("customer_email").asText("").trim().toLowerCase(Locale.ROOT);
            List<Map<String, Object>> open = jdbc.jdbc().queryForList("""
                    SELECT id, organization_id, email FROM safepay_checkouts
                     WHERE safepay_plan_id = :p AND status = 'OPEN' AND created_at > now() - interval '1 day'
                     ORDER BY created_at DESC
                    """, jdbc.params().addValue("p", plan));
            match = open.stream().filter(r -> email.equals(r.get("email"))).findFirst()
                    .orElse(open.size() == 1 ? open.get(0) : null);
        }
        if (match == null) {
            return null;
        }
        Long orgId = ((Number) match.get("organization_id")).longValue();
        jdbc.update("UPDATE safepay_checkouts SET status = 'LINKED', safepay_subscription_id = :s, linked_at = now() WHERE id = :id",
                jdbc.params().addValue("s", subId).addValue("id", match.get("id")));
        // A business has one card subscription: detach it from any older row, then attach it to the current one.
        jdbc.update("""
                UPDATE organization_subscriptions SET safepay_subscription_id = :s, updated_at = now()
                 WHERE id = (SELECT id FROM organization_subscriptions WHERE organization_id = :o ORDER BY id DESC LIMIT 1)
                """, jdbc.params().addValue("s", subId).addValue("o", orgId));
        return orgId;
    }

    private Long planFor(String safepayPlanId, Long orgId) {
        return jdbc.jdbc().queryForList("SELECT id FROM subscription_plans WHERE safepay_plan_id = :p",
                        jdbc.params().addValue("p", safepayPlanId), Long.class).stream().findFirst()
                .orElseGet(() -> jdbc.jdbc().queryForObject("""
                        SELECT plan_id FROM safepay_checkouts WHERE organization_id = :o ORDER BY created_at DESC LIMIT 1
                        """, jdbc.params().addValue("o", orgId), Long.class));
    }

    private void setStatus(Long orgId, String subId, String status, boolean autoRenew) {
        jdbc.update("""
                UPDATE organization_subscriptions SET safepay_subscription_id = :s, safepay_status = :st,
                       auto_renew = :ar, cancel_at_period_end = NOT :ar, updated_at = now()
                 WHERE id = (SELECT id FROM organization_subscriptions WHERE organization_id = :o ORDER BY id DESC LIMIT 1)
                """, jdbc.params().addValue("s", subId).addValue("st", status.isEmpty() ? null : status)
                .addValue("ar", autoRenew).addValue("o", orgId));
    }

    /** Safepay timestamps look like {"seconds": 1698758572, "nanos": 0}; ISO strings are accepted too. */
    private static LocalDate date(JsonNode n) {
        if (n == null || n.isMissingNode() || n.isNull()) {
            return null;
        }
        if (n.has("seconds")) {
            return Instant.ofEpochSecond(n.path("seconds").asLong()).atZone(PK).toLocalDate();
        }
        String s = n.asText("");
        try {
            return s.length() >= 10 ? LocalDate.parse(s.substring(0, 10)) : null;
        } catch (Exception e) {
            return null;
        }
    }
}
