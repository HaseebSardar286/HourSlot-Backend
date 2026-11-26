package com.duemet.marketing;

import com.duemet.shared.jdbc.JdbcSupport;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Owner insights for a multi-staff business, filtered by period, branch, staff member and service.
 * Booking times are stored as branch wall-clock time, so days and hours are read straight from them.
 * Money: "earned" is the value of completed bookings; "collected" is payments the business confirmed
 * (customers pay the business directly; Duemet only records it).
 */
@Service
public class BusinessAnalyticsService {

    public record Filters(Long businessId, LocalDate from, LocalDate to, Long branchId, Long staffId, Long serviceId) {
        public Filters {
            if (to == null) to = LocalDate.now();
            if (from == null) from = to.minusDays(29);
            if (from.isAfter(to)) {
                LocalDate t = from;
                from = to;
                to = t;
            }
            if (ChronoUnit.DAYS.between(from, to) > 731) {
                throw new IllegalArgumentException("Choose a period of two years or less.");
            }
        }

        long days() {
            return ChronoUnit.DAYS.between(from, to) + 1;
        }

        Filters previous() {
            return new Filters(businessId, from.minusDays(days()), from.minusDays(1), branchId, staffId, serviceId);
        }
    }

    private final JdbcSupport jdbc;

    public BusinessAnalyticsService(JdbcSupport jdbc) {
        this.jdbc = jdbc;
    }

    // ------------------------------------------------------------------ shared filtering

    private MapSqlParameterSource params(Filters f) {
        return jdbc.params()
                .addValue("b", f.businessId())
                .addValue("from", java.sql.Timestamp.valueOf(f.from().atStartOfDay()))
                .addValue("toEx", java.sql.Timestamp.valueOf(f.to().plusDays(1).atStartOfDay()))
                .addValue("branch", f.branchId())
                .addValue("staff", f.staffId())
                .addValue("service", f.serviceId());
    }

    /** Bookings of this business in the period that match the branch / staff / service filters. */
    private static String scope(String alias) {
        String b = alias;
        return " " + b + ".business_id = :b AND " + b + ".deleted_at IS NULL"
                + " AND " + b + ".booking_time >= :from AND " + b + ".booking_time < :toEx"
                + " AND (CAST(:branch AS BIGINT) IS NULL OR " + b + ".branch_id = :branch)"
                + " AND (CAST(:staff AS BIGINT) IS NULL OR EXISTS (SELECT 1 FROM booking_items fi WHERE fi.booking_id = " + b + ".id AND fi.staff_id = :staff))"
                + " AND (CAST(:service AS BIGINT) IS NULL OR EXISTS (SELECT 1 FROM booking_items fs WHERE fs.booking_id = " + b + ".id AND fs.service_id = :service)) ";
    }

