package com.duemet.organization.services;

import com.duemet.billing.BillingSupport;
import com.duemet.organization.model.Organization;
import com.duemet.shared.exception.PlanLimitException;
import com.duemet.shared.jdbc.JdbcSupport;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.time.format.DateTimeFormatter;

/**
 * Monthly booking limit (plan feature max_bookings_monthly).
 * <ul>
 *   <li>Every new booking counts: online, owner-added, walk-in, recurring. Cancelled ones don't.</li>
 *   <li>At the limit, customers can't book online; the owner can still add bookings by hand.</li>
 *   <li>The owner hears about it once at 80% and once at 100% each month.</li>
 * </ul>
 */
@Service
public class BookingQuotaService {
    private static final Logger log = LogManager.getLogger(BookingQuotaService.class);
    private static final DateTimeFormatter MONTH = DateTimeFormatter.ofPattern("yyyy-MM");

    private final EntitlementService entitlements;
    private final JdbcSupport jdbc;
    private final BillingSupport support;

    public BookingQuotaService(EntitlementService entitlements, JdbcSupport jdbc, BillingSupport support) {
        this.entitlements = entitlements;
        this.jdbc = jdbc;
        this.support = support;
    }

    /** Call before creating a booking. Customers are stopped at the limit; owners and staff never are. */
    public void checkBeforeBooking(Organization organization, boolean customerInitiated) {
        if (organization == null || organization.getId() == null || !customerInitiated) {
            return;
        }
        int max = entitlements.limitOf(organization, EntitlementService.MAX_BOOKINGS_MONTHLY);
        if (max < 0) {
            return;
        }
        long used = entitlements.countBookingsThisMonth(organization);
        if (used >= max) {
            alert(organization.getId(), used, max);
            // Customer-facing wording: the plan is the business's affair, not the customer's.
            throw new PlanLimitException(EntitlementService.MAX_BOOKINGS_MONTHLY,
                    "This provider isn't taking online bookings right now. Please contact them directly or try again later.");
        }
    }

    /** Call after a booking is saved: sends the 80% / 100% notices (once each per month). */
    public void afterBooking(Organization organization) {
        if (organization == null || organization.getId() == null) {
            return;
        }
        try {
            int max = entitlements.limitOf(organization, EntitlementService.MAX_BOOKINGS_MONTHLY);
            if (max <= 0) {
                return;
            }
            alert(organization.getId(), entitlements.countBookingsThisMonth(organization), max);
        } catch (RuntimeException e) {
            // A notice must never break a booking.
            log.warn("Booking quota notice failed for org {}: {}", organization.getId(), e.getMessage());
        }
    }

    private void alert(long orgId, long used, int max) {
        String level = used >= max ? "100" : used * 100 >= 80L * max ? "80" : null;
        if (level == null) {
            return;
        }
        String month = LocalDate.now(EntitlementService.BUSINESS_ZONE).format(MONTH);
        int inserted = jdbc.update("""
                INSERT INTO plan_alerts_sent (organization_id, alert_code, period_key, level)
                VALUES (:o, :c, :k, :l) ON CONFLICT DO NOTHING
                """, jdbc.params().addValue("o", orgId).addValue("c", EntitlementService.MAX_BOOKINGS_MONTHLY)
                .addValue("k", month).addValue("l", level));
        if (inserted == 0) {
            return;
        }
        boolean full = "100".equals(level);
        support.notifyUsers(support.organizationMemberIds(orgId), "PLAN_BOOKING_LIMIT",
                full ? "Monthly booking limit reached" : "80% of your monthly bookings used",
                full
                        ? "You've reached your plan's " + max + " bookings this month. Customers can't book online until the 1st, "
                          + "but you can still add bookings yourself. Upgrade in Billing to reopen online booking now."
                        : "You've used " + used + " of your " + max + " bookings this month. Upgrade in Billing before you run out.",
                // No reference id: NotificationService drops a repeat of (user, type, reference) forever, which would
                // silence next month's alerts. plan_alerts_sent already makes each alert one-off.
                null);
    }
}
