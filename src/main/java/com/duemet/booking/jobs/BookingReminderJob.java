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

    @org.springframework.beans.factory.annotation.Autowired
    private com.duemet.organization.services.SystemSettingService platformSettings;

    private static final Logger log = LogManager.getLogger(BookingReminderJob.class);

    private static final java.time.format.DateTimeFormatter WHEN =
            java.time.format.DateTimeFormatter.ofPattern("EEE d MMM, h:mm a", java.util.Locale.ENGLISH);

    private final BookingRepository bookingRepository;
    private final NotificationService notificationService;
    private final com.duemet.notification.repository.NotificationRepository notificationRepository;
    private final com.duemet.notification.services.MailService mailService;

    public BookingReminderJob(BookingRepository bookingRepository, NotificationService notificationService,
                              com.duemet.notification.repository.NotificationRepository notificationRepository,
                              com.duemet.notification.services.MailService mailService) {
        this.bookingRepository = bookingRepository;
        this.notificationService = notificationService;
        this.notificationRepository = notificationRepository;
        this.mailService = mailService;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.duemet.frontdesk.OpsSupport ops;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.duemet.frontdesk.AttendanceService attendanceService;

    @Scheduled(cron = "${duemet.reminders.cron:0 */15 * * * *}")
    public void sendReminders() {
        // First reminder: hours before set in Admin → Settings → Booking rules (default 24).
        int h = platformSettings == null ? 24 : platformSettings.integer("booking.reminderHours");
        remindWindow("REMINDER_24H", Duration.ofHours(h).minusMinutes(15), Duration.ofHours(h).plusMinutes(15),
                h == 24 ? "Appointment tomorrow" : "Appointment reminder",
                "You have a confirmed appointment in about " + h + " hours.");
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
        java.util.Map<Long, com.duemet.frontdesk.OpsSupport.Settings> settingsCache = new java.util.HashMap<>();
        for (Booking booking : bookings) {
            User customer = booking.getCustomerUser();
            if (customer == null || customer.getId() == null) {
                continue;
            }
            // Each business chooses which reminders go out and whether customers are asked to confirm.
            com.duemet.frontdesk.OpsSupport.Settings settings = com.duemet.frontdesk.OpsSupport.Settings.DEFAULTS;
            Long businessId = booking.resolvedBusiness() == null ? null : booking.resolvedBusiness().getId();
            if (ops != null && businessId != null) {
                settings = settingsCache.computeIfAbsent(businessId, ops::settings);
            }
            if ("REMINDER_24H".equals(eventType) ? !settings.reminder24h() : !settings.reminder2h()) {
                continue;
            }
            String code = booking.getPublicCode() == null ? "#" + booking.getId() : booking.getPublicCode();
            // The job windows overlap, so only email when this reminder has not been recorded yet.
            boolean firstTime = !notificationRepository.existsEvent(customer.getId(), eventType, booking.getId());
            boolean ask = settings.askConfirmation() && attendanceService != null;
            notificationService.notify(customer, eventType, title,
                    message + " (" + code + ")" + (ask ? " Open the booking to confirm you're coming." : ""), booking.getId());
            if (firstTime && "REMINDER_24H".equals(eventType) && customer.getEmail() != null) {
                try {
                    mailService.sendBookingReminderEmail(
                            customer.getEmail(),
                            customer.getFirstName(),
                            booking.getService() == null ? "appointment" : booking.getService().getName(),
                            booking.getBookingTime().format(WHEN),
                            booking.getBranch() == null ? "" : booking.getBranch().getName(),
                            code,
                            ask ? attendanceService.tokenFor(booking.getId()) : null);
                } catch (Exception ex) {
                    log.warn("Reminder email failed for booking {}: {}", booking.getId(), ex.getMessage());
                }
            }
        }
        if (!bookings.isEmpty()) {
            log.info("Sent {} reminders for {}", bookings.size(), eventType);
        }
    }
}
