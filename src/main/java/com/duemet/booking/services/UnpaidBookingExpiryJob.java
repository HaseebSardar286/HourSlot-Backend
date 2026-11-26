package com.duemet.booking.services;

import com.duemet.booking.repository.BookingRepository;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;

/**
 * Releases slots held by abandoned Stripe checkouts (PENDING + ONLINE + UNPAID).
 */
@Component
public class UnpaidBookingExpiryJob {

    private static final Logger log = LogManager.getLogger(UnpaidBookingExpiryJob.class);
    private static final int EXPIRY_MINUTES = 20;

    private final BookingRepository bookingRepository;
    private final com.duemet.marketing.PromoCodeService promoCodeService;

    private final com.duemet.billing.BookingPaymentService bookingPayments;

    public UnpaidBookingExpiryJob(BookingRepository bookingRepository,
                                  com.duemet.marketing.PromoCodeService promoCodeService,
                                  com.duemet.billing.BookingPaymentService bookingPayments) {
        this.bookingRepository = bookingRepository;
        this.promoCodeService = promoCodeService;
        this.bookingPayments = bookingPayments;
    }

    @Scheduled(fixedDelayString = "${app.booking.unpaid-expiry-ms:60000}")
    public void expireAbandonedOnlineBookings() {
        int expired = bookingRepository.expireUnpaidOnlinePending(
                LocalDateTime.now().minusMinutes(EXPIRY_MINUTES));
        int released = bookingPayments.expireUnpaidTransfers();
        if (released > 0) {
            log.info("Released {} transfer booking(s) with no payment uploaded in time", released);
        }
        if (expired > 0) {
            log.info("Expired {} unpaid online booking(s) older than {} minutes", expired, EXPIRY_MINUTES);
        }
        if (expired + released > 0) {
            promoCodeService.releaseForCancelledBookings();
        }
    }
}