    private Map<String, Object> kpis(Filters f) {
        MapSqlParameterSource p = params(f);
        Map<String, Object> t = new LinkedHashMap<>(jdbc.jdbc().queryForMap("""
                SELECT COUNT(*) AS bookings,
                       COUNT(*) FILTER (WHERE b.status = 'COMPLETED') AS completed,
                       COUNT(*) FILTER (WHERE b.status = 'CANCELLED') AS cancelled,
                       COUNT(*) FILTER (WHERE b.status = 'NO_SHOW') AS no_shows,
                       COUNT(*) FILTER (WHERE b.status IN ('PENDING', 'CONFIRMED', 'IN_PROGRESS', 'RESCHEDULED')) AS upcoming,
                       COALESCE(SUM(b.total_price) FILTER (WHERE b.status = 'COMPLETED'), 0) AS earned,
                       COALESCE(SUM(b.total_price) FILTER (WHERE b.status NOT IN ('CANCELLED', 'NO_SHOW')), 0) AS booked_value,
                       COUNT(DISTINCT b.customer_user_id) AS customers,
                       COALESCE(SUM(EXTRACT(EPOCH FROM (b.end_time - b.booking_time)) / 60)
                                FILTER (WHERE b.status NOT IN ('CANCELLED', 'NO_SHOW')), 0) AS booked_minutes,
                       COALESCE(AVG(EXTRACT(EPOCH FROM (b.booking_time - b.created_at)) / 86400.0)
                                FILTER (WHERE b.created_at IS NOT NULL AND b.booking_time >= b.created_at), 0) AS lead_days
                  FROM bookings b WHERE""" + scope("b"), p));
        BigDecimal collected = jdbc.jdbc().queryForObject("""
                SELECT COALESCE(SUM(r.amount), 0) FROM booking_payment_records r JOIN bookings b ON b.id = r.booking_id
                 WHERE r.status = 'CONFIRMED' AND""" + scope("b"), p, BigDecimal.class);
        Map<String, Object> cust = jdbc.jdbc().queryForMap("""
                SELECT COUNT(*) FILTER (WHERE earlier) AS returning, COUNT(*) FILTER (WHERE NOT earlier) AS new
                  FROM (SELECT DISTINCT b.customer_user_id,
                               EXISTS (SELECT 1 FROM bookings e WHERE e.business_id = :b AND e.deleted_at IS NULL
                                         AND e.customer_user_id = b.customer_user_id AND e.status = 'COMPLETED'
                                         AND e.booking_time < :from) AS earlier
                          FROM bookings b WHERE b.customer_user_id IS NOT NULL AND b.status <> 'CANCELLED' AND""" + scope("b") + """
                       ) c
                """, p);
        Map<String, Object> rev = jdbc.jdbc().queryForMap("""
                SELECT COALESCE(AVG(rv.rating), 0) AS rating, COUNT(rv.id) AS reviews
                  FROM reviews rv JOIN bookings b ON b.id = rv.booking_id
                 WHERE rv.deleted_at IS NULL AND""" + scope("b"), p);

        long completed = num(t.get("completed"));
        long noShows = num(t.get("no_shows"));
        long cancelled = num(t.get("cancelled"));
        long bookings = num(t.get("bookings"));
        BigDecimal earned = dec(t.get("earned"));

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("bookings", bookings);
        out.put("completed", completed);
        out.put("cancelled", cancelled);
        out.put("noShows", noShows);
        out.put("upcoming", num(t.get("upcoming")));
        out.put("earned", earned);
        out.put("bookedValue", dec(t.get("booked_value")));
        out.put("collected", collected);
        out.put("averageValue", completed == 0 ? BigDecimal.ZERO : earned.divide(BigDecimal.valueOf(completed), 0, RoundingMode.HALF_UP));
        out.put("customers", num(t.get("customers")));
        out.put("newCustomers", num(cust.get("new")));
        out.put("returningCustomers", num(cust.get("returning")));
        out.put("bookedHours", dec(t.get("booked_minutes")).divide(BigDecimal.valueOf(60), 1, RoundingMode.HALF_UP));
        out.put("leadDays", dec(t.get("lead_days")).setScale(1, RoundingMode.HALF_UP));
        out.put("noShowRate", pct(noShows, completed + noShows));
        out.put("cancellationRate", pct(cancelled, bookings));
        out.put("rating", dec(rev.get("rating")).setScale(1, RoundingMode.HALF_UP));
        out.put("reviews", num(rev.get("reviews")));
        return out;
    }

    // ------------------------------------------------------------------ performance

