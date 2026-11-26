package com.duemet.organization.services;

import com.duemet.identity.repository.UserRepository;
import com.duemet.notification.services.NotificationService;
import com.duemet.organization.model.Business;
import com.duemet.organization.model.BusinessStatus;
import com.duemet.organization.repository.BusinessRepository;
import com.duemet.shared.jdbc.JdbcSupport;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Keeps a listing's visibility and badge in step with its approved verification documents.
 * Runs after every admin document review:
 * <ul>
 *   <li>All Tier 1 documents approved → listing approved, and published immediately when it already
 *       has a service, working hours and a location (otherwise it goes live when the owner publishes).</li>
 *   <li>A Tier 1 document rejected (the one just reviewed) on an approved listing → listing back to pending and unpublished.</li>
 *   <li>All Tier 2 documents approved (on an approved listing) → verified badge on; a Tier 2 rejection
 *       or the listing losing approval → badge off.</li>
 * </ul>
 * Rejected or suspended listings are never changed here; those are explicit admin decisions.
 */
@Service
public class ListingVerificationSync {
    private static final Logger log = LogManager.getLogger(ListingVerificationSync.class);

    private final VerificationDocumentService documents;
    private final ProviderListingService listings;
    private final BusinessRepository businessRepository;
    private final NotificationService notifications;
    private final UserRepository userRepository;
    private final JdbcSupport jdbc;

    public ListingVerificationSync(VerificationDocumentService documents, ProviderListingService listings,
                                   BusinessRepository businessRepository, NotificationService notifications,
                                   UserRepository userRepository, JdbcSupport jdbc) {
        this.documents = documents;
        this.listings = listings;
        this.businessRepository = businessRepository;
        this.notifications = notifications;
        this.userRepository = userRepository;
        this.jdbc = jdbc;
    }

    /** Applies the rules above and returns what changed (for the admin response and audit log). */
    @Transactional
    public Map<String, Object> sync(Business business, Long reviewedDocumentId, String reviewedType, boolean approved) {
        int reviewedTier = VerificationDocumentService.tierFor(reviewedType);
        Map<String, Object> readiness = documents.readiness(business);
        boolean tier1 = Boolean.TRUE.equals(readiness.get("readyForListing"));
        boolean tier2 = Boolean.TRUE.equals(readiness.get("readyForVerifiedBadge"));
        BusinessStatus status = business.getStatus();
        List<String> changes = new ArrayList<>();
        List<String> blockers = List.of();

        boolean locked = status == BusinessStatus.REJECTED || status == BusinessStatus.SUSPENDED;
        if (!locked) {
            if (tier1 && status != BusinessStatus.APPROVED) {
                business.setStatus(BusinessStatus.APPROVED);
                business.setRejectionReason(null);
                changes.add("LISTING_APPROVED");
            }
            if (tier1 && business.getStatus() == BusinessStatus.APPROVED
                    && !"PUBLISHED".equalsIgnoreCase(business.getPublishStatus())) {
                businessRepository.save(business);
                blockers = listings.publishBlockers(business);
                if (blockers.isEmpty()) {
                    business.setPublishStatus("PUBLISHED");
                    business.setOnboardingState("PUBLISHED");
                    changes.add("PUBLISHED");
                }
            }
            // Only an explicit Tier 1 rejection takes a live listing down (older listings approved before
            // documents existed are left alone until one of their Tier 1 documents is actually rejected).
            if (!approved && reviewedTier == 1 && !tier1 && status == BusinessStatus.APPROVED) {
                business.setStatus(BusinessStatus.PENDING);
                business.setPublishStatus("UNPUBLISHED");
                changes.add("UNLISTED");
            }
        }

        boolean shouldBeVerified = tier2 && business.getStatus() == BusinessStatus.APPROVED;
        boolean grant = shouldBeVerified && !business.isVerified();
        boolean revoke = business.isVerified() && (business.getStatus() != BusinessStatus.APPROVED
                || (!approved && reviewedTier == 2 && !tier2));
        if (grant || revoke) {
            business.setVerified(shouldBeVerified);
            changes.add(shouldBeVerified ? "BADGE_GRANTED" : "BADGE_REMOVED");
        }

        if (!changes.isEmpty()) {
            businessRepository.save(business);
            notifyOwner(business, changes, blockers, reviewedDocumentId);
            log.info("Listing {} verification sync: {}", business.getId(), changes);
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("changes", changes);
        out.put("status", business.getStatus() == null ? null : business.getStatus().name());
        out.put("publishStatus", business.getPublishStatus());
        out.put("verified", business.isVerified());
        out.put("live", business.getStatus() == BusinessStatus.APPROVED
                && "PUBLISHED".equalsIgnoreCase(business.getPublishStatus()));
        out.put("publishBlockers", blockers);
        return out;
    }

    private void notifyOwner(Business business, List<String> changes, List<String> blockers, Long documentId) {
        List<Long> owners = jdbc.jdbc().queryForList("""
                SELECT om.user_id FROM organization_members om
                WHERE om.organization_id = :org AND om.deleted_at IS NULL
                """, jdbc.params().addValue("org", business.getOrganization() == null ? -1L
                : business.getOrganization().getId()), Long.class);
        String title;
        String message;
        String event;
        if (changes.contains("PUBLISHED")) {
            event = "LISTING_LIVE";
            title = "Your listing is live";
            message = business.getName() + " is approved and now appears in search.";
        } else if (changes.contains("LISTING_APPROVED")) {
            event = "LISTING_APPROVED";
            title = "Documents approved";
            message = business.getName() + " is approved. To appear in search: " + String.join(" ", blockers)
                    + " Then publish from your dashboard.";
        } else if (changes.contains("UNLISTED")) {
            event = "LISTING_PAUSED";
            title = "Listing paused";
            message = "A required document for " + business.getName()
                    + " was not accepted, so the listing is hidden from search. Upload a new one from Verification.";
        } else if (changes.contains("BADGE_GRANTED")) {
            event = "BADGE_GRANTED";
            title = "Verified badge added";
            message = business.getName() + " now shows the verified badge.";
        } else {
            event = "BADGE_REMOVED";
            title = "Verified badge removed";
            message = "A Tier 2 document for " + business.getName()
                    + " was not accepted, so the verified badge is off until a new one is approved.";
        }
        for (Long id : owners) {
            userRepository.findById(id).ifPresent(u -> {
                try {
                    // One notice per reviewed document and outcome (NotificationService de-duplicates on event + reference).
                    notifications.notify(u, event, title, message, documentId);
                } catch (RuntimeException e) {
                    log.warn("Could not notify user {} about listing {}: {}", id, business.getId(), e.getMessage());
                }
            });
        }
    }
}
