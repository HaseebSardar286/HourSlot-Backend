package com.duemet.frontdesk;

import com.duemet.booking.model.Booking;
import com.duemet.booking.repository.BookingRepository;
import com.duemet.booking.services.BookingPolicyService;
import com.duemet.identity.model.User;
import com.duemet.identity.repository.UserRepository;
import com.duemet.shared.jdbc.JdbcSupport;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * "Will you make it?" answers from booking reminders. Customers confirm or cancel from the email link
 * (token, no login) or from their booking page; the desk sees who confirmed.
 */
@Service
public class AttendanceService {

    private final JdbcSupport jdbc;
    private final OpsSupport ops;
    private final BookingRepository bookingRepository;
    private final BookingPolicyService policyService;
    private final UserRepository userRepository;

    public AttendanceService(OpsSupport ops, BookingRepository bookingRepository, BookingPolicyService policyService,
                             UserRepository userRepository) {
        this.ops = ops;
        this.jdbc = ops.jdbc();
        this.bookingRepository = bookingRepository;
        this.policyService = policyService;
        this.userRepository = userRepository;
    }

    /** Token for the reminder email link; created once per booking. */
    public String tokenFor(Long bookingId) {
        jdbc.update("UPDATE bookings SET confirm_token = :t WHERE id = :id AND confirm_token IS NULL",
                jdbc.params().addValue("t", OpsSupport.token()).addValue("id", bookingId));
        return jdbc.jdbc().queryForObject("SELECT confirm_token FROM bookings WHERE id = :id", Map.of("id", bookingId), String.class);
    }

    private Long bookingIdForToken(String token) {
        List<Long> ids = jdbc.jdbc().queryForList("SELECT id FROM bookings WHERE confirm_token = :t AND deleted_at IS NULL",
                Map.of("t", token == null ? "" : token), Long.class);
        if (ids.isEmpty()) throw new IllegalArgumentException("This link is no longer valid.");
        return ids.get(0);
    }

    public Map<String, Object> summaryByToken(String token) {
        return summary(bookingIdForToken(token));
    }

    public Map<String, Object> summary(Long bookingId) {
        Map<String, Object> r = jdbc.jdbc().queryForMap("""
                SELECT b.id, b.public_code, b.status, b.booking_time, b.attendance_reply, bz.name AS business_name,
                       br.name AS branch_name, br.address, sv.name AS service_name, st.display_name AS staff_name
                FROM bookings b JOIN branches br ON br.id = b.branch_id JOIN businesses bz ON bz.id = br.business_id
                LEFT JOIN LATERAL (SELECT service_id, staff_id FROM booking_items WHERE booking_id = b.id ORDER BY sort_order, id LIMIT 1) i ON TRUE
                LEFT JOIN services sv ON sv.id = i.service_id
                LEFT JOIN staff st ON st.id = i.staff_id
                WHERE b.id = :id
                """, Map.of("id", bookingId));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("code", r.get("public_code"));
        out.put("status", r.get("status"));
        out.put("time", ((Timestamp) r.get("booking_time")).toLocalDateTime().toString());
        out.put("reply", r.get("attendance_reply"));
        out.put("businessName", r.get("business_name"));
        out.put("branchName", r.get("branch_name"));
        out.put("address", r.get("address"));
        out.put("serviceName", r.get("service_name"));
        out.put("staffName", r.get("staff_name"));
        Booking booking = bookingRepository.findByIdWithDetails(bookingId).orElse(null);
        if (booking != null && ("CONFIRMED".equals(r.get("status")) || "PENDING".equals(r.get("status")))) {
            var preview = policyService.previewCustomerCancel(booking);
            out.put("cancelFee", preview.fee());
            out.put("cancelLate", preview.late());
            out.put("currency", preview.currency());
        }
        return out;
    }

    public Map<String, Object> replyByToken(String token, boolean attending) {
        Long id = bookingIdForToken(token);
        reply(id, attending, null);
        return summary(id);
    }

    /** Customer answers from their own booking page. */
    public Map<String, Object> replyAsCustomer(Long bookingId, Long customerId, boolean attending) {
        requireCustomer(bookingId, customerId);
        reply(bookingId, attending, customerId);
        return summary(bookingId);
    }

    public Map<String, Object> summaryForCustomer(Long bookingId, Long customerId) {
        requireCustomer(bookingId, customerId);
        return summary(bookingId);
    }

    private void requireCustomer(Long bookingId, Long customerId) {
        Long owner = jdbc.jdbc().queryForList("SELECT customer_user_id FROM bookings WHERE id = :id AND deleted_at IS NULL",
                Map.of("id", bookingId), Long.class).stream().findFirst().orElse(null);
        if (owner == null || !owner.equals(customerId)) throw new SecurityException("This isn't your booking.");
    }

    @Transactional
    void reply(Long bookingId, boolean attending, Long actingCustomerId) {
        Booking booking = bookingRepository.findByIdWithDetails(bookingId)
                .orElseThrow(() -> new IllegalArgumentException("Booking not found."));
        String status = booking.getStatus().name();
        if (!"CONFIRMED".equals(status) && !"PENDING".equals(status)) {
            throw new IllegalStateException("This booking is already " + status.toLowerCase().replace('_', ' ') + ".");
        }
        Long businessId = booking.resolvedBusiness() == null ? null : booking.resolvedBusiness().getId();
        String who = booking.getCustomerUser() == null ? "A customer" : customerName(booking.getCustomerUser().getId());
        String when = booking.getBookingTime().format(java.time.format.DateTimeFormatter.ofPattern("EEE d MMM, h:mm a", java.util.Locale.ENGLISH));
        if (attending) {
            jdbc.update("UPDATE bookings SET attendance_reply = 'CONFIRMED', attendance_replied_at = NOW() WHERE id = :id",
                    jdbc.params().addValue("id", bookingId));
            if (businessId != null) {
                ops.notifyOwner(businessId, "ATTENDANCE_CONFIRMED", "Customer confirmed",
                        who + " confirmed " + booking.getPublicCode() + " (" + when + ").", bookingId);
            }
        } else {
            User customer = booking.getCustomerUser() == null ? null
                    : userRepository.findById(booking.getCustomerUser().getId()).orElse(null);
            if (customer == null) throw new IllegalStateException("Please contact the business to cancel this booking.");
            policyService.cancelByCustomer(booking, customer, "Declined from reminder");
            jdbc.update("UPDATE bookings SET attendance_reply = 'DECLINED', attendance_replied_at = NOW() WHERE id = :id",
                    jdbc.params().addValue("id", bookingId));
            if (businessId != null) {
                ops.notifyOwner(businessId, "ATTENDANCE_DECLINED", "Customer can't make it",
                        who + " cancelled " + booking.getPublicCode() + " (" + when + ") from the reminder. The slot is free again.", bookingId);
            }
        }
    }

    private String customerName(Long userId) {
        return jdbc.jdbc().queryForList("""
                SELECT COALESCE(NULLIF(TRIM(CONCAT(first_name, ' ', last_name)), ''), 'A customer') FROM users WHERE id = :id
                """, Map.of("id", userId), String.class).stream().findFirst().orElse("A customer");
    }
}
