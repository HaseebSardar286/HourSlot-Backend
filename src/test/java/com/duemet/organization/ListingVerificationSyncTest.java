package com.duemet.organization;

import com.duemet.identity.repository.UserRepository;
import com.duemet.notification.services.NotificationService;
import com.duemet.organization.model.Business;
import com.duemet.organization.model.BusinessStatus;
import com.duemet.organization.model.BusinessVerificationDocument;
import com.duemet.organization.repository.BusinessRepository;
import com.duemet.organization.services.ListingVerificationSync;
import com.duemet.organization.services.ProviderListingService;
import com.duemet.organization.services.VerificationDocumentService;
import com.duemet.shared.jdbc.JdbcSupport;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Answers;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/** The listing rules: Tier 1 approval lists the business, Tier 2 only controls the verified badge. */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class ListingVerificationSyncTest {

    @Mock private VerificationDocumentService documents;
    @Mock private ProviderListingService listings;
    @Mock private BusinessRepository businessRepository;
    @Mock private NotificationService notifications;
    @Mock private UserRepository userRepository;
    @Mock(answer = Answers.RETURNS_DEEP_STUBS) private JdbcSupport jdbc;

    @InjectMocks private ListingVerificationSync sync;

    private static final String T1 = BusinessVerificationDocument.TRADE_LICENSE;
    private static final String T2 = BusinessVerificationDocument.TAX_ID;

    private Business business(BusinessStatus status, String publish, boolean verified) {
        Business b = new Business();
        b.setId(7L);
        b.setName("Test Studio");
        b.setStatus(status);
        b.setPublishStatus(publish);
        b.setVerified(verified);
        return b;
    }

    private void readiness(boolean tier1, boolean tier2) {
        when(documents.readiness(any())).thenReturn(Map.of("readyForListing", tier1, "readyForVerifiedBadge", tier2));
    }

    @SuppressWarnings("unchecked")
    private static List<String> changes(Map<String, Object> out) {
        return (List<String>) out.get("changes");
    }

    @Test
    void tier1Complete_approvesAndPublishesWhenNothingBlocks() {
        Business b = business(BusinessStatus.PENDING, "UNPUBLISHED", false);
        readiness(true, false);
        when(listings.publishBlockers(any())).thenReturn(List.of());

        Map<String, Object> out = sync.sync(b, 1L, T1, true);

        assertEquals(BusinessStatus.APPROVED, b.getStatus());
        assertEquals("PUBLISHED", b.getPublishStatus());
        assertEquals(Boolean.TRUE, out.get("live"));
        assertFalse(b.isVerified(), "Tier 1 alone must not grant the badge");
        assertTrue(changes(out).containsAll(List.of("LISTING_APPROVED", "PUBLISHED")));
    }

    @Test
    void tier1Complete_staysUnpublishedWhileSetupIsMissing() {
        Business b = business(BusinessStatus.PENDING, "UNPUBLISHED", false);
        readiness(true, false);
        when(listings.publishBlockers(any())).thenReturn(List.of("Add at least one service."));

        Map<String, Object> out = sync.sync(b, 1L, T1, true);

        assertEquals(BusinessStatus.APPROVED, b.getStatus());
        assertEquals("UNPUBLISHED", b.getPublishStatus());
        assertEquals(Boolean.FALSE, out.get("live"));
    }

    @Test
    void tier1Incomplete_doesNotApprove() {
        Business b = business(BusinessStatus.PENDING, "UNPUBLISHED", false);
        readiness(false, false);

        Map<String, Object> out = sync.sync(b, 1L, T1, true);

        assertEquals(BusinessStatus.PENDING, b.getStatus());
        assertTrue(changes(out).isEmpty());
        verify(businessRepository, never()).save(any());
    }

    @Test
    void tier1Rejection_takesLiveListingDown() {
        Business b = business(BusinessStatus.APPROVED, "PUBLISHED", true);
        readiness(false, true);

        Map<String, Object> out = sync.sync(b, 2L, T1, false);

        assertEquals(BusinessStatus.PENDING, b.getStatus());
        assertEquals("UNPUBLISHED", b.getPublishStatus());
        assertFalse(b.isVerified(), "Badge goes when the listing loses approval");
        assertTrue(changes(out).contains("UNLISTED"));
    }

    @Test
    void tier2Rejection_onlyRemovesBadge() {
        Business b = business(BusinessStatus.APPROVED, "PUBLISHED", true);
        readiness(true, false);

        Map<String, Object> out = sync.sync(b, 3L, T2, false);

        assertEquals(BusinessStatus.APPROVED, b.getStatus());
        assertEquals("PUBLISHED", b.getPublishStatus());
        assertFalse(b.isVerified());
        assertEquals(List.of("BADGE_REMOVED"), changes(out));
    }

    @Test
    void tier2Complete_grantsBadgeOnApprovedListing() {
        Business b = business(BusinessStatus.APPROVED, "PUBLISHED", false);
        readiness(true, true);

        sync.sync(b, 4L, T2, true);

        assertTrue(b.isVerified());
    }

    @Test
    void tier2Complete_withoutTier1_noBadge() {
        Business b = business(BusinessStatus.PENDING, "UNPUBLISHED", false);
        readiness(false, true);

        sync.sync(b, 4L, T2, true);

        assertFalse(b.isVerified());
        assertEquals(BusinessStatus.PENDING, b.getStatus());
    }

    @Test
    void suspendedListing_isNeverChanged() {
        Business b = business(BusinessStatus.SUSPENDED, "UNPUBLISHED", false);
        readiness(true, false);

        Map<String, Object> out = sync.sync(b, 1L, T1, true);

        assertEquals(BusinessStatus.SUSPENDED, b.getStatus());
        assertTrue(changes(out).isEmpty());
    }

    @Test
    void legacyApprovedListing_survivesUnrelatedTier2Review() {
        // Approved before documents existed: Tier 1 not complete, but no Tier 1 rejection happened.
        Business b = business(BusinessStatus.APPROVED, "PUBLISHED", false);
        readiness(false, false);

        sync.sync(b, 5L, T2, false);

        assertEquals(BusinessStatus.APPROVED, b.getStatus());
        assertEquals("PUBLISHED", b.getPublishStatus());
    }
}
