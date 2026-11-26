package com.duemet.frontdesk;

import com.duemet.availability.services.ScheduleService;
import com.duemet.organization.model.Branch;
import com.duemet.organization.model.Staff;
import com.duemet.organization.repository.BranchRepository;
import com.duemet.organization.repository.StaffRepository;
import com.duemet.shared.jdbc.JdbcSupport;
import org.springframework.stereotype.Component;

import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Builds each staff member's day (working windows, breaks, time already taken) and finds free gaps.
 * The front desk uses it to place walk-ins between online bookings and to estimate waiting times.
 */
@Component
public class DayPlanner {

    /** Fallback when a walk-in has no service chosen. */
    static final int DEFAULT_MINUTES = 20;

    private final JdbcSupport jdbc;
    private final ScheduleService scheduleService;
    private final StaffRepository staffRepository;
    private final BranchRepository branchRepository;

    public DayPlanner(JdbcSupport jdbc, ScheduleService scheduleService, StaffRepository staffRepository,
                      BranchRepository branchRepository) {
        this.jdbc = jdbc;
        this.scheduleService = scheduleService;
        this.staffRepository = staffRepository;
        this.branchRepository = branchRepository;
    }

    public record Span(LocalDateTime start, LocalDateTime end, String kind, Long bookingId) {
        boolean overlaps(LocalDateTime s, LocalDateTime e) {
            return s.isBefore(end) && e.isAfter(start);
        }
    }

    public static final class StaffDay {
        public final long staffId;
        public final String name;
        public final String designation;
        public final long branchId;
        public final Long userId;
        public boolean off;
        public String offReason;
        public final List<Span> windows = new ArrayList<>();
        public final List<Span> breaks = new ArrayList<>();
        public final List<Span> busy = new ArrayList<>();

        StaffDay(long staffId, String name, String designation, long branchId, Long userId) {
            this.staffId = staffId;
            this.name = name;
            this.designation = designation;
            this.branchId = branchId;
            this.userId = userId;
        }

        public int workingMinutes() {
            int total = 0;
            for (Span w : windows) total += (int) java.time.Duration.between(w.start(), w.end()).toMinutes();
            for (Span b : breaks) total -= (int) java.time.Duration.between(b.start(), b.end()).toMinutes();
            return Math.max(0, total);
        }

        public int bookedMinutes() {
            int total = 0;
            for (Span s : busy) total += (int) java.time.Duration.between(s.start(), s.end()).toMinutes();
            return total;
        }

        /** Earliest start at or after {@code from} where {@code minutes} fit inside a window, clear of breaks and bookings. */
        public LocalDateTime earliest(LocalDateTime from, int minutes) {
            if (off) return null;
            List<Span> blocks = new ArrayList<>(busy);
            blocks.addAll(breaks);
            for (Span w : windows.stream().sorted(Comparator.comparing(Span::start)).toList()) {
                LocalDateTime cursor = from.isAfter(w.start()) ? from : w.start();
                while (!cursor.plusMinutes(minutes).isAfter(w.end())) {
                    LocalDateTime end = cursor.plusMinutes(minutes);
                    LocalDateTime finalCursor = cursor;
                    Span clash = blocks.stream().filter(b -> b.overlaps(finalCursor, end))
                            .max(Comparator.comparing(Span::end)).orElse(null);
                    if (clash == null) return cursor;
                    cursor = clash.end();
                }
            }
            return null;
        }

        /** First booking or break that starts after {@code t}; null if none. */
        public Span nextBlock(LocalDateTime t) {
            List<Span> blocks = new ArrayList<>(busy);
            blocks.addAll(breaks);
            return blocks.stream().filter(b -> b.start().isAfter(t) || b.start().isEqual(t))
                    .min(Comparator.comparing(Span::start)).orElse(null);
        }

        public Span current(LocalDateTime t) {
            return busy.stream().filter(b -> !b.start().isAfter(t) && b.end().isAfter(t)).findFirst().orElse(null);
        }

        public boolean working(LocalDateTime t) {
            if (off) return false;
            boolean inWindow = windows.stream().anyMatch(w -> !w.start().isAfter(t) && w.end().isAfter(t));
            boolean onBreak = breaks.stream().anyMatch(b -> !b.start().isAfter(t) && b.end().isAfter(t));
            return inWindow && !onBreak;
        }
    }