    public Map<String, Object> overview(Filters f) {
        MapSqlParameterSource p = params(f);
        long days = f.days();
        String bucket = days <= 62 ? "day" : days <= 370 ? "week" : "month";
        p.addValue("step", "1 " + bucket);

        List<Map<String, Object>> trend = jdbc.jdbc().queryForList("""
                SELECT d::date AS period,
                       COUNT(b.id) FILTER (WHERE b.status <> 'CANCELLED') AS bookings,
                       COUNT(b.id) FILTER (WHERE b.status = 'COMPLETED') AS completed,
                       COALESCE(SUM(b.total_price) FILTER (WHERE b.status = 'COMPLETED'), 0) AS earned
                  FROM generate_series(date_trunc('%1$s', CAST(:from AS timestamp)), CAST(:toEx AS timestamp) - INTERVAL '1 second',
                                       CAST(:step AS interval)) d
                  LEFT JOIN bookings b ON date_trunc('%1$s', b.booking_time) = d AND%2$s
                 GROUP BY d ORDER BY d
                """.formatted(bucket, scope("b")), p);

        List<Map<String, Object>> status = jdbc.jdbc().queryForList(
                "SELECT b.status, COUNT(*) AS count FROM bookings b WHERE" + scope("b") + " GROUP BY b.status ORDER BY count DESC", p);

        List<Map<String, Object>> heat = jdbc.jdbc().queryForList("""
                SELECT EXTRACT(ISODOW FROM b.booking_time)::int AS weekday, EXTRACT(HOUR FROM b.booking_time)::int AS hour,
                       COUNT(*) AS bookings
                  FROM bookings b WHERE b.status <> 'CANCELLED' AND""" + scope("b") + " GROUP BY 1, 2", p);

        List<Map<String, Object>> branches = jdbc.jdbc().queryForList("""
                SELECT br.id, br.name, COUNT(b.id) FILTER (WHERE b.status <> 'CANCELLED') AS bookings,
                       COALESCE(SUM(b.total_price) FILTER (WHERE b.status = 'COMPLETED'), 0) AS earned,
                       COUNT(b.id) FILTER (WHERE b.status = 'NO_SHOW') AS no_shows
                  FROM branches br
                  JOIN businesses bz ON bz.id = br.business_id
                  LEFT JOIN bookings b ON b.branch_id = br.id AND""" + scope("b") + """
                 WHERE br.business_id = :b AND br.deleted_at IS NULL
                 GROUP BY br.id, br.name ORDER BY earned DESC, bookings DESC
                """, p);

        List<Map<String, Object>> methods = jdbc.jdbc().queryForList("""
                SELECT r.method_type AS method, COUNT(*) AS payments, COALESCE(SUM(r.amount), 0) AS amount
                  FROM booking_payment_records r JOIN bookings b ON b.id = r.booking_id
                 WHERE r.status = 'CONFIRMED' AND""" + scope("b") + " GROUP BY r.method_type ORDER BY amount DESC", p);

        Map<String, Object> walkIns = jdbc.jdbc().queryForMap("""
                SELECT COUNT(*) AS total, COUNT(*) FILTER (WHERE status IN ('DONE', 'SERVED', 'COMPLETED')) AS served,
                       COALESCE(AVG(EXTRACT(EPOCH FROM (called_at - created_at)) / 60) FILTER (WHERE called_at IS NOT NULL), 0) AS avg_wait
                  FROM queue_entries WHERE business_id = :b AND queue_date >= CAST(:from AS date) AND queue_date < CAST(:toEx AS date)
                """, p);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("period", period(f));
        out.put("kpis", kpis(f));
        out.put("previous", kpis(f.previous()));
        out.put("bucket", bucket);
        out.put("trend", camel(trend));
        out.put("status", camel(status));
        out.put("heatmap", camel(heat));
        out.put("branches", camel(branches));
        out.put("paymentMethods", camel(methods));
        out.put("walkIns", camel(List.of(walkIns)).get(0));
        return out;
    }

    // ------------------------------------------------------------------ team

