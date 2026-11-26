package com.duemet.frontdesk;

import org.junit.jupiter.api.Test;

import java.lang.reflect.Constructor;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/** Gap finding for walk-ins and the commission rule order. */
class FrontDeskLogicTest {

    private static final LocalDate D = LocalDate.of(2026, 11, 23);

    private static LocalDateTime at(int h, int m) {
        return D.atTime(h, m);
    }

    private static DayPlanner.StaffDay day() throws Exception {
        Constructor<DayPlanner.StaffDay> c = DayPlanner.StaffDay.class
                .getDeclaredConstructor(long.class, String.class, String.class, long.class, Long.class);
        c.setAccessible(true);
        DayPlanner.StaffDay d = c.newInstance(1L, "Bilal", null, 1L, null);
        d.windows.add(new DayPlanner.Span(at(10, 0), at(18, 0), "WORK", null));
        d.breaks.add(new DayPlanner.Span(at(13, 0), at(14, 0), "BREAK", null));
        return d;
    }

    @Test
    void walkInFitsStraightAwayWhenFree() throws Exception {
        assertEquals(at(10, 30), day().earliest(at(10, 30), 30));
    }

    @Test
    void walkInSkipsAGapThatIsTooShortBeforeABooking() throws Exception {
        DayPlanner.StaffDay d = day();
        d.busy.add(new DayPlanner.Span(at(11, 0), at(11, 45), "CONFIRMED", 7L));
        // 10:40 leaves only 20 minutes before the 11:00 booking, so a 30-minute service waits until 11:45.
        assertEquals(at(11, 45), d.earliest(at(10, 40), 30));
    }

    @Test
    void walkInIsNotPlacedOverABreak() throws Exception {
        assertEquals(at(14, 0), day().earliest(at(12, 45), 30));
    }

    @Test
    void noPlaceWhenTheDayIsFullOrOff() throws Exception {
        DayPlanner.StaffDay d = day();
        assertNull(d.earliest(at(17, 45), 30));
        d.off = true;
        assertNull(d.earliest(at(10, 0), 30));
    }

    private static Map<String, Object> rule(Long staff, Long service, int pct) {
        Map<String, Object> r = new HashMap<>();
        r.put("staff_id", staff);
        r.put("service_id", service);
        r.put("percent", BigDecimal.valueOf(pct));
        return r;
    }

    @Test
    void mostSpecificCommissionRuleWins() {
        List<Map<String, Object>> rules = List.of(rule(null, null, 20), rule(null, 5L, 25), rule(3L, null, 30), rule(3L, 5L, 40));
        assertEquals(BigDecimal.valueOf(40), PayrollService.rateFor(rules, 3L, 5L));
        assertEquals(BigDecimal.valueOf(30), PayrollService.rateFor(rules, 3L, 6L));
        assertEquals(BigDecimal.valueOf(25), PayrollService.rateFor(rules, 4L, 5L));
        assertEquals(BigDecimal.valueOf(20), PayrollService.rateFor(rules, 4L, 6L));
        assertEquals(BigDecimal.ZERO, PayrollService.rateFor(List.of(), 4L, 6L));
    }
}
