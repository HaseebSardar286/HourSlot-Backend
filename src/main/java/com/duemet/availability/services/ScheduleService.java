package com.duemet.availability.services;

import com.duemet.organization.model.Branch;
import com.duemet.availability.model.BranchBreak;
import com.duemet.availability.model.BranchHoliday;
import com.duemet.availability.model.BranchWorkingHour;
import com.duemet.availability.model.BranchWorkingInterval;
import com.duemet.organization.model.Staff;
import com.duemet.availability.model.StaffBreak;
import com.duemet.availability.model.StaffTimeOff;
import com.duemet.availability.model.StaffWorkingHour;
import com.duemet.availability.model.StaffWorkingInterval;
import com.duemet.availability.repository.BranchHolidayRepository;
import com.duemet.availability.repository.BranchWorkingHourRepository;
import com.duemet.availability.repository.StaffTimeOffRepository;
import com.duemet.availability.repository.StaffWorkingHourRepository;
import lombok.AllArgsConstructor;
import lombok.Data;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;

@Service
public class ScheduleService {

    private final BranchWorkingHourRepository branchWorkingHourRepository;
    private final StaffWorkingHourRepository staffWorkingHourRepository;
    private final BranchHolidayRepository branchHolidayRepository;
    private final StaffTimeOffRepository staffTimeOffRepository;

    public ScheduleService(
            BranchWorkingHourRepository branchWorkingHourRepository,
            StaffWorkingHourRepository staffWorkingHourRepository,
            BranchHolidayRepository branchHolidayRepository,
            StaffTimeOffRepository staffTimeOffRepository) {
        this.branchWorkingHourRepository = branchWorkingHourRepository;
        this.staffWorkingHourRepository = staffWorkingHourRepository;
        this.branchHolidayRepository = branchHolidayRepository;
        this.staffTimeOffRepository = staffTimeOffRepository;
    }

