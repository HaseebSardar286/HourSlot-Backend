package com.duemet.shared.util;

import com.duemet.organization.model.Branch;

import java.time.DateTimeException;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.TemporalAccessor;

/**
 * Bookings are stored as wall-clock times at the branch. This resolves "now" and incoming timestamps
 * in the branch's own time zone (falling back to the business zone, then the JVM/app zone), so a branch
 * in another zone is not judged against the server's clock.
 */
public final class BranchClock {

    private BranchClock() {
    }

    public static ZoneId zoneFor(Branch branch) {
        String id = null;
        if (branch != null) {
            id = branch.getTimezone();
            if ((id == null || id.isBlank()) && branch.getBusiness() != null) {
                id = branch.getBusiness().getTimezone();
            }
        }
        if (id != null && !id.isBlank()) {
            try {
                return ZoneId.of(id.trim());
            } catch (DateTimeException ignored) {
                // fall through to the default zone
            }
        }
        return ZoneId.systemDefault();
    }

    public static LocalDateTime now(Branch branch) {
        return LocalDateTime.now(zoneFor(branch));
    }

    /**
     * Parse an ISO date-time. If it carries an offset or zone ("Z", "+05:00") it is converted to the
     * branch's local time instead of the offset being silently dropped; otherwise it is taken as branch-local.
     */
    public static LocalDateTime parseToBranchLocal(String iso, Branch branch) {
        TemporalAccessor parsed = DateTimeFormatter.ISO_DATE_TIME.parseBest(
                iso.trim(), ZonedDateTime::from, LocalDateTime::from);
        if (parsed instanceof ZonedDateTime zdt) {
            return zdt.withZoneSameInstant(zoneFor(branch)).toLocalDateTime();
        }
        return (LocalDateTime) parsed;
    }
}
