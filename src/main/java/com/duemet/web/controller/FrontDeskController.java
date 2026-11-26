package com.duemet.web.controller;

import com.duemet.frontdesk.AttendanceService;
import com.duemet.frontdesk.ChecklistService;
import com.duemet.frontdesk.FrontDeskService;
import com.duemet.frontdesk.OpsSupport;
import com.duemet.frontdesk.PayrollService;
import com.duemet.frontdesk.RotaService;
import com.duemet.frontdesk.TimeClockService;
import com.duemet.identity.repository.UserRepository;
import com.duemet.identity.security.CustomUserDetails;
import com.duemet.organization.model.Business;
import com.duemet.organization.services.TenancyService;
import lombok.Data;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Front desk (today's board, walk-ins, check-in) and team operations (rota, leave, swaps, attendance, pay,
 * targets, checklists). Anyone working at the business may run the desk and manage their own shifts;
 * owner-only actions are checked with {@link #requireOwner}.
 */
@RestController
@PreAuthorize("isAuthenticated()")
public class FrontDeskController {

    private final FrontDeskService frontDesk;
    private final AttendanceService attendance;
    private final RotaService rota;
    private final TimeClockService timeClock;
    private final PayrollService payroll;
    private final ChecklistService checklists;
    private final OpsSupport ops;
    private final TenancyService tenancyService;
    private final UserRepository userRepository;

    public FrontDeskController(FrontDeskService frontDesk, AttendanceService attendance, RotaService rota,
                               TimeClockService timeClock, PayrollService payroll, ChecklistService checklists,
                               OpsSupport ops, TenancyService tenancyService, UserRepository userRepository) {
        this.frontDesk = frontDesk;
        this.attendance = attendance;
        this.rota = rota;
        this.timeClock = timeClock;
        this.payroll = payroll;
        this.checklists = checklists;
        this.ops = ops;
        this.tenancyService = tenancyService;
        this.userRepository = userRepository;
    }

    // ------------------------------------------------------------------ who is asking

    private record Ctx(Long businessId, Long userId, boolean owner, Long staffId) {
    }

    private Ctx ctx(CustomUserDetails user) {
        Business business = tenancyService.findBusinessForUser(userRepository.findById(user.getId()).orElseThrow())
                .orElseThrow(() -> new SecurityException("No business is linked to this account."));
        boolean owner = ops.isOwner(user.getId(), business.getId());
        Map<String, Object> staff = ops.staffForUser(user.getId());
        Long staffId = staff != null && business.getId().equals(((Number) staff.get("business_id")).longValue())
                ? ((Number) staff.get("id")).longValue() : null;
        return new Ctx(business.getId(), user.getId(), owner, staffId);
    }

    private static void requireOwner(Ctx c) {
        if (!c.owner()) throw new SecurityException("Only the business owner can do this.");
    }

    private static Long requireStaffProfile(Ctx c) {
        if (c.staffId() == null) throw new IllegalStateException("Your login isn't linked to a staff profile.");
        return c.staffId();
    }

    /** Staff act on themselves; the owner may act on anyone. */
    private static Long subject(Ctx c, Long requested) {
        if (requested == null || requested.equals(c.staffId())) return requireStaffProfile(c);
        requireOwner(c);
        return requested;
    }

    private static LocalDate date(String s) {
        return s == null || s.isBlank() ? null : LocalDate.parse(s.trim());
    }

    @GetMapping("/api/front-desk/me")
    @PreAuthorize("isAuthenticated()")
    public Map<String, Object> me(@AuthenticationPrincipal CustomUserDetails user) {
        Ctx c = ctx(user);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("businessId", c.businessId());
        out.put("owner", c.owner());
        out.put("staffId", c.staffId());
        out.put("clock", c.staffId() == null ? null : timeClock.status(c.businessId(), c.staffId()));
        out.put("staff", ops.jdbc().jdbc().queryForList("""
                SELECT s.id, s.display_name AS name, s.branch_id FROM staff s JOIN branches br ON br.id = s.branch_id
                WHERE br.business_id = :b AND s.deleted_at IS NULL AND COALESCE(s.is_active, TRUE)
                ORDER BY s.sort_order NULLS LAST, s.display_name
                """, Map.of("b", c.businessId())));
        out.put("branches", ops.branches(c.businessId()));
        return out;
    }

    // ------------------------------------------------------------------ board & visits

    @GetMapping("/api/front-desk/board")
    @PreAuthorize("isAuthenticated()")
    public Map<String, Object> board(@RequestParam(required = false) Long branchId, @RequestParam(required = false) String date,
                                     @AuthenticationPrincipal CustomUserDetails user) {
        return frontDesk.board(ctx(user).businessId(), branchId, date(date));
    }

    @Data
    public static class VisitAction {
        private Long staffId;
        private BigDecimal tip;
        private String code;
    }

    @PostMapping("/api/front-desk/visits/{id}/{action}")
    @PreAuthorize("isAuthenticated()")
    public ResponseEntity<?> visitAction(@PathVariable Long id, @PathVariable String action,
                                         @RequestBody(required = false) VisitAction body,
                                         @AuthenticationPrincipal CustomUserDetails user) {
        Ctx c = ctx(user);
        VisitAction b = body == null ? new VisitAction() : body;
        switch (action) {
            case "check-in" -> frontDesk.checkIn(c.businessId(), id, c.userId());
            case "undo-check-in" -> frontDesk.undoCheckIn(c.businessId(), id);
            case "start" -> frontDesk.start(c.businessId(), id, c.userId());
            case "complete" -> frontDesk.complete(c.businessId(), id, b.getTip(), c.userId());
            case "tip" -> frontDesk.recordTip(c.businessId(), id, b.getTip(), c.userId());
            case "no-show" -> frontDesk.noShow(c.businessId(), id, c.userId());
            case "reassign" -> frontDesk.reassign(c.businessId(), id, b.getStaffId(), c.userId());
            default -> throw new IllegalArgumentException("Unknown action.");
        }
        return ResponseEntity.ok(Map.of("ok", true));
    }

    @PostMapping("/api/front-desk/check-in-code")
    @PreAuthorize("isAuthenticated()")
    public Map<String, Object> checkInByCode(@RequestBody VisitAction body, @AuthenticationPrincipal CustomUserDetails user) {
        Ctx c = ctx(user);
        return frontDesk.checkInByCode(c.businessId(), body.getCode(), c.userId());
    }

    // ------------------------------------------------------------------ walk-ins

    @Data
    public static class WalkInBody {
        private String name;
        private String phone;
        private Long serviceId;
        private Long staffId;
        private Long branchId;
        private String note;
        private Boolean anyStaff;
        /** Seat straight away instead of adding to the queue. */
        private Boolean seatNow;
    }

    @GetMapping("/api/front-desk/walk-ins/suggest")
    @PreAuthorize("isAuthenticated()")
    public Map<String, Object> suggest(@RequestParam(required = false) Long serviceId, @RequestParam(required = false) Long staffId,
                                       @RequestParam(required = false) Long branchId,
                                       @AuthenticationPrincipal CustomUserDetails user) {
        return frontDesk.suggest(ctx(user).businessId(), branchId, serviceId, staffId);
    }

    @PostMapping("/api/front-desk/walk-ins")
    @PreAuthorize("isAuthenticated()")
    public Map<String, Object> addWalkIn(@RequestBody WalkInBody body, @AuthenticationPrincipal CustomUserDetails user) {
        Ctx c = ctx(user);
        Map<String, Object> entry = frontDesk.addWalkIn(c.businessId(), body.getBranchId(), body.getName(), body.getPhone(),
                body.getServiceId(), body.getStaffId(), body.getNote(), "DESK");
        if (Boolean.TRUE.equals(body.getSeatNow())) {
            Map<String, Object> out = new LinkedHashMap<>(entry);
            out.putAll(frontDesk.seatWalkIn(c.businessId(), ((Number) entry.get("id")).longValue(), body.getStaffId(),
                    body.getServiceId(), c.userId()));
            return out;
        }
        return entry;
    }

    @PostMapping("/api/front-desk/walk-ins/{id}/seat")
    @PreAuthorize("isAuthenticated()")
    public Map<String, Object> seat(@PathVariable Long id, @RequestBody(required = false) WalkInBody body,
                                    @AuthenticationPrincipal CustomUserDetails user) {
        Ctx c = ctx(user);
        WalkInBody b = body == null ? new WalkInBody() : body;
        return frontDesk.seatWalkIn(c.businessId(), id, b.getStaffId(), b.getServiceId(), c.userId());
    }

    @PutMapping("/api/front-desk/walk-ins/{id}")
    @PreAuthorize("isAuthenticated()")
    public ResponseEntity<?> updateWalkIn(@PathVariable Long id, @RequestBody WalkInBody body,
                                          @AuthenticationPrincipal CustomUserDetails user) {
        frontDesk.updateWalkIn(ctx(user).businessId(), id, body.getServiceId(), body.getStaffId(),
                Boolean.TRUE.equals(body.getAnyStaff()));
        return ResponseEntity.ok(Map.of("ok", true));
    }

    @PostMapping("/api/front-desk/walk-ins/{id}/left")
    @PreAuthorize("isAuthenticated()")
    public ResponseEntity<?> walkInLeft(@PathVariable Long id, @AuthenticationPrincipal CustomUserDetails user) {
        frontDesk.walkInLeft(ctx(user).businessId(), id);
        return ResponseEntity.ok(Map.of("ok", true));
    }

    // ------------------------------------------------------------------ alerts & settings

    @Data
    public static class NoteBody {
        private String note;
    }

    @GetMapping("/api/front-desk/customers/{customerId}/alerts")
    @PreAuthorize("isAuthenticated()")
    public List<Map<String, Object>> alerts(@PathVariable Long customerId, @AuthenticationPrincipal CustomUserDetails user) {
        return frontDesk.alerts(ctx(user).businessId(), customerId);
    }

    @PostMapping("/api/front-desk/customers/{customerId}/alerts")
    @PreAuthorize("isAuthenticated()")
    public List<Map<String, Object>> addAlert(@PathVariable Long customerId, @RequestBody NoteBody body,
                                              @AuthenticationPrincipal CustomUserDetails user) {
        Ctx c = ctx(user);
        frontDesk.addAlert(c.businessId(), customerId, body.getNote(), c.userId());
        return frontDesk.alerts(c.businessId(), customerId);
    }

    @DeleteMapping("/api/front-desk/alerts/{noteId}")
    @PreAuthorize("isAuthenticated()")
    public ResponseEntity<?> removeAlert(@PathVariable Long noteId, @AuthenticationPrincipal CustomUserDetails user) {
        frontDesk.removeAlert(ctx(user).businessId(), noteId);
        return ResponseEntity.noContent().build();
    }

    @Data
    public static class SettingsBody {
        private int lateGraceMinutes = 15;
        private boolean autoNoShow;
        private boolean reminder24h = true;
        private boolean reminder2h = true;
        private boolean askConfirmation = true;
        private boolean selfJoinQueue = true;
        private int lateClockInMinutes = 10;
    }

    @PutMapping("/api/front-desk/settings")
    @PreAuthorize("isAuthenticated()")
    public Map<String, Object> saveSettings(@RequestBody SettingsBody b, @AuthenticationPrincipal CustomUserDetails user) {
        Ctx c = ctx(user);
        requireOwner(c);
        frontDesk.saveSettings(c.businessId(), new OpsSupport.Settings(b.getLateGraceMinutes(), b.isAutoNoShow(),
                b.isReminder24h(), b.isReminder2h(), b.isAskConfirmation(), b.isSelfJoinQueue(), b.getLateClockInMinutes()));
        return ops.settings(c.businessId()).toMap();
    }

    // ------------------------------------------------------------------ customer reply to a reminder

    @PostMapping("/api/customer/bookings/{id}/attendance/{answer}")
    @PreAuthorize("isAuthenticated()")
    public Map<String, Object> customerReply(@PathVariable Long id, @PathVariable String answer,
                                             @AuthenticationPrincipal CustomUserDetails user) {
        return attendance.replyAsCustomer(id, user.getId(), yes(answer));
    }

    @GetMapping("/api/customer/bookings/{id}/attendance")
    @PreAuthorize("isAuthenticated()")
    public Map<String, Object> customerAttendance(@PathVariable Long id, @AuthenticationPrincipal CustomUserDetails user) {
        return attendance.summaryForCustomer(id, user.getId());
    }

    static boolean yes(String answer) {
        return switch (answer == null ? "" : answer.toLowerCase()) {
            case "yes", "confirm" -> true;
            case "no", "decline" -> false;
            default -> throw new IllegalArgumentException("Answer yes or no.");
        };
    }

    // ------------------------------------------------------------------ rota

    @GetMapping("/api/staff-ops/rota")
    @PreAuthorize("isAuthenticated()")
    public Map<String, Object> rota(@RequestParam(required = false) String week, @RequestParam(required = false) Long branchId,
                                    @AuthenticationPrincipal CustomUserDetails user) {
        Ctx c = ctx(user);
        LocalDate day = date(week) == null ? ops.now(c.businessId(), null).toLocalDate() : date(week);
        // Staff see only their own row.
        return rota.week(c.businessId(), day, branchId, c.owner() ? null : requireStaffProfile(c));
    }

    @Data
    public static class ShiftBody {
        private Long staffId;
        private String date;
        private String start;
        private String end;
        private boolean off;
        private String note;
    }

    @PutMapping("/api/staff-ops/rota/shift")
    @PreAuthorize("isAuthenticated()")
    public Map<String, Object> setShift(@RequestBody ShiftBody b, @AuthenticationPrincipal CustomUserDetails user) {
        Ctx c = ctx(user);
        requireOwner(c);
        return rota.setShift(c.businessId(), b.getStaffId(), date(b.getDate()),
                b.getStart() == null || b.getStart().isBlank() ? null : LocalTime.parse(b.getStart()),
                b.getEnd() == null || b.getEnd().isBlank() ? null : LocalTime.parse(b.getEnd()), b.isOff(), b.getNote(), c.userId());
    }

    @DeleteMapping("/api/staff-ops/rota/shift")
    @PreAuthorize("isAuthenticated()")
    public ResponseEntity<?> clearShift(@RequestParam Long staffId, @RequestParam String date,
                                        @AuthenticationPrincipal CustomUserDetails user) {
        Ctx c = ctx(user);
        requireOwner(c);
        rota.clearShift(c.businessId(), staffId, date(date));
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/api/staff-ops/rota/copy-previous")
    @PreAuthorize("isAuthenticated()")
    public Map<String, Object> copyPrevious(@RequestParam String week, @AuthenticationPrincipal CustomUserDetails user) {
        Ctx c = ctx(user);
        requireOwner(c);
        return Map.of("copied", rota.copyPreviousWeek(c.businessId(), date(week), c.userId()));
    }

    // ------------------------------------------------------------------ leave

    @GetMapping("/api/staff-ops/leave")
    @PreAuthorize("isAuthenticated()")
    public List<Map<String, Object>> leave(@RequestParam(required = false) String status,
                                           @AuthenticationPrincipal CustomUserDetails user) {
        Ctx c = ctx(user);
        return rota.leave(c.businessId(), c.owner() ? null : requireStaffProfile(c),
                status == null || status.isBlank() ? null : status.toUpperCase());
    }

    @Data
    public static class LeaveBody {
        private Long staffId;
        private String from;
        private String to;
        private String kind;
        private String reason;
        private String note;
    }

    @PostMapping("/api/staff-ops/leave")
    @PreAuthorize("isAuthenticated()")
    public Map<String, Object> requestLeave(@RequestBody LeaveBody b, @AuthenticationPrincipal CustomUserDetails user) {
        Ctx c = ctx(user);
        Long staffId = subject(c, b.getStaffId());
        // An owner adding leave for a team member approves it in the same step.
        boolean approveNow = c.owner();
        return Map.of("id", rota.requestLeave(c.businessId(), staffId, date(b.getFrom()), date(b.getTo()), b.getKind(),
                b.getReason(), c.userId(), approveNow));
    }

    @PostMapping("/api/staff-ops/leave/{id}/{decision}")
    @PreAuthorize("isAuthenticated()")
    public Map<String, Object> decideLeave(@PathVariable Long id, @PathVariable String decision,
                                           @RequestBody(required = false) LeaveBody b,
                                           @AuthenticationPrincipal CustomUserDetails user) {
        Ctx c = ctx(user);
        if ("cancel".equals(decision)) {
            rota.cancelLeave(c.businessId(), id, c.owner() ? null : requireStaffProfile(c));
            return Map.of("status", "CANCELLED");
        }
        requireOwner(c);
        return rota.decideLeave(c.businessId(), id, "approve".equals(decision), b == null ? null : b.getNote(), c.userId());
    }

    // ------------------------------------------------------------------ swaps

    @GetMapping("/api/staff-ops/swaps")
    @PreAuthorize("isAuthenticated()")
    public List<Map<String, Object>> swaps(@AuthenticationPrincipal CustomUserDetails user) {
        Ctx c = ctx(user);
        return rota.swaps(c.businessId(), c.owner() ? null : requireStaffProfile(c));
    }

    @Data
    public static class SwapBody {
        private Long toStaffId;
        private String date;
        private String note;
    }

    @PostMapping("/api/staff-ops/swaps")
    @PreAuthorize("isAuthenticated()")
    public Map<String, Object> requestSwap(@RequestBody SwapBody b, @AuthenticationPrincipal CustomUserDetails user) {
        Ctx c = ctx(user);
        return Map.of("id", rota.requestSwap(c.businessId(), requireStaffProfile(c), b.getToStaffId(), date(b.getDate()), b.getNote()));
    }

    @PostMapping("/api/staff-ops/swaps/{id}/{decision}")
    @PreAuthorize("isAuthenticated()")
    public Map<String, Object> swapDecision(@PathVariable Long id, @PathVariable String decision,
                                            @AuthenticationPrincipal CustomUserDetails user) {
        Ctx c = ctx(user);
        switch (decision) {
            case "accept", "decline" -> {
                rota.answerSwap(c.businessId(), id, requireStaffProfile(c), "accept".equals(decision));
                return Map.of("ok", true);
            }
            case "cancel" -> {
                rota.cancelSwap(c.businessId(), id, requireStaffProfile(c));
                return Map.of("ok", true);
            }
            case "approve", "reject" -> {
                requireOwner(c);
                return rota.decideSwap(c.businessId(), id, "approve".equals(decision), c.userId());
            }
            default -> throw new IllegalArgumentException("Unknown decision.");
        }
    }

    // ------------------------------------------------------------------ attendance

    @Data
    public static class ClockBody {
        private Long staffId;
        private Integer breakMinutes;
        private String in;
        private String out;
        private String note;
    }

    @PostMapping("/api/staff-ops/clock/{direction}")
    @PreAuthorize("isAuthenticated()")
    public Map<String, Object> clock(@PathVariable String direction, @RequestBody(required = false) ClockBody body,
                                     @AuthenticationPrincipal CustomUserDetails user) {
        Ctx c = ctx(user);
        ClockBody b = body == null ? new ClockBody() : body;
        Long staffId = subject(c, b.getStaffId());
        return switch (direction) {
            case "in" -> timeClock.clockIn(c.businessId(), staffId, c.userId());
            case "out" -> timeClock.clockOut(c.businessId(), staffId, b.getBreakMinutes(), c.userId());
            default -> throw new IllegalArgumentException("Use in or out.");
        };
    }

    @GetMapping("/api/staff-ops/attendance")
    @PreAuthorize("isAuthenticated()")
    public Map<String, Object> attendanceReport(@RequestParam String from, @RequestParam String to,
                                                @AuthenticationPrincipal CustomUserDetails user) {
        Ctx c = ctx(user);
        return timeClock.report(c.businessId(), date(from), date(to), c.owner() ? null : requireStaffProfile(c));
    }

    @PutMapping("/api/staff-ops/attendance/{id}")
    @PreAuthorize("isAuthenticated()")
    public ResponseEntity<?> editAttendance(@PathVariable Long id, @RequestBody ClockBody b,
                                            @AuthenticationPrincipal CustomUserDetails user) {
        Ctx c = ctx(user);
        requireOwner(c);
        timeClock.edit(c.businessId(), id, b.getIn() == null ? null : LocalDateTime.parse(b.getIn()),
                b.getOut() == null || b.getOut().isBlank() ? null : LocalDateTime.parse(b.getOut()), b.getBreakMinutes(), b.getNote());
        return ResponseEntity.ok(Map.of("ok", true));
    }

    @DeleteMapping("/api/staff-ops/attendance/{id}")
    @PreAuthorize("isAuthenticated()")
    public ResponseEntity<?> deleteAttendance(@PathVariable Long id, @AuthenticationPrincipal CustomUserDetails user) {
        Ctx c = ctx(user);
        requireOwner(c);
        timeClock.delete(c.businessId(), id);
        return ResponseEntity.noContent().build();
    }

    // ------------------------------------------------------------------ pay & targets (owner)

    @GetMapping("/api/staff-ops/pay")
    @PreAuthorize("isAuthenticated()")
    public Map<String, Object> pay(@RequestParam String from, @RequestParam String to,
                                   @AuthenticationPrincipal CustomUserDetails user) {
        Ctx c = ctx(user);
        requireOwner(c);
        Map<String, Object> out = new LinkedHashMap<>(payroll.summary(c.businessId(), date(from), date(to)));
        out.put("rules", payroll.rules(c.businessId()));
        return out;
    }

    @GetMapping("/api/staff-ops/pay/export")
    @PreAuthorize("isAuthenticated()")
    public ResponseEntity<byte[]> payExport(@RequestParam String from, @RequestParam String to,
                                            @AuthenticationPrincipal CustomUserDetails user) {
        Ctx c = ctx(user);
        requireOwner(c);
        byte[] file = payroll.exportXlsx(c.businessId(), date(from), date(to));
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"duemet-staff-pay-" + from + "-to-" + to + ".xlsx\"")
                .contentType(MediaType.parseMediaType("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"))
                .body(file);
    }

    @Data
    public static class RuleBody {
        private Long staffId;
        private Long serviceId;
        private BigDecimal percent;
    }

    @PutMapping("/api/staff-ops/commission")
    @PreAuthorize("isAuthenticated()")
    public List<Map<String, Object>> setRule(@RequestBody RuleBody b, @AuthenticationPrincipal CustomUserDetails user) {
        Ctx c = ctx(user);
        requireOwner(c);
        payroll.setRule(c.businessId(), b.getStaffId(), b.getServiceId(), b.getPercent());
        return payroll.rules(c.businessId());
    }

    @DeleteMapping("/api/staff-ops/commission/{id}")
    @PreAuthorize("isAuthenticated()")
    public List<Map<String, Object>> deleteRule(@PathVariable Long id, @AuthenticationPrincipal CustomUserDetails user) {
        Ctx c = ctx(user);
        requireOwner(c);
        payroll.deleteRule(c.businessId(), id);
        return payroll.rules(c.businessId());
    }

    @GetMapping("/api/staff-ops/targets")
    @PreAuthorize("isAuthenticated()")
    public Map<String, Object> targets(@RequestParam(required = false) String month,
                                       @AuthenticationPrincipal CustomUserDetails user) {
        Ctx c = ctx(user);
        requireOwner(c);
        LocalDate m = month == null || month.isBlank() ? ops.now(c.businessId(), null).toLocalDate()
                : LocalDate.parse(month.length() == 7 ? month + "-01" : month);
        return payroll.targets(c.businessId(), m);
    }

    @Data
    public static class TargetBody {
        private Long staffId;
        private String month;
        private BigDecimal revenueTarget;
        private Integer bookingsTarget;
    }

    @PutMapping("/api/staff-ops/targets")
    @PreAuthorize("isAuthenticated()")
    public Map<String, Object> setTarget(@RequestBody TargetBody b, @AuthenticationPrincipal CustomUserDetails user) {
        Ctx c = ctx(user);
        requireOwner(c);
        LocalDate m = LocalDate.parse(b.getMonth().length() == 7 ? b.getMonth() + "-01" : b.getMonth());
        payroll.setTarget(c.businessId(), b.getStaffId(), m, b.getRevenueTarget(), b.getBookingsTarget());
        return payroll.targets(c.businessId(), m);
    }

    // ------------------------------------------------------------------ checklists

    @GetMapping("/api/staff-ops/checklists/today")
    @PreAuthorize("isAuthenticated()")
    public Map<String, Object> checklistDay(@RequestParam(required = false) String date,
                                            @AuthenticationPrincipal CustomUserDetails user) {
        Ctx c = ctx(user);
        return checklists.day(c.businessId(), date(date), c.owner() ? null : c.staffId());
    }

    @GetMapping("/api/staff-ops/checklists")
    @PreAuthorize("isAuthenticated()")
    public List<Map<String, Object>> checklistTemplates(@AuthenticationPrincipal CustomUserDetails user) {
        Ctx c = ctx(user);
        requireOwner(c);
        return checklists.templates(c.businessId());
    }

    @Data
    public static class ChecklistBody {
        private String name;
        private String kind;
        private Long branchId;
        private Long assigneeStaffId;
        private List<String> items;
        private Boolean active;
    }

    @PostMapping("/api/staff-ops/checklists")
    @PreAuthorize("isAuthenticated()")
    public Map<String, Object> createChecklist(@RequestBody ChecklistBody b, @AuthenticationPrincipal CustomUserDetails user) {
        Ctx c = ctx(user);
        requireOwner(c);
        return Map.of("id", checklists.save(c.businessId(), null, b.getName(), b.getKind(), b.getBranchId(),
                b.getAssigneeStaffId(), b.getItems()));
    }

    @PutMapping("/api/staff-ops/checklists/{id}")
    @PreAuthorize("isAuthenticated()")
    public Map<String, Object> updateChecklist(@PathVariable Long id, @RequestBody ChecklistBody b,
                                               @AuthenticationPrincipal CustomUserDetails user) {
        Ctx c = ctx(user);
        requireOwner(c);
        if (b.getItems() == null && b.getActive() != null) {
            checklists.setActive(c.businessId(), id, b.getActive());
        } else {
            checklists.save(c.businessId(), id, b.getName(), b.getKind(), b.getBranchId(), b.getAssigneeStaffId(), b.getItems());
            if (b.getActive() != null) checklists.setActive(c.businessId(), id, b.getActive());
        }
        return Map.of("id", id);
    }

    @DeleteMapping("/api/staff-ops/checklists/{id}")
    @PreAuthorize("isAuthenticated()")
    public ResponseEntity<?> deleteChecklist(@PathVariable Long id, @AuthenticationPrincipal CustomUserDetails user) {
        Ctx c = ctx(user);
        requireOwner(c);
        checklists.delete(c.businessId(), id);
        return ResponseEntity.noContent().build();
    }

    @PutMapping("/api/staff-ops/checklists/items/{itemId}")
    @PreAuthorize("isAuthenticated()")
    public ResponseEntity<?> tick(@PathVariable Long itemId, @RequestParam boolean done, @RequestParam(required = false) String date,
                                  @AuthenticationPrincipal CustomUserDetails user) {
        Ctx c = ctx(user);
        checklists.tick(c.businessId(), itemId, date(date), done, c.userId());
        return ResponseEntity.ok(Map.of("ok", true));
    }
}
