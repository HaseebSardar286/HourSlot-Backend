package com.duemet.frontdesk;

import com.duemet.organization.model.Branch;
import com.duemet.organization.model.Staff;
import com.duemet.organization.repository.BranchRepository;
import com.duemet.organization.repository.StaffRepository;
import com.duemet.availability.services.ScheduleService;
import com.duemet.shared.jdbc.JdbcSupport;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Clock in / clock out and the attendance report (hours, late starts, missed shifts). */
@Service
public class TimeClockService {

    private final OpsSupport ops;
    private final JdbcSupport jdbc;
    private final ScheduleService scheduleService;
    private final StaffRepository staffRepository;
    private final BranchRepository branchRepository;

    public TimeClockService(OpsSupport ops, ScheduleService scheduleService, StaffRepository staffRepository,
                            BranchRepository branchRepository) {
        this.ops = ops;
        this.jdbc = ops.jdbc();
        this.scheduleService = scheduleService;
        this.staffRepository = staffRepository;
        this.branchRepository = branchRepository;
    }

    public Map<String, Object> clockIn(Long businessId, Long staffId, Long actorId) {
        Map<String, Object> staff = ops.requireStaff(businessId, staffId);
        LocalDateTime now = ops.now(businessId, ((Number) staff.get("branch_id")).longValue());
        try {
            jdbc.insert("""
                    INSERT INTO staff_attendance (staff_id, work_date, clock_in_at, recorded_by)
                    VALUES (:s, :d, :t, :u)
                    """, jdbc.params().addValue("s", staffId).addValue("d", now.toLocalDate())
                    .addValue("t", Timestamp.valueOf(now)).addValue("u", actorId));
        } catch (DuplicateKeyException ex) {
            throw new IllegalStateException(staff.get("display_name") + " is already clocked in.");
        }
        return status(businessId, staffId);
    }

    public Map<String, Object> clockOut(Long businessId, Long staffId, Integer breakMinutes, Long actorId) {
        Map<String, Object> staff = ops.requireStaff(businessId, staffId);
        LocalDateTime now = ops.now(businessId, ((Number) staff.get("branch_id")).longValue());
        int n = jdbc.update("""
                UPDATE staff_attendance SET clock_out_at = GREATEST(clock_in_at, :t),
                       break_minutes = COALESCE(:br, break_minutes)
                WHERE staff_id = :s AND clock_out_at IS NULL
                """, jdbc.params().addValue("s", staffId).addValue("t", Timestamp.valueOf(now))
                .addValue("br", breakMinutes == null ? null : Math.max(0, Math.min(600, breakMinutes))));
        if (n == 0) throw new IllegalStateException(staff.get("display_name") + " isn't clocked in.");
        return status(businessId, staffId);
    }

    public Map<String, Object> status(Long businessId, Long staffId) {
        ops.requireStaff(businessId, staffId);
        List<Map<String, Object>> open = jdbc.jdbc().queryForList(
                "SELECT id, clock_in_at FROM staff_attendance WHERE staff_id = :s AND clock_out_at IS NULL", Map.of("s", staffId));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("staffId", staffId);
        out.put("clockedIn", !open.isEmpty());
        out.put("since", open.isEmpty() ? null : ((Timestamp) open.get(0).get("clock_in_at")).toLocalDateTime().toString());
        return out;
    }

    /** Owner fixes a record (forgot to clock out, wrong time). */
    public void edit(Long businessId, Long recordId, LocalDateTime in, LocalDateTime out, Integer breakMinutes, String note) {
        if (in == null || (out != null && out.isBefore(in))) throw new IllegalArgumentException("Clock-out must be after clock-in.");
        int n = jdbc.update("""
                UPDATE staff_attendance SET clock_in_at = :i, clock_out_at = :o, work_date = CAST(:i AS DATE),
                       break_minutes = COALESCE(:br, break_minutes), note = :n
                WHERE id = :id AND staff_id IN (SELECT s.id FROM staff s JOIN branches br ON br.id = s.branch_id WHERE br.business_id = :b)
                """, jdbc.params().addValue("i", Timestamp.valueOf(in)).addValue("o", out == null ? null : Timestamp.valueOf(out))
                .addValue("br", breakMinutes).addValue("n", RotaService.blankToNull(note))
                .addValue("id", recordId).addValue("b", businessId));
        if (n == 0) throw new IllegalArgumentException("Record not found.");
    }

    public void delete(Long businessId, Long recordId) {
        jdbc.update("""
                DELETE FROM staff_attendance WHERE id = :id
                  AND staff_id IN (SELECT s.id FROM staff s JOIN branches br ON br.id = s.branch_id WHERE br.business_id = :b)
                """, jdbc.params().addValue("id", recordId).addValue("b", businessId));
    }

