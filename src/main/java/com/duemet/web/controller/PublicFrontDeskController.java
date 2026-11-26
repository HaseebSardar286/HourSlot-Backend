package com.duemet.web.controller;

import com.duemet.frontdesk.AttendanceService;
import com.duemet.frontdesk.FrontDeskService;
import com.duemet.organization.model.Business;
import com.duemet.organization.repository.BusinessRepository;
import lombok.Data;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Public by design (no login): customers join a walk-in queue from the QR at the door and follow their
 * ticket, and answer "are you coming?" from a reminder link. Access is by unguessable token only.
 */
@RestController
@RequestMapping("/api/public")
public class PublicFrontDeskController {

    private final FrontDeskService frontDesk;
    private final AttendanceService attendance;
    private final BusinessRepository businessRepository;

    public PublicFrontDeskController(FrontDeskService frontDesk, AttendanceService attendance,
                                     BusinessRepository businessRepository) {
        this.frontDesk = frontDesk;
        this.attendance = attendance;
        this.businessRepository = businessRepository;
    }

    private Business business(String slug) {
        return businessRepository.findBySlug(slug).orElseThrow(() -> new IllegalArgumentException("Business not found."));
    }

    @org.springframework.beans.factory.annotation.Autowired
    private com.duemet.billing.BookingPaymentService payments;

    /** Whether the booking screen offers "pay now by transfer", and whether it is required. No account details. */
    @GetMapping("/businesses/{businessId}/payment-options")
    public Map<String, Object> paymentOptions(@PathVariable Long businessId) {
        businessRepository.findById(businessId).orElseThrow(() -> new IllegalArgumentException("Business not found."));
        return payments.bookingOptions(businessId);
    }

    @GetMapping("/queue/{slug}/join")
    public Map<String, Object> joinInfo(@PathVariable String slug) {
        Business b = business(slug);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("businessName", b.getName());
        out.put("services", frontDesk.publicServices(b.getId()));
        return out;
    }

    @Data
    public static class JoinBody {
        private String name;
        private String phone;
        private Long serviceId;
    }

    @PostMapping("/queue/{slug}/join")
    public Map<String, Object> join(@PathVariable String slug, @RequestBody JoinBody body) {
        Map<String, Object> entry = frontDesk.publicJoin(business(slug).getId(), body.getName(), body.getPhone(), body.getServiceId());
        return Map.of("token", entry.get("public_token"), "ticket", entry.get("ticket_number"));
    }

    @GetMapping("/queue-ticket/{token}")
    public Map<String, Object> ticket(@PathVariable String token) {
        return frontDesk.publicTicket(token);
    }

    @PostMapping("/queue-ticket/{token}/leave")
    public ResponseEntity<?> leave(@PathVariable String token) {
        frontDesk.publicLeave(token);
        return ResponseEntity.ok(Map.of("ok", true));
    }

    @GetMapping("/attendance/{token}")
    public Map<String, Object> attendanceInfo(@PathVariable String token) {
        return attendance.summaryByToken(token);
    }

    @PostMapping("/attendance/{token}/{answer}")
    public Map<String, Object> attendanceReply(@PathVariable String token, @PathVariable String answer) {
        return attendance.replyByToken(token, FrontDeskController.yes(answer));
    }
}
