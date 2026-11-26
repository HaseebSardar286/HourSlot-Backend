package com.duemet.web;

import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.ClassPathScanningCandidateComponentProvider;
import org.springframework.core.type.filter.AnnotationTypeFilter;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Forces an explicit access decision for every controller. A controller is acceptable if its URL prefix is
 * gated in SecurityConfig, it carries @PreAuthorize, or it is on the reviewed list below (public by design,
 * or authorised per-record inside the service layer, e.g. "only the job's customer or provider").
 * Adding a new controller without one of these fails this test.
 */
class ControllerAuthorizationGuardTest {

    private static final List<String> URL_GATED_PREFIXES =
            List.of("/api/customer", "/api/business", "/api/admin");

    /** Reviewed: access is enforced per-record in services, or the endpoint is intentionally public. */
    private static final Set<String> REVIEWED = Set.of(
            "AuthController", "AvailabilityController", "DiscoveryController", "GeoController",
            "GeocodeController", "WhatsAppWebhookController", "ProbeIgnoreController",
            "UserProfileController", "NotificationController", "CustomerAddressController",
            "CustomerMediaController", "ProviderWorkspaceController", "ProviderOpsController",
            "ProviderController", "JobController", "ServiceRequestController", "CommunityController",
            // Feed reads are public; every write requires a signed-in user and authorship is checked in CommunityFeedService.
            "CommunityFeedController",
            // Mixed controllers whose only unannotated endpoints are public GETs (/api/public/**, reviews) or the
            // Stripe webhook, which authenticates by signature rather than by session.
            "CategoryController", "GrowthToolsController", "PaymentController",
            "ProviderToolsController", "PushController", "ReviewController",
            // Walk-in self sign-up and reminder replies: public, access by unguessable token only.
            "PublicFrontDeskController",
            // Safepay webhook: public, authenticated by the HMAC-SHA512 X-SFPY-SIGNATURE header.
            "SafepayWebhookController");

    @Test
    void everyControllerHasAnExplicitAccessDecision() throws Exception {
        ClassPathScanningCandidateComponentProvider scanner = new ClassPathScanningCandidateComponentProvider(false);
        scanner.addIncludeFilter(new AnnotationTypeFilter(RestController.class));
        List<String> unreviewed = new ArrayList<>();
        for (var bd : scanner.findCandidateComponents("com.duemet.web.controller")) {
            Class<?> c = Class.forName(bd.getBeanClassName());
            RequestMapping rm = c.getAnnotation(RequestMapping.class);
            String base = rm != null && rm.value().length > 0 ? rm.value()[0] : "";
            boolean gated = URL_GATED_PREFIXES.stream().anyMatch(base::startsWith);
            boolean annotated = c.isAnnotationPresent(PreAuthorize.class)
                    || java.util.Arrays.stream(c.getDeclaredMethods())
                            .filter(m -> java.util.Arrays.stream(m.getAnnotations()).anyMatch(a ->
                                    a.annotationType().getSimpleName().endsWith("Mapping")))
                            .allMatch(m -> m.isAnnotationPresent(PreAuthorize.class));
            boolean reviewed = REVIEWED.contains(c.getSimpleName());
            if (!(gated || annotated || reviewed)) {
                unreviewed.add(c.getSimpleName() + " (" + base + ")");
            }
        }
        assertTrue(unreviewed.isEmpty(), "Controllers with no access decision: " + unreviewed);
    }
}