    /** Per person: scheduled vs worked hours, late starts, days missed; plus every record in the range. */
    public Map<String, Object> report(Long businessId, LocalDate from, LocalDate to, Long onlyStaffId) {
        if (to.isBefore(from) || Duration.between(from.atStartOfDay(), to.atStartOfDay()).toDays() > 92) {
            throw new IllegalArgumentException("Choose a range of up to three months.");
        }
        int lateLimit = ops.settings(businessId).lateClockInMinutes();
        List<Map<String, Object>> staffRows = jdbc.jdbc().queryForList("""
                SELECT s.id, s.display_name, s.branch_id FROM staff s JOIN branches br ON br.id = s.branch_id
                WHERE br.business_id = :b AND s.deleted_at IS NULL AND COALESCE(s.is_active, TRUE)
                  AND (CAST(:only AS BIGINT) IS NULL OR s.id = :only)
                ORDER BY s.sort_order NULLS LAST, s.display_name
                """, jdbc.params().addValue("b", businessId).addValue("only", onlyStaffId));
        List<Map<String, Object>> records = jdbc.jdbc().queryForList("""
                SELECT a.id, a.staff_id, s.display_name AS staff_name, a.work_date, a.clock_in_at, a.clock_out_at,
                       a.break_minutes, a.note
                FROM staff_attendance a JOIN staff s ON s.id = a.staff_id JOIN branches br ON br.id = s.branch_id
                WHERE br.business_id = :b AND a.work_date BETWEEN :f AND :t
                  AND (CAST(:only AS BIGINT) IS NULL OR a.staff_id = :only)
                ORDER BY a.work_date DESC, a.clock_in_at DESC
                """, jdbc.params().addValue("b", businessId).addValue("f", from).addValue("t", to).addValue("only", onlyStaffId));
        LocalDate today = ops.now(businessId, null).toLocalDate();
        Map<Long, Branch> branches = new HashMap<>();
        List<Map<String, Object>> people = new ArrayList<>();
        List<Map<String, Object>> outRecords = new ArrayList<>();
        Map<String, LocalTime> shiftStart = new HashMap<>();
        for (Map<String, Object> sr : staffRows) {
            long staffId = ((Number) sr.get("id")).longValue();
            Staff staff = staffRepository.findById(staffId).orElse(null);
            Branch branch = branches.computeIfAbsent(((Number) sr.get("branch_id")).longValue(), k -> branchRepository.findById(k).orElse(null));
            int scheduledMin = 0, workedMin = 0, late = 0, missed = 0, daysWorked = 0;
            // People who never use the time clock aren't reported as missing every shift.
            boolean tracks = records.stream().anyMatch(r -> ((Number) r.get("staff_id")).longValue() == staffId);
            for (LocalDate d = from; !d.isAfter(to); d = d.plusDays(1)) {
                var hours = staff == null || branch == null ? null : scheduleService.resolveDayHours(branch, staff, d).orElse(null);
                boolean works = hours != null && !hours.isClosed() && hours.getIntervals() != null && !hours.getIntervals().isEmpty()
                        && !scheduleService.isHoliday(branch, staff, d);
                if (works) {
                    for (var w : hours.getIntervals()) scheduledMin += (int) Duration.between(w.getStartTime(), w.getEndTime()).toMinutes();
                    if (hours.getBreaks() != null) for (var b : hours.getBreaks()) scheduledMin -= (int) Duration.between(b.getStartTime(), b.getEndTime()).toMinutes();
                    shiftStart.put(staffId + ":" + d, hours.getIntervals().get(0).getStartTime());
                }
                LocalDate day = d;
                List<Map<String, Object>> mine = records.stream()
                        .filter(r -> ((Number) r.get("staff_id")).longValue() == staffId
                                && ((java.sql.Date) r.get("work_date")).toLocalDate().equals(day)).toList();
                if (mine.isEmpty()) {
                    if (tracks && works && d.isBefore(today)) missed++;
                    continue;
                }
                daysWorked++;
                LocalTime start = shiftStart.get(staffId + ":" + d);
                LocalDateTime firstIn = mine.stream().map(r -> ((Timestamp) r.get("clock_in_at")).toLocalDateTime())
                        .min(LocalDateTime::compareTo).orElseThrow();
                if (start != null && firstIn.toLocalTime().isAfter(start.plusMinutes(lateLimit))) late++;
                for (Map<String, Object> r : mine) {
                    if (r.get("clock_out_at") != null) {
                        workedMin += (int) Duration.between(((Timestamp) r.get("clock_in_at")).toLocalDateTime(),
                                ((Timestamp) r.get("clock_out_at")).toLocalDateTime()).toMinutes()
                                - ((Number) r.get("break_minutes")).intValue();
                    }
                }
            }
            Map<String, Object> p = new LinkedHashMap<>();
            p.put("staffId", staffId);
            p.put("name", sr.get("display_name"));
            p.put("scheduledHours", hours(scheduledMin));
            p.put("workedHours", hours(Math.max(0, workedMin)));
            p.put("daysWorked", daysWorked);
            p.put("lateStarts", late);
            p.put("missedShifts", missed);
            p.put("usesClock", tracks);
            people.add(p);
        }
        for (Map<String, Object> r : records) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", r.get("id"));
            m.put("staffId", r.get("staff_id"));
            m.put("staffName", r.get("staff_name"));
            m.put("date", r.get("work_date").toString());
            LocalDateTime in = ((Timestamp) r.get("clock_in_at")).toLocalDateTime();
            m.put("in", in.toString());
            m.put("out", r.get("clock_out_at") == null ? null : ((Timestamp) r.get("clock_out_at")).toLocalDateTime().toString());
            m.put("breakMinutes", r.get("break_minutes"));
            m.put("note", r.get("note"));
            LocalTime start = shiftStart.get(r.get("staff_id") + ":" + r.get("work_date"));
            m.put("shiftStart", start == null ? null : start.toString());
            m.put("late", start != null && in.toLocalTime().isAfter(start.plusMinutes(lateLimit)));
            outRecords.add(m);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("from", from.toString());
        out.put("to", to.toString());
        out.put("lateAfterMinutes", lateLimit);
        out.put("people", people);
        out.put("records", outRecords);
        return out;
    }

    static double hours(int minutes) {
        return Math.round(minutes / 6.0) / 10.0;
    }
}
