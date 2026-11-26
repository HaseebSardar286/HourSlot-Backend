package com.duemet.frontdesk;

import com.duemet.availability.services.ScheduleService;
import com.duemet.organization.model.Branch;
import com.duemet.organization.model.Staff;
import com.duemet.organization.repository.BranchRepository;
import com.duemet.organization.repository.StaffRepository;
import com.duemet.shared.jdbc.JdbcSupport;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Weekly rota (weekly hours + one-day changes), leave requests and shift swaps. */
@Service
public class RotaService {

    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("EEE d MMM", Locale.ENGLISH);
    private static final List<String> LEAVE_KINDS = List.of("LEAVE", "SICK", "PERSONAL", "OTHER");

    private final OpsSupport ops;
    private final JdbcSupport jdbc;
    private final ScheduleService scheduleService;
    private final StaffRepository staffRepository;
    private final BranchRepository branchRepository;

    public RotaService(OpsSupport ops, ScheduleService scheduleService, StaffRepository staffRepository,
                       BranchRepository branchRepository) {
        this.ops = ops;
        this.jdbc = ops.jdbc();
        this.scheduleService = scheduleService;
        this.staffRepository = staffRepository;
        this.branchRepository = branchRepository;
    }

    // ------------------------------------------------------------------ rota

    /** Seven days from the Monday of {@code anyDay}; one row per staff member. {@code onlyStaffId} limits to one person. */
    public Map<String, Object> week(Long businessId, LocalDate anyDay, Long branchId, Long onlyStaffId) {
        LocalDate monday = anyDay.with(DayOfWeek.MONDAY);
        LocalDate sunday = monday.plusDays(6);
        var p = jdbc.params().addValue("b", businessId).addValue("br", branchId).addValue("only", onlyStaffId);
        List<Map<String, Object>> staffRows = jdbc.jdbc().queryForList("""
                SELECT s.id, s.display_name, s.designation, s.branch_id, br.name AS branch_name
                FROM staff s JOIN branches br ON br.id = s.branch_id
                WHERE br.business_id = :b AND s.deleted_at IS NULL AND br.deleted_at IS NULL AND COALESCE(s.is_active, TRUE)
                  AND (CAST(:br AS BIGINT) IS NULL OR s.branch_id = :br)
                  AND (CAST(:only AS BIGINT) IS NULL OR s.id = :only)
                ORDER BY br.sort_order, s.sort_order NULLS LAST, s.display_name
                """, p);
        List<Long> ids = staffRows.stream().map(r -> ((Number) r.get("id")).longValue()).toList();
        Map<String, Map<String, Object>> shifts = new HashMap<>();
        Map<String, Long> bookingCounts = new HashMap<>();
        List<Map<String, Object>> leave = List.of();
        if (!ids.isEmpty()) {
            var range = jdbc.params().addValue("ids", ids).addValue("from", monday).addValue("to", sunday)
                    .addValue("f", Timestamp.valueOf(monday.atStartOfDay()))
                    .addValue("t", Timestamp.valueOf(sunday.plusDays(1).atStartOfDay()));
            for (Map<String, Object> s : jdbc.jdbc().queryForList("""
                    SELECT staff_id, shift_date, start_time, end_time, is_off, note FROM staff_shifts
                    WHERE staff_id IN (:ids) AND shift_date BETWEEN :from AND :to
                    """, range)) {
                shifts.put(s.get("staff_id") + ":" + s.get("shift_date"), s);
            }
            for (Map<String, Object> c : jdbc.jdbc().queryForList("""
                    SELECT i.staff_id, CAST(b.booking_time AS DATE) AS d, COUNT(DISTINCT b.id) AS n
                    FROM booking_items i JOIN bookings b ON b.id = i.booking_id
                    WHERE i.staff_id IN (:ids) AND b.deleted_at IS NULL
                      AND b.status IN ('PENDING','CONFIRMED','IN_PROGRESS','COMPLETED')
                      AND b.booking_time >= :f AND b.booking_time < :t
                    GROUP BY 1, 2
                    """, range)) {
                bookingCounts.put(c.get("staff_id") + ":" + c.get("d"), ((Number) c.get("n")).longValue());
            }
            leave = jdbc.jdbc().queryForList("""
                    SELECT id, staff_id, start_at, end_at, kind, status, reason FROM staff_time_off
                    WHERE staff_id IN (:ids) AND status IN ('APPROVED','PENDING') AND start_at < :t AND end_at > :f
                    """, range);
        }
        List<Map<String, Object>> rows = new ArrayList<>();
        Map<Long, Branch> branches = new HashMap<>();
        for (Map<String, Object> sr : staffRows) {
            long staffId = ((Number) sr.get("id")).longValue();
            Staff staff = staffRepository.findById(staffId).orElse(null);
            Branch branch = branches.computeIfAbsent(((Number) sr.get("branch_id")).longValue(),
                    k -> branchRepository.findById(k).orElse(null));
            List<Map<String, Object>> cells = new ArrayList<>();
            int plannedMinutes = 0;
            for (int i = 0; i < 7; i++) {
                LocalDate d = monday.plusDays(i);
                Map<String, Object> cell = new LinkedHashMap<>();
                cell.put("date", d.toString());
                Map<String, Object> shift = shifts.get(staffId + ":" + d);
                var hours = staff == null || branch == null ? null
                        : scheduleService.resolveDayHours(branch, staff, d).orElse(null);
                boolean closed = hours == null || hours.isClosed() || hours.getIntervals() == null || hours.getIntervals().isEmpty();
                cell.put("source", shift != null ? "CHANGED" : (hours != null && "STAFF".equals(hours.getSource()) ? "STAFF" : "BRANCH"));
                cell.put("off", closed);
                if (!closed) {
                    List<String> parts = new ArrayList<>();
                    for (var w : hours.getIntervals()) {
                        parts.add(w.getStartTime() + "-" + w.getEndTime());
                        plannedMinutes += (int) java.time.Duration.between(w.getStartTime(), w.getEndTime()).toMinutes();
                    }
                    cell.put("start", hours.getIntervals().get(0).getStartTime().toString());
                    cell.put("end", hours.getIntervals().get(hours.getIntervals().size() - 1).getEndTime().toString());
                    cell.put("intervals", parts);
                }
                if (shift != null) cell.put("note", shift.get("note"));
                for (Map<String, Object> l : leave) {
                    if (((Number) l.get("staff_id")).longValue() != staffId) continue;
                    LocalDate ls = ((Timestamp) l.get("start_at")).toLocalDateTime().toLocalDate();
                    LocalDate le = ((Timestamp) l.get("end_at")).toLocalDateTime().minusSeconds(1).toLocalDate();
                    if (!d.isBefore(ls) && !d.isAfter(le)) {
                        cell.put("leave", Map.of("id", l.get("id"), "kind", l.get("kind"), "status", l.get("status")));
                    }
                }
                cell.put("bookings", bookingCounts.getOrDefault(staffId + ":" + d, 0L));
                cells.add(cell);
            }
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("staffId", staffId);
            row.put("name", sr.get("display_name"));
            row.put("designation", sr.get("designation"));
            row.put("branchName", sr.get("branch_name"));
            row.put("plannedHours", Math.round(plannedMinutes / 6.0) / 10.0);
            row.put("days", cells);
            rows.add(row);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("weekStart", monday.toString());
        out.put("branches", ops.branches(businessId));
        out.put("staff", rows);
        return out;
    }

    /** Change one person's hours for one day (or mark the day off). Returns bookings that now fall outside. */
    @Transactional
    public Map<String, Object> setShift(Long businessId, Long staffId, LocalDate date, LocalTime start, LocalTime end,
                                        boolean off, String note, Long actorId) {
        ops.requireStaff(businessId, staffId);
        if (!off && (start == null || end == null || !end.isAfter(start))) {
            throw new IllegalArgumentException("The shift must end after it starts.");
        }
        jdbc.update("""
                INSERT INTO staff_shifts (staff_id, shift_date, start_time, end_time, is_off, note, created_by)
                VALUES (:s, :d, :st, :en, :off, :note, :u)
                ON CONFLICT (staff_id, shift_date) DO UPDATE SET start_time = EXCLUDED.start_time,
                    end_time = EXCLUDED.end_time, is_off = EXCLUDED.is_off, note = EXCLUDED.note,
                    created_by = EXCLUDED.created_by, created_at = NOW()
                """, jdbc.params().addValue("s", staffId).addValue("d", date)
                .addValue("st", off ? null : java.sql.Time.valueOf(start)).addValue("en", off ? null : java.sql.Time.valueOf(end))
                .addValue("off", off).addValue("note", blankToNull(note)).addValue("u", actorId));
        ops.notifyStaff(staffId, "ROTA_CHANGED", "Your shift changed",
                date.format(DAY) + ": " + (off ? "day off" : start + " – " + end) + (note == null || note.isBlank() ? "" : " (" + note.trim() + ")"), null);
        return Map.of("affected", bookingsOutside(staffId, date, off ? null : start, off ? null : end));
    }

    public void clearShift(Long businessId, Long staffId, LocalDate date) {
        ops.requireStaff(businessId, staffId);
        jdbc.update("DELETE FROM staff_shifts WHERE staff_id = :s AND shift_date = :d",
                jdbc.params().addValue("s", staffId).addValue("d", date));
    }

    /** Copy every one-day change from the previous week onto this week. */
    @Transactional
    public int copyPreviousWeek(Long businessId, LocalDate anyDay, Long actorId) {
        LocalDate monday = anyDay.with(DayOfWeek.MONDAY);
        return jdbc.update("""
                INSERT INTO staff_shifts (staff_id, shift_date, start_time, end_time, is_off, note, created_by)
                SELECT sh.staff_id, sh.shift_date + 7, sh.start_time, sh.end_time, sh.is_off, sh.note, :u
                FROM staff_shifts sh JOIN staff s ON s.id = sh.staff_id JOIN branches br ON br.id = s.branch_id
                WHERE br.business_id = :b AND sh.shift_date BETWEEN :from AND :to
                ON CONFLICT (staff_id, shift_date) DO NOTHING
                """, jdbc.params().addValue("b", businessId).addValue("u", actorId)
                .addValue("from", monday.minusDays(7)).addValue("to", monday.minusDays(1)));
    }

    /** Active bookings for this person on this day that the given hours no longer cover (null hours = all of them). */
    List<Map<String, Object>> bookingsOutside(Long staffId, LocalDate date, LocalTime start, LocalTime end) {
        return OpsSupport.local(jdbc.jdbc().queryForList("""
                SELECT b.id, b.public_code, b.booking_time,
                       COALESCE(NULLIF(TRIM(CONCAT(u.first_name, ' ', u.last_name)), ''), b.guest_name, 'Guest') AS customer_name
                FROM booking_items i JOIN bookings b ON b.id = i.booking_id
                LEFT JOIN users u ON u.id = b.customer_user_id
                WHERE i.staff_id = :s AND b.deleted_at IS NULL AND b.status IN ('PENDING','CONFIRMED')
                  AND b.booking_time >= :d AND b.booking_time < :d1
                  AND (CAST(:st AS TIME) IS NULL OR CAST(b.booking_time AS TIME) < CAST(:st AS TIME)
                       OR CAST(b.end_time AS TIME) > CAST(:en AS TIME))
                ORDER BY b.booking_time
                """, jdbc.params().addValue("s", staffId)
                .addValue("d", Timestamp.valueOf(date.atStartOfDay())).addValue("d1", Timestamp.valueOf(date.plusDays(1).atStartOfDay()))
                .addValue("st", start == null ? null : java.sql.Time.valueOf(start))
                .addValue("en", end == null ? null : java.sql.Time.valueOf(end))));
    }

    // ------------------------------------------------------------------ leave

    public List<Map<String, Object>> leave(Long businessId, Long onlyStaffId, String status) {
        return OpsSupport.local(jdbc.jdbc().queryForList("""
                SELECT t.id, t.staff_id, s.display_name AS staff_name, t.start_at, t.end_at, t.kind, t.status, t.reason,
                       t.decision_note, t.created_at, t.decided_at,
                       (SELECT COUNT(DISTINCT b.id) FROM booking_items i JOIN bookings b ON b.id = i.booking_id
                         WHERE i.staff_id = t.staff_id AND b.deleted_at IS NULL AND b.status IN ('PENDING','CONFIRMED')
                           AND b.booking_time >= t.start_at AND b.booking_time < t.end_at) AS clashing_bookings
                FROM staff_time_off t JOIN staff s ON s.id = t.staff_id JOIN branches br ON br.id = s.branch_id
                WHERE br.business_id = :b AND (CAST(:only AS BIGINT) IS NULL OR t.staff_id = :only)
                  AND (CAST(:st AS VARCHAR) IS NULL OR t.status = :st)
                ORDER BY CASE t.status WHEN 'PENDING' THEN 0 ELSE 1 END, t.start_at DESC
                LIMIT 200
                """, jdbc.params().addValue("b", businessId).addValue("only", onlyStaffId).addValue("st", status)));
    }

    /** Staff ask for time off; an owner adding it for someone approves it straight away. */
    @Transactional
    public Long requestLeave(Long businessId, Long staffId, LocalDate from, LocalDate to, String kind, String reason,
                             Long actorId, boolean approveNow) {
        Map<String, Object> staff = ops.requireStaff(businessId, staffId);
        if (from == null || to == null || to.isBefore(from)) throw new IllegalArgumentException("Choose a valid date range.");
        if (java.time.temporal.ChronoUnit.DAYS.between(from, to) > 90) throw new IllegalArgumentException("Leave can be at most 90 days at a time.");
        String k = kind == null ? "LEAVE" : kind.trim().toUpperCase();
        if (!LEAVE_KINDS.contains(k)) throw new IllegalArgumentException("Leave type must be one of " + LEAVE_KINDS + ".");
        if (jdbc.exists("""
                SELECT COUNT(*) FROM staff_time_off WHERE staff_id = :s AND status IN ('PENDING','APPROVED')
                  AND start_at < :t AND end_at > :f
                """, jdbc.params().addValue("s", staffId).addValue("f", Timestamp.valueOf(from.atStartOfDay()))
                .addValue("t", Timestamp.valueOf(to.plusDays(1).atStartOfDay())))) {
            throw new IllegalStateException("There is already leave booked or requested for those dates.");
        }
        Long id = jdbc.insert("""
                INSERT INTO staff_time_off (staff_id, start_at, end_at, reason, status, kind, requested_by_user_id,
                                            decided_by_user_id, decided_at)
                VALUES (:s, :f, :t, :r, :st, :k, :u, :dec, CASE WHEN :approve THEN NOW() END)
                """, jdbc.params().addValue("s", staffId).addValue("f", Timestamp.valueOf(from.atStartOfDay()))
                .addValue("t", Timestamp.valueOf(to.plusDays(1).atStartOfDay())).addValue("r", blankToNull(reason))
                .addValue("st", approveNow ? "APPROVED" : "PENDING").addValue("k", k).addValue("u", actorId)
                .addValue("dec", approveNow ? actorId : null).addValue("approve", approveNow));
        if (!approveNow) {
            ops.notifyOwner(businessId, "LEAVE_REQUESTED", "Time-off request",
                    staff.get("display_name") + " asked for " + k.toLowerCase() + " " + range(from, to) + ".", id);
        }
        return id;
    }

    @Transactional
    public Map<String, Object> decideLeave(Long businessId, Long leaveId, boolean approve, String note, Long actorId) {
        Map<String, Object> row = jdbc.jdbc().queryForList("""
                SELECT t.id, t.staff_id, t.start_at, t.end_at, t.status FROM staff_time_off t
                JOIN staff s ON s.id = t.staff_id JOIN branches br ON br.id = s.branch_id
                WHERE t.id = :id AND br.business_id = :b
                """, Map.of("id", leaveId, "b", businessId)).stream().findFirst()
                .orElseThrow(() -> new IllegalArgumentException("Request not found."));
        if (!"PENDING".equals(row.get("status")) && approve) throw new IllegalStateException("This request was already decided.");
        jdbc.update("""
                UPDATE staff_time_off SET status = :st, decided_by_user_id = :u, decided_at = NOW(), decision_note = :n
                WHERE id = :id
                """, jdbc.params().addValue("st", approve ? "APPROVED" : "REJECTED").addValue("u", actorId)
                .addValue("n", blankToNull(note)).addValue("id", leaveId));
        Long staffId = ((Number) row.get("staff_id")).longValue();
        LocalDate from = ((Timestamp) row.get("start_at")).toLocalDateTime().toLocalDate();
        LocalDate to = ((Timestamp) row.get("end_at")).toLocalDateTime().minusSeconds(1).toLocalDate();
        ops.notifyStaff(staffId, approve ? "LEAVE_APPROVED" : "LEAVE_REJECTED",
                approve ? "Time off approved" : "Time off declined",
                "Your request for " + range(from, to) + " was " + (approve ? "approved" : "declined")
                        + (note == null || note.isBlank() ? "." : ": " + note.trim()), leaveId);
        List<Map<String, Object>> clashes = approve ? jdbc.jdbc().queryForList("""
                SELECT b.id, b.public_code, b.booking_time,
                       COALESCE(NULLIF(TRIM(CONCAT(u.first_name, ' ', u.last_name)), ''), b.guest_name, 'Guest') AS customer_name
                FROM booking_items i JOIN bookings b ON b.id = i.booking_id LEFT JOIN users u ON u.id = b.customer_user_id
                WHERE i.staff_id = :s AND b.deleted_at IS NULL AND b.status IN ('PENDING','CONFIRMED')
                  AND b.booking_time >= :f AND b.booking_time < :t ORDER BY b.booking_time
                """, jdbc.params().addValue("s", staffId).addValue("f", row.get("start_at")).addValue("t", row.get("end_at")))
                : List.of();
        return Map.of("status", approve ? "APPROVED" : "REJECTED", "affected", OpsSupport.local(clashes));
    }

    public void cancelLeave(Long businessId, Long leaveId, Long onlyStaffId) {
        int n = jdbc.update("""
                UPDATE staff_time_off SET status = 'CANCELLED' WHERE id = :id
                  AND staff_id IN (SELECT s.id FROM staff s JOIN branches br ON br.id = s.branch_id WHERE br.business_id = :b)
                  AND (CAST(:only AS BIGINT) IS NULL OR staff_id = :only) AND status IN ('PENDING','APPROVED')
                """, jdbc.params().addValue("id", leaveId).addValue("b", businessId).addValue("only", onlyStaffId));
        if (n == 0) throw new IllegalStateException("That request can't be cancelled.");
    }

    // ------------------------------------------------------------------ swaps

    public List<Map<String, Object>> swaps(Long businessId, Long involvingStaffId) {
        return OpsSupport.local(jdbc.jdbc().queryForList("""
                SELECT w.id, w.from_staff_id, f.display_name AS from_name, w.to_staff_id, t.display_name AS to_name,
                       w.shift_date, w.note, w.status, w.created_at, w.decided_at
                FROM shift_swap_requests w JOIN staff f ON f.id = w.from_staff_id JOIN staff t ON t.id = w.to_staff_id
                WHERE w.business_id = :b
                  AND (CAST(:s AS BIGINT) IS NULL OR w.from_staff_id = :s OR w.to_staff_id = :s)
                ORDER BY CASE w.status WHEN 'ACCEPTED' THEN 0 WHEN 'PENDING' THEN 1 ELSE 2 END, w.shift_date DESC
                LIMIT 100
                """, jdbc.params().addValue("b", businessId).addValue("s", involvingStaffId)));
    }

    public Long requestSwap(Long businessId, Long fromStaffId, Long toStaffId, LocalDate date, String note) {
        Map<String, Object> from = ops.requireStaff(businessId, fromStaffId);
        ops.requireStaff(businessId, toStaffId);
        if (fromStaffId.equals(toStaffId)) throw new IllegalArgumentException("Choose a colleague.");
        if (date == null || date.isBefore(ops.now(businessId, null).toLocalDate())) throw new IllegalArgumentException("Choose a future date.");
        Long id = jdbc.insert("""
                INSERT INTO shift_swap_requests (business_id, from_staff_id, to_staff_id, shift_date, note)
                VALUES (:b, :f, :t, :d, :n)
                """, jdbc.params().addValue("b", businessId).addValue("f", fromStaffId).addValue("t", toStaffId)
                .addValue("d", date).addValue("n", blankToNull(note)));
        ops.notifyStaff(toStaffId, "SWAP_REQUESTED", "Can you cover a shift?",
                from.get("display_name") + " asked you to cover " + date.format(DAY) + ".", id);
        return id;
    }

    /** Colleague answers. Accepting sends it to the manager. */
    public void answerSwap(Long businessId, Long swapId, Long myStaffId, boolean accept) {
        int n = jdbc.update("""
                UPDATE shift_swap_requests SET status = :st WHERE id = :id AND business_id = :b
                  AND to_staff_id = :me AND status = 'PENDING'
                """, jdbc.params().addValue("st", accept ? "ACCEPTED" : "DECLINED").addValue("id", swapId)
                .addValue("b", businessId).addValue("me", myStaffId));
        if (n == 0) throw new IllegalStateException("This request can't be answered.");
        Map<String, Object> w = jdbc.jdbc().queryForMap("SELECT from_staff_id, shift_date FROM shift_swap_requests WHERE id = :id", Map.of("id", swapId));
        ops.notifyStaff(((Number) w.get("from_staff_id")).longValue(), "SWAP_ANSWERED",
                accept ? "Swap accepted" : "Swap declined",
                "Your swap for " + ((java.sql.Date) w.get("shift_date")).toLocalDate().format(DAY)
                        + (accept ? " was accepted and is waiting for manager approval." : " was declined."), swapId);
        if (accept) ops.notifyOwner(businessId, "SWAP_PENDING", "Shift swap to approve",
                "A shift swap is waiting for your approval.", swapId);
    }

    /**
     * Manager approves: the requester gets the day off, the colleague takes the requester's hours, and the
     * requester's bookings that day move to the colleague when the colleague is free at those times.
     */
    @Transactional
    public Map<String, Object> decideSwap(Long businessId, Long swapId, boolean approve, Long actorId) {
        Map<String, Object> w = jdbc.jdbc().queryForList("""
                SELECT id, from_staff_id, to_staff_id, shift_date, status FROM shift_swap_requests
                WHERE id = :id AND business_id = :b FOR UPDATE
                """, Map.of("id", swapId, "b", businessId)).stream().findFirst()
                .orElseThrow(() -> new IllegalArgumentException("Swap not found."));
        if (!"ACCEPTED".equals(w.get("status")) && !"PENDING".equals(w.get("status"))) {
            throw new IllegalStateException("This swap was already decided.");
        }
        long fromId = ((Number) w.get("from_staff_id")).longValue();
        long toId = ((Number) w.get("to_staff_id")).longValue();
        LocalDate date = ((java.sql.Date) w.get("shift_date")).toLocalDate();
        if (!approve) {
            jdbc.update("UPDATE shift_swap_requests SET status = 'REJECTED', decided_at = NOW() WHERE id = :id",
                    jdbc.params().addValue("id", swapId));
            ops.notifyStaff(fromId, "SWAP_REJECTED", "Swap not approved", "The swap for " + date.format(DAY) + " was not approved.", swapId);
            return Map.of("status", "REJECTED");
        }
        Staff from = staffRepository.findById(fromId).orElseThrow();
        Branch branch = branchRepository.findById(from.getBranch().getId()).orElseThrow();
        var hours = scheduleService.resolveDayHours(branch, from, date).orElse(null);
        if (hours == null || hours.isClosed() || hours.getIntervals() == null || hours.getIntervals().isEmpty()) {
            throw new IllegalStateException(from.getDisplayName() + " isn't working that day, so there is nothing to swap.");
        }
        LocalTime start = hours.getIntervals().get(0).getStartTime();
        LocalTime end = hours.getIntervals().get(hours.getIntervals().size() - 1).getEndTime();
        String toName = (String) ops.requireStaff(businessId, toId).get("display_name");
        setShiftRow(fromId, date, null, null, true, "Swapped with " + toName, actorId);
        setShiftRow(toId, date, start, end, false, "Covering for " + from.getDisplayName(), actorId);

        List<Map<String, Object>> moved = new ArrayList<>();
        List<Map<String, Object>> notMoved = new ArrayList<>();
        for (Map<String, Object> b : bookingsOutside(fromId, date, null, null)) {
            long bookingId = ((Number) b.get("id")).longValue();
            boolean clash = jdbc.exists("""
                    SELECT COUNT(*) FROM booking_items a JOIN booking_items o ON o.staff_id = :to AND o.blocks_slot
                    WHERE a.booking_id = :bk AND tstzrange(a.start_time, a.end_time) && tstzrange(o.start_time, o.end_time)
                    """, jdbc.params().addValue("to", toId).addValue("bk", bookingId));
            if (clash) {
                notMoved.add(b);
            } else {
                jdbc.update("UPDATE booking_items SET staff_id = :to WHERE booking_id = :bk AND staff_id = :from",
                        jdbc.params().addValue("to", toId).addValue("bk", bookingId).addValue("from", fromId));
                moved.add(b);
            }
        }
        jdbc.update("UPDATE shift_swap_requests SET status = 'APPROVED', decided_at = NOW() WHERE id = :id",
                jdbc.params().addValue("id", swapId));
        ops.notifyStaff(fromId, "SWAP_APPROVED", "Swap approved", "You're off on " + date.format(DAY) + ". " + toName + " is covering.", swapId);
        ops.notifyStaff(toId, "SWAP_APPROVED", "You're covering a shift",
                date.format(DAY) + ", " + start + " – " + end + (moved.isEmpty() ? "" : ". " + moved.size() + " booking(s) moved to you."), swapId);
        return Map.of("status", "APPROVED", "moved", moved, "notMoved", notMoved);
    }

    public void cancelSwap(Long businessId, Long swapId, Long myStaffId) {
        int n = jdbc.update("""
                UPDATE shift_swap_requests SET status = 'CANCELLED' WHERE id = :id AND business_id = :b
                  AND from_staff_id = :me AND status IN ('PENDING','ACCEPTED')
                """, jdbc.params().addValue("id", swapId).addValue("b", businessId).addValue("me", myStaffId));
        if (n == 0) throw new IllegalStateException("This request can't be cancelled.");
    }

    private void setShiftRow(long staffId, LocalDate date, LocalTime start, LocalTime end, boolean off, String note, Long actorId) {
        jdbc.update("""
                INSERT INTO staff_shifts (staff_id, shift_date, start_time, end_time, is_off, note, created_by)
                VALUES (:s, :d, :st, :en, :off, :note, :u)
                ON CONFLICT (staff_id, shift_date) DO UPDATE SET start_time = EXCLUDED.start_time,
                    end_time = EXCLUDED.end_time, is_off = EXCLUDED.is_off, note = EXCLUDED.note, created_at = NOW()
                """, jdbc.params().addValue("s", staffId).addValue("d", date)
                .addValue("st", start == null ? null : java.sql.Time.valueOf(start))
                .addValue("en", end == null ? null : java.sql.Time.valueOf(end))
                .addValue("off", off).addValue("note", note).addValue("u", actorId));
    }

    private static String range(LocalDate from, LocalDate to) {
        return from.equals(to) ? "on " + from.format(DAY) : from.format(DAY) + " – " + to.format(DAY);
    }

    static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s.trim();
    }
}