    public Map<String, Object> team(Filters f) {
        MapSqlParameterSource p = params(f);
        // Per staff member: bookings they worked on (via booking items) and the value of their own items.
        List<Map<String, Object>> rows = jdbc.jdbc().queryForList("""
                SELECT st.id, st.display_name AS name, st.designation, st.is_active AS active, br.name AS branch,
                       COUNT(DISTINCT b.id) FILTER (WHERE b.status <> 'CANCELLED') AS bookings,
                       COUNT(DISTINCT b.id) FILTER (WHERE b.status = 'COMPLETED') AS completed,
                       COUNT(DISTINCT b.id) FILTER (WHERE b.status = 'NO_SHOW') AS no_shows,
                       COUNT(DISTINCT b.id) FILTER (WHERE b.status = 'CANCELLED') AS cancelled,
                       COUNT(DISTINCT b.id) FILTER (WHERE b.status IN ('PENDING', 'CONFIRMED', 'IN_PROGRESS', 'RESCHEDULED')) AS upcoming,
                       COALESCE(SUM(COALESCE(i.line_total, i.unit_price, 0)) FILTER (WHERE b.status = 'COMPLETED'), 0) AS earned,
                       COALESCE(SUM(EXTRACT(EPOCH FROM (i.end_time - i.start_time)) / 60)
                                FILTER (WHERE b.status NOT IN ('CANCELLED', 'NO_SHOW')), 0) AS booked_minutes,
                       COUNT(DISTINCT b.customer_user_id) FILTER (WHERE b.status <> 'CANCELLED') AS customers,
                       (SELECT ROUND(AVG(rv.rating)::numeric, 1) FROM reviews rv JOIN booking_items ri ON ri.booking_id = rv.booking_id
                         JOIN bookings rb ON rb.id = rv.booking_id
                         WHERE ri.staff_id = st.id AND rv.deleted_at IS NULL AND rb.booking_time >= :from AND rb.booking_time < :toEx) AS rating,
                       (SELECT s2.name FROM booking_items i2 JOIN bookings b2 ON b2.id = i2.booking_id JOIN services s2 ON s2.id = i2.service_id
                         WHERE i2.staff_id = st.id AND b2.status <> 'CANCELLED' AND b2.booking_time >= :from AND b2.booking_time < :toEx
                         GROUP BY s2.name ORDER BY COUNT(*) DESC LIMIT 1) AS top_service
                  FROM staff st
                  JOIN branches br ON br.id = st.branch_id
                  LEFT JOIN booking_items i ON i.staff_id = st.id
                  LEFT JOIN bookings b ON b.id = i.booking_id AND""" + scope("b") + """
                 WHERE br.business_id = :b AND st.deleted_at IS NULL
                   AND (CAST(:branch AS BIGINT) IS NULL OR st.branch_id = :branch)
                   AND (CAST(:staff AS BIGINT) IS NULL OR st.id = :staff)
                 GROUP BY st.id, st.display_name, st.designation, st.is_active, br.name
                 ORDER BY earned DESC, bookings DESC, st.display_name
                """, p);
        BigDecimal total = rows.stream().map(r -> dec(r.get("earned"))).reduce(BigDecimal.ZERO, BigDecimal::add);
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            Map<String, Object> m = camelRow(r);
            long completed = num(r.get("completed"));
            long noShows = num(r.get("no_shows"));
            m.put("bookedHours", dec(r.get("booked_minutes")).divide(BigDecimal.valueOf(60), 1, RoundingMode.HALF_UP));
            m.remove("bookedMinutes");
            m.put("noShowRate", pct(noShows, completed + noShows));
            m.put("share", total.signum() == 0 ? BigDecimal.ZERO
                    : dec(r.get("earned")).multiply(BigDecimal.valueOf(100)).divide(total, 1, RoundingMode.HALF_UP));
            m.put("averageValue", completed == 0 ? BigDecimal.ZERO
                    : dec(r.get("earned")).divide(BigDecimal.valueOf(completed), 0, RoundingMode.HALF_UP));
            out.add(m);
        }
        Map<String, Object> res = new LinkedHashMap<>();
        res.put("period", period(f));
        res.put("staff", out);
        res.put("totalEarned", total);
        return res;
    }

    // ------------------------------------------------------------------ customers & services

    public Map<String, Object> customers(Filters f) {
        MapSqlParameterSource p = params(f);
        List<Map<String, Object>> services = jdbc.jdbc().queryForList("""
                SELECT s.id, s.name, s.base_price AS list_price,
                       COUNT(DISTINCT b.id) FILTER (WHERE b.status <> 'CANCELLED') AS bookings,
                       COUNT(DISTINCT b.id) FILTER (WHERE b.status = 'COMPLETED') AS completed,
                       COUNT(DISTINCT b.id) FILTER (WHERE b.status = 'CANCELLED') AS cancelled,
                       COALESCE(SUM(COALESCE(i.line_total, i.unit_price, 0)) FILTER (WHERE b.status = 'COMPLETED'), 0) AS earned,
                       COUNT(DISTINCT b.customer_user_id) AS customers
                  FROM services s
                  LEFT JOIN booking_items i ON i.service_id = s.id
                  LEFT JOIN bookings b ON b.id = i.booking_id AND""" + scope("b") + """
                 WHERE s.business_id = :b AND s.deleted_at IS NULL
                   AND (CAST(:service AS BIGINT) IS NULL OR s.id = :service)
                 GROUP BY s.id, s.name, s.base_price
                 ORDER BY earned DESC, bookings DESC, s.name
                """, p);

        List<Map<String, Object>> top = jdbc.jdbc().queryForList("""
                SELECT u.id, TRIM(COALESCE(u.first_name, '') || ' ' || COALESCE(u.last_name, '')) AS name, u.email,
                       COUNT(*) FILTER (WHERE b.status = 'COMPLETED') AS visits,
                       COUNT(*) FILTER (WHERE b.status = 'NO_SHOW') AS no_shows,
                       COALESCE(SUM(b.total_price) FILTER (WHERE b.status = 'COMPLETED'), 0) AS spend,
                       MAX(b.booking_time) FILTER (WHERE b.status = 'COMPLETED') AS last_visit
                  FROM bookings b JOIN users u ON u.id = b.customer_user_id
                 WHERE""" + scope("b") + """
                 GROUP BY u.id, u.first_name, u.last_name, u.email
                 ORDER BY spend DESC, visits DESC LIMIT 10
                """, p);

        // Lapsed regulars across all time (not the period): visited before, nothing for 60+ days, nothing booked.
        List<Map<String, Object>> atRisk = jdbc.jdbc().queryForList("""
                SELECT u.id, TRIM(COALESCE(u.first_name, '') || ' ' || COALESCE(u.last_name, '')) AS name, u.email,
                       u.phone_number AS phone, COUNT(*) AS visits, COALESCE(SUM(b.total_price), 0) AS spend,
                       MAX(b.booking_time) AS last_visit
                  FROM bookings b JOIN users u ON u.id = b.customer_user_id
                 WHERE b.business_id = :b AND b.deleted_at IS NULL AND b.status = 'COMPLETED'
                   AND (CAST(:branch AS BIGINT) IS NULL OR b.branch_id = :branch)
                   AND NOT EXISTS (SELECT 1 FROM bookings n WHERE n.business_id = :b AND n.customer_user_id = u.id
                                     AND n.deleted_at IS NULL AND n.status IN ('PENDING', 'CONFIRMED', 'RESCHEDULED')
                                     AND n.booking_time >= now())
                 GROUP BY u.id, u.first_name, u.last_name, u.email, u.phone_number
                HAVING MAX(b.booking_time) < now() - INTERVAL '60 days'
                 ORDER BY spend DESC LIMIT 10
                """, p);

        Map<String, Object> loyalty = jdbc.jdbc().queryForMap("""
                SELECT COUNT(*) AS customers, COUNT(*) FILTER (WHERE visits >= 2) AS repeat_customers,
                       COALESCE(AVG(visits), 0) AS avg_visits
                  FROM (SELECT b.customer_user_id, COUNT(*) AS visits FROM bookings b
                         WHERE b.customer_user_id IS NOT NULL AND b.status = 'COMPLETED' AND""" + scope("b") + """
                         GROUP BY b.customer_user_id) c
                """, p);

        List<Map<String, Object>> ratings = jdbc.jdbc().queryForList("""
                SELECT r AS stars, COUNT(rv.id) AS count
                  FROM generate_series(1, 5) r
                  LEFT JOIN reviews rv ON rv.rating = r AND rv.deleted_at IS NULL
                       AND EXISTS (SELECT 1 FROM bookings b WHERE b.id = rv.booking_id AND""" + scope("b") + """
                 ) GROUP BY r ORDER BY r DESC
                """, p);

        List<Map<String, Object>> latest = jdbc.jdbc().queryForList("""
                SELECT rv.id, rv.rating, rv.comment, rv.created_at, rv.owner_reply IS NOT NULL AS replied,
                       TRIM(COALESCE(u.first_name, '') || ' ' || LEFT(COALESCE(u.last_name, ''), 1)) AS customer
                  FROM reviews rv JOIN bookings b ON b.id = rv.booking_id LEFT JOIN users u ON u.id = rv.customer_user_id
                 WHERE rv.deleted_at IS NULL AND""" + scope("b") + " ORDER BY rv.created_at DESC LIMIT 6", p);

        long cust = num(loyalty.get("customers"));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("period", period(f));
        out.put("kpis", kpis(f));
        out.put("repeatRate", pct(num(loyalty.get("repeat_customers")), cust));
        out.put("averageVisits", dec(loyalty.get("avg_visits")).setScale(1, RoundingMode.HALF_UP));
        out.put("services", camel(services));
        out.put("topCustomers", camel(top));
        out.put("atRisk", camel(atRisk));
        out.put("ratings", camel(ratings));
        out.put("latestReviews", camel(latest));
        return out;
    }

    /** Dropdown options for the filter bar. */
    public Map<String, Object> options(Long businessId) {
        MapSqlParameterSource p = jdbc.params().addValue("b", businessId);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("branches", camel(jdbc.jdbc().queryForList(
                "SELECT id, name FROM branches WHERE business_id = :b AND deleted_at IS NULL ORDER BY sort_order, name", p)));
        out.put("staff", camel(jdbc.jdbc().queryForList("""
                SELECT st.id, st.display_name AS name, st.branch_id FROM staff st JOIN branches br ON br.id = st.branch_id
                 WHERE br.business_id = :b AND st.deleted_at IS NULL ORDER BY st.display_name
                """, p)));
        out.put("services", camel(jdbc.jdbc().queryForList(
                "SELECT id, name FROM services WHERE business_id = :b AND deleted_at IS NULL ORDER BY name", p)));
        out.put("currency", jdbc.jdbc().queryForList("""
                SELECT COALESCE(o.default_currency, 'PKR') FROM businesses bz JOIN organizations o ON o.id = bz.organization_id
                 WHERE bz.id = :b
                """, p, String.class).stream().findFirst().orElse("PKR"));
        return out;
    }

    // ------------------------------------------------------------------ helpers

    private static Map<String, Object> period(Filters f) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("from", f.from().toString());
        m.put("to", f.to().toString());
        m.put("days", f.days());
        m.put("previousFrom", f.previous().from().toString());
        m.put("previousTo", f.previous().to().toString());
        return m;
    }

    private static BigDecimal pct(long part, long whole) {
        return whole == 0 ? BigDecimal.ZERO
                : BigDecimal.valueOf(100.0 * part / whole).setScale(1, RoundingMode.HALF_UP);
    }

    private static long num(Object v) {
        return v instanceof Number n ? n.longValue() : 0L;
    }

    private static BigDecimal dec(Object v) {
        if (v instanceof BigDecimal d) return d;
        if (v instanceof Number n) return BigDecimal.valueOf(n.doubleValue());
        return BigDecimal.ZERO;
    }

    private static List<Map<String, Object>> camel(List<Map<String, Object>> rows) {
        List<Map<String, Object>> out = new ArrayList<>(rows.size());
        rows.forEach(r -> out.add(camelRow(r)));
        return out;
    }

    private static Map<String, Object> camelRow(Map<String, Object> row) {
        Map<String, Object> out = new LinkedHashMap<>();
        row.forEach((k, v) -> {
            StringBuilder sb = new StringBuilder();
            boolean up = false;
            for (char c : k.toCharArray()) {
                if (c == '_') up = true;
                else { sb.append(up ? Character.toUpperCase(c) : c); up = false; }
            }
            out.put(sb.toString(), v);
        });
        return out;
    }
}
