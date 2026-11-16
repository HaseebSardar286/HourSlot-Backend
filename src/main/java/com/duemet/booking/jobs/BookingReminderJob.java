package com.duemet.booking.jobs;

import com.duemet.booking.model.Booking;
import com.duemet.booking.repository.BookingRepository;
import com.duemet.identity.model.User;
import com.duemet.notification.services.NotificationService;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import com.duemet.shared.util.BranchClock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

@Component
public class BookingReminderJob {
    private static final Logger log = LogManager.getLogger(BookingReminderJob.class);

    private final BookingRepository bookingRepository;
    private final NotificationService notificationService;

    public BookingReminderJob(BookingRepository bookingRepository, NotificationService notificationService) {
        this.bookingRepository = bookingRepository;
        this.notificationService = notificationService;
    }

    @Scheduled(cron = "${duemet.reminders.cron:0 */15 * * * *}")
    public void sendReminders() {
        remindWindow("REMINDER_24H", Duration.ofHours(23).plusMinutes(45), Duration.ofHours(24).plusMinutes(15),
                "Appointment tomorrow", "You have a confirmed appointment within 24 hours.");
        remindWindow("REMINDER_2H", Duration.ofHours(1).plusMinutes(45), Duration.ofHours(2).plusMinutes(15),
                "Appointment soon", "Your appointment starts in about 2 hours.");
    }

    /**
     * Bookings are stored as branch-local wall-clock time, so "now" must be evaluated per branch zone.
     * Fetch a candidate range wide enough for any zone (+/-15h), then filter by each branch's own clock.
     */
    private void remindWindow(String eventType, Duration fromOffset, Duration toOffset, String title, String message) {
        LocalDateTime serverNow = LocalDateTime.now();
        List<Booking> candidates = bookingRepository.findConfirmedBetween(
                serverNow.plus(fromOffset).minusHours(15), serverNow.plus(toOffset).plusHours(15));
        List<Booking> bookings = new ArrayList<>();
        for (Booking b : candidates) {
            LocalDateTime branchNow = BranchClock.now(b.getBranch());
            LocalDateTime t = b.getBookingTime();
            if (t != null && !t.isBefore(branchNow.plus(fromOffset)) && t.isBefore(branchNow.plus(toOffset))) {
                bookings.add(b);
            }
        }
        for (Booking booking : bookings) {
            User customer = booking.getCustomerUser();
            if (customer == null || customer.getId() == null) {
                continue;
            }
            String code = booking.getPublicCode() == null ? "#" + booking.getId() : booking.getPublicCode();
            notificationService.notify(customer, eventType, title, message + " (" + code + ")", booking.getId());
        }
        if (!bookings.isEmpty()) {
            log.info("Sent {} reminders for {}", bookings.size(), eventType);
        }
    }
}