    /** Every active staff member of the business (optionally one branch) with their day laid out. */
    public List<StaffDay> build(Long businessId, Long branchId, LocalDate date, LocalDateTime now) {
        var params = jdbc.params().addValue("b", businessId).addValue("br", branchId);
        List<Map<String, Object>> staffRows = jdbc.jdbc().queryForList("""
                SELECT s.id, s.display_name, s.designation, s.branch_id, s.user_id
                FROM staff s JOIN branches br ON br.id = s.branch_id
                WHERE br.business_id = :b AND br.deleted_at IS NULL AND s.deleted_at IS NULL
                  AND COALESCE(s.is_active, TRUE) AND (CAST(:br AS BIGINT) IS NULL OR s.branch_id = :br)
                ORDER BY s.sort_order NULLS LAST, s.display_name
                """, params);
        Map<Long, StaffDay> days = new LinkedHashMap<>();
        Map<Long, Branch> branchCache = new HashMap<>();
        for (Map<String, Object> row : staffRows) {
            long id = ((Number) row.get("id")).longValue();
            long br = ((Number) row.get("branch_id")).longValue();
            Long userId = row.get("user_id") == null ? null : ((Number) row.get("user_id")).longValue();
            StaffDay day = new StaffDay(id, (String) row.get("display_name"), (String) row.get("designation"), br, userId);
            Staff staff = staffRepository.findById(id).orElse(null);
            Branch branch = branchCache.computeIfAbsent(br, k -> branchRepository.findById(k).orElse(null));
            if (staff == null || branch == null) {
                day.off = true;
                day.offReason = "Not scheduled";
            } else {
                var hours = scheduleService.resolveDayHours(branch, staff, date).orElse(null);
                if (hours == null || hours.isClosed() || hours.getIntervals() == null || hours.getIntervals().isEmpty()) {
                    day.off = true;
                    day.offReason = hours != null && "SHIFT".equals(hours.getSource()) ? "Day off (staff schedule)" : "Not working";
                } else if (scheduleService.isHoliday(branch, staff, date)) {
                    day.off = true;
                    day.offReason = "On leave";
                } else {
                    for (ScheduleService.TimeWindow w : hours.getIntervals()) {
                        if (w.getStartTime() != null && w.getEndTime() != null) {
                            day.windows.add(new Span(date.atTime(w.getStartTime()), date.atTime(w.getEndTime()), "WORK", null));
                        }
                    }
                    if (hours.getBreaks() != null) {
                        for (ScheduleService.TimeWindow b : hours.getBreaks()) {
                            if (b.getStartTime() != null && b.getEndTime() != null) {
                                day.breaks.add(new Span(date.atTime(b.getStartTime()), date.atTime(b.getEndTime()), "BREAK", null));
                            }
                        }
                    }
                }
            }
            days.put(id, day);
        }
        if (days.isEmpty()) {
            return List.of();
        }
        // Everything that occupies a staff member that day (incl. the service's clean-up buffer).
        List<Map<String, Object>> taken = jdbc.jdbc().queryForList("""
                SELECT i.staff_id, i.start_time, i.end_time, COALESCE(sv.buffer_minutes, 0) AS buffer,
                       b.id AS booking_id, b.status
                FROM booking_items i
                JOIN bookings b ON b.id = i.booking_id
                LEFT JOIN services sv ON sv.id = i.service_id
                WHERE i.staff_id IN (:ids) AND b.deleted_at IS NULL
                  AND b.status IN ('PENDING', 'CONFIRMED', 'IN_PROGRESS')
                  AND b.booking_time >= :d AND b.booking_time < :d1
                """, jdbc.params().addValue("ids", new ArrayList<>(days.keySet()))
                .addValue("d", Timestamp.valueOf(date.atStartOfDay()))
                .addValue("d1", Timestamp.valueOf(date.plusDays(1).atStartOfDay())));
        for (Map<String, Object> t : taken) {
            StaffDay day = days.get(((Number) t.get("staff_id")).longValue());
            if (day == null) continue;
            LocalDateTime s = ((Timestamp) t.get("start_time")).toLocalDateTime();
            LocalDateTime e = ((Timestamp) t.get("end_time")).toLocalDateTime().plusMinutes(((Number) t.get("buffer")).intValue());
            // A service running over its booked time keeps the chair busy for a few more minutes.
            if ("IN_PROGRESS".equals(t.get("status")) && now != null && !e.isAfter(now)) {
                e = now.plusMinutes(5);
            }
            day.busy.add(new Span(s, e, String.valueOf(t.get("status")), ((Number) t.get("booking_id")).longValue()));
        }
        return new ArrayList<>(days.values());
    }

    /** Staff ids that perform this service (empty = anyone may). */
    public List<Long> eligibleStaff(Long serviceId) {
        if (serviceId == null) return List.of();
        return jdbc.jdbc().queryForList("SELECT staff_id FROM staff_services WHERE service_id = :s",
                Map.of("s", serviceId), Long.class);
    }

    public int serviceMinutes(Long serviceId) {
        if (serviceId == null) return DEFAULT_MINUTES;
        List<Integer> mins = jdbc.jdbc().queryForList("""
                SELECT COALESCE(NULLIF(duration_minutes, 0), estimated_duration_minutes, :def) + COALESCE(buffer_minutes, 0)
                FROM services WHERE id = :s
                """, Map.of("s", serviceId, "def", DEFAULT_MINUTES), Integer.class);
        return mins.isEmpty() || mins.get(0) == null ? DEFAULT_MINUTES : Math.max(5, mins.get(0));
    }

    public record Placement(long staffId, String staffName, LocalDateTime start, LocalDateTime end) {
    }

    /**
     * Best staff member for a visit starting no earlier than {@code from}: the earliest start wins,
     * ties go to whoever has less booked time. {@code preferredStaffId} restricts the choice.
     */
    public Placement place(List<StaffDay> days, Long serviceId, Long preferredStaffId, LocalDateTime from, int minutes) {
        List<Long> eligible = eligibleStaff(serviceId);
        Placement best = null;
        int bestLoad = Integer.MAX_VALUE;
        for (StaffDay d : days) {
            if (preferredStaffId != null && d.staffId != preferredStaffId) continue;
            if (preferredStaffId == null && !eligible.isEmpty() && !eligible.contains(d.staffId)) continue;
            LocalDateTime start = d.earliest(from, minutes);
            if (start == null) continue;
            int load = d.bookedMinutes();
            if (best == null || start.isBefore(best.start()) || (start.isEqual(best.start()) && load < bestLoad)) {
                best = new Placement(d.staffId, d.name, start, start.plusMinutes(minutes));
                bestLoad = load;
            }
        }
        return best;
    }

    public static LocalTime hm(LocalDateTime t) {
        return t == null ? null : t.toLocalTime();
    }
}
