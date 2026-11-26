package com.duemet.frontdesk;

import com.duemet.shared.jdbc.JdbcSupport;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

/**
 * For businesses that switched it on: bookings nobody checked in for are marked as no-shows once the
 * grace period has passed, which frees the rest of the slot for walk-ins.
 */
@Component
public class FrontDeskJob {

    private static final Logger log = LogManager.getLogger(FrontDeskJob.class);

    private final JdbcSupport jdbc;
    private final OpsSupport ops;
    private final FrontDeskService frontDesk;

    public FrontDeskJob(OpsSupport ops, FrontDeskService frontDesk) {
        this.ops = ops;
        this.jdbc = ops.jdbc();
        this.frontDesk = frontDesk;
    }

    @Scheduled(cron = "${duemet.front-desk.cron:0 */5 * * * *}")
    public void autoNoShows() {
        List<Map<String, Object>> businesses = jdbc.jdbc().queryForList(
                "SELECT business_id, late_grace_minutes FROM front_desk_settings WHERE auto_no_show", Map.of());
        int marked = 0;
        for (Map<String, Object> s : businesses) {
            Long businessId = ((Number) s.get("business_id")).longValue();
            int grace = ((Number) s.get("late_grace_minutes")).intValue();
            for (Map<String, Object> br : ops.branches(businessId)) {
                Long branchId = ((Number) br.get("id")).longValue();
                LocalDateTime now = ops.now(businessId, branchId);
                // Only today's bookings, and only up to six hours back, so old data is never swept up.
                List<Long> ids = jdbc.jdbc().queryForList("""
                        SELECT id FROM bookings
                        WHERE branch_id = :br AND deleted_at IS NULL AND status = 'CONFIRMED' AND checked_in_at IS NULL
                          AND booking_time <= :cutoff AND booking_time >= :floor
                        """, jdbc.params().addValue("br", branchId)
                        .addValue("cutoff", Timestamp.valueOf(now.minusMinutes(grace)))
                        .addValue("floor", Timestamp.valueOf(now.minusHours(6))), Long.class);
                for (Long id : ids) {
                    try {
                        frontDesk.noShow(businessId, id, null);
                        marked++;
                    } catch (RuntimeException ex) {
                        log.warn("Auto no-show skipped for booking {}: {}", id, ex.getMessage());
                    }
                }
            }
        }
        if (marked > 0) {
            log.info("Auto-marked {} bookings as no-show", marked);
        }
    }
}