    /**
     * Hours for one calendar date: a rota change for that day (staff_shifts) wins over the weekly hours.
     * A day marked off is returned as closed; a changed shift keeps the weekly breaks that fall inside it.
     */
    public Optional<DayHours> resolveDayHours(Branch branch, Staff staff, LocalDate date) {
        int dayOfWeek = date.getDayOfWeek().getValue();
        Optional<DayHours> weekly = resolveDayHours(branch, staff, dayOfWeek);
        if (staff == null || staff.getId() == null || jdbc == null) {
            return weekly;
        }
        List<java.util.Map<String, Object>> rows = jdbc.jdbc().queryForList(
                "SELECT start_time, end_time, is_off FROM staff_shifts WHERE staff_id = :s AND shift_date = :d",
                java.util.Map.of("s", staff.getId(), "d", date));
        if (rows.isEmpty()) {
            return weekly;
        }
        java.util.Map<String, Object> row = rows.get(0);
        int step = weekly.map(DayHours::getSlotStepMinutes).orElse(30);
        if (Boolean.TRUE.equals(row.get("is_off"))) {
            return Optional.of(new DayHours(null, "SHIFT", dayOfWeek, null, null, true, step, new ArrayList<>(), new ArrayList<>()));
        }
        LocalTime start = ((java.sql.Time) row.get("start_time")).toLocalTime();
        LocalTime end = ((java.sql.Time) row.get("end_time")).toLocalTime();
        List<TimeWindow> breaks = new ArrayList<>();
        weekly.ifPresent(w -> {
            if (w.getBreaks() != null) {
                for (TimeWindow b : w.getBreaks()) {
                    if (b.getStartTime() != null && !b.getStartTime().isBefore(start) && !b.getEndTime().isAfter(end)) {
                        breaks.add(b);
                    }
                }
            }
        });
        List<TimeWindow> intervals = new ArrayList<>(List.of(new TimeWindow(start, end)));
        return Optional.of(new DayHours(null, "SHIFT", dayOfWeek, start, end, false, step, intervals, breaks));
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.duemet.shared.jdbc.JdbcSupport jdbc;

    public Optional<DayHours> resolveDayHours(Branch branch, Staff staff, int dayOfWeek) {
        if (staff != null) {
            Optional<StaffWorkingHour> staffHours = staffWorkingHourRepository.findByStaffAndDayOfWeek(staff, dayOfWeek);
            if (staffHours.isPresent()) {
                return Optional.of(fromStaff(staffHours.get()));
            }
        }
        return branchWorkingHourRepository.findByBranchAndDayOfWeek(branch, dayOfWeek)
                .map(this::fromBranch);
    }

    public boolean isHoliday(Branch branch, Staff staff, LocalDate date) {
        List<BranchHoliday> branchHolidays = branchHolidayRepository.findByBranchAndHolidayDate(branch, date);
        if (!branchHolidays.isEmpty()) {
            return true;
        }
        if (staff == null) {
            return false;
        }
        LocalDateTime start = date.atStartOfDay();
        LocalDateTime end = date.atTime(LocalTime.MAX);
        return !staffTimeOffRepository.findOverlapping(staff, start, end).isEmpty();
    }

    public List<StaffTimeOff> findStaffTimeOff(Staff staff, LocalDate date) {
        LocalDateTime start = date.atStartOfDay();
        LocalDateTime end = date.atTime(LocalTime.MAX);
        return staffTimeOffRepository.findOverlapping(staff, start, end);
    }

    private DayHours fromStaff(StaffWorkingHour wh) {
        List<TimeWindow> breaks = new ArrayList<>();
        if (wh.getBreaks() != null) {
            for (StaffBreak b : wh.getBreaks()) {
                breaks.add(new TimeWindow(b.getStartTime(), b.getEndTime()));
            }
        }
        List<TimeWindow> intervals = new ArrayList<>();
        if (wh.getIntervals() != null) {
            for (StaffWorkingInterval interval : wh.getIntervals()) {
                if (interval.getStartTime() != null && interval.getEndTime() != null) {
                    intervals.add(new TimeWindow(interval.getStartTime(), interval.getEndTime()));
                }
            }
        }
        return buildDayHours(wh.getId(), "STAFF", wh.getDayOfWeek(), wh.getStartTime(), wh.getEndTime(),
                wh.isClosed(), wh.getSlotStepMinutes(), intervals, breaks);
    }

    private DayHours fromBranch(BranchWorkingHour wh) {
        List<TimeWindow> breaks = new ArrayList<>();
        if (wh.getBreaks() != null) {
            for (BranchBreak b : wh.getBreaks()) {
                breaks.add(new TimeWindow(b.getStartTime(), b.getEndTime()));
            }
        }
        List<TimeWindow> intervals = new ArrayList<>();
        if (wh.getIntervals() != null) {
            for (BranchWorkingInterval interval : wh.getIntervals()) {
                if (interval.getStartTime() != null && interval.getEndTime() != null) {
                    intervals.add(new TimeWindow(interval.getStartTime(), interval.getEndTime()));
                }
            }
        }
        return buildDayHours(wh.getId(), "BRANCH", wh.getDayOfWeek(), wh.getStartTime(), wh.getEndTime(),
                wh.isClosed(), wh.getSlotStepMinutes(), intervals, breaks);
    }

    private DayHours buildDayHours(
            Long id,
            String source,
            int dayOfWeek,
            LocalTime startTime,
            LocalTime endTime,
            boolean closed,
            int slotStepMinutes,
            List<TimeWindow> intervals,
            List<TimeWindow> breaks) {
        List<TimeWindow> resolvedIntervals = new ArrayList<>(intervals);
        if (resolvedIntervals.isEmpty() && !closed && startTime != null && endTime != null) {
            resolvedIntervals.add(new TimeWindow(startTime, endTime));
        }
        resolvedIntervals.sort(Comparator.comparing(TimeWindow::getStartTime, Comparator.nullsLast(Comparator.naturalOrder())));

        LocalTime envelopeStart = startTime;
        LocalTime envelopeEnd = endTime;
        if (!resolvedIntervals.isEmpty()) {
            envelopeStart = resolvedIntervals.stream()
                    .map(TimeWindow::getStartTime)
                    .filter(t -> t != null)
                    .min(Comparator.naturalOrder())
                    .orElse(startTime);
            envelopeEnd = resolvedIntervals.stream()
                    .map(TimeWindow::getEndTime)
                    .filter(t -> t != null)
                    .max(Comparator.naturalOrder())
                    .orElse(endTime);
        }

        int step = slotStepMinutes > 0 ? slotStepMinutes : 30;
        return new DayHours(id, source, dayOfWeek, envelopeStart, envelopeEnd, closed, step, resolvedIntervals, breaks);
    }

    @Data
    @AllArgsConstructor
    public static class DayHours {
        private Long id;
        private String source;
        private int dayOfWeek;
        private LocalTime startTime;
        private LocalTime endTime;
        private boolean closed;
        private int slotStepMinutes;
        private List<TimeWindow> intervals;
        private List<TimeWindow> breaks;
    }

    @Data
    @AllArgsConstructor
    public static class TimeWindow {
        private LocalTime startTime;
        private LocalTime endTime;
    }
}
