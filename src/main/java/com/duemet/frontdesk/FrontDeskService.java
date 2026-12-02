package com.duemet.frontdesk;

import com.duemet.booking.model.Booking;
import com.duemet.booking.repository.BookingRepository;
import com.duemet.booking.services.BookingPolicyService;
import com.duemet.identity.model.User;
import com.duemet.identity.repository.UserRepository;
import com.duemet.shared.exception.BookingConflictException;
import com.duemet.shared.jdbc.JdbcSupport;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * The day at the front desk: online bookings and walk-ins on one board, check-in, starting and finishing
 * visits, smart placement of walk-ins between bookings, and the self-service queue.
 */
@Service
public class FrontDeskService {

    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("h:mm a", Locale.ENGLISH);

    private final OpsSupport ops;
    private final JdbcSupport jdbc;
    private final DayPlanner planner;
    private final BookingRepository bookingRepository;
    private final BookingPolicyService policyService;
    private final UserRepository userRepository;
    private final com.duemet.organization.services.BookingQuotaService bookingQuota;

    public FrontDeskService(OpsSupport ops, DayPlanner planner, BookingRepository bookingRepository,
                            BookingPolicyService policyService, UserRepository userRepository,
                            com.duemet.organization.services.BookingQuotaService bookingQuota) {
        this.bookingQuota = bookingQuota;
        this.ops = ops;
        this.jdbc = ops.jdbc();
        this.planner = planner;
        this.bookingRepository = bookingRepository;
        this.policyService = policyService;
        this.userRepository = userRepository;
    }

    // ------------------------------------------------------------------ board

    public Map<String, Object> board(Long businessId, Long branchId, LocalDate requestedDate) {
        Long branch = branchId == null ? null : ops.branchOrDefault(businessId, branchId);
        LocalDateTime now = ops.now(businessId, branch == null ? ops.branchOrDefault(businessId, null) : branch);
        LocalDate date = requestedDate == null ? now.toLocalDate() : requestedDate;
        boolean isToday = date.equals(now.toLocalDate());
        OpsSupport.Settings settings = ops.settings(businessId);

        List<Map<String, Object>> rows = jdbc.jdbc().queryForList("""
                SELECT b.id, b.public_code, b.status, b.booking_time, b.end_time, b.source, b.payment_status,
                       b.payment_method, b.total_price, b.currency, b.checked_in_at, b.started_at, b.completed_at,
                       b.attendance_reply, b.client_notes, b.branch_id, b.customer_user_id,
                       COALESCE(NULLIF(TRIM(CONCAT(u.first_name, ' ', u.last_name)), ''), b.guest_name, 'Guest') AS customer_name,
                       COALESCE(u.phone_number, b.guest_phone) AS phone, u.email,
                       i.service_id, sv.name AS service_name, i.staff_id, st.display_name AS staff_name,
                       q.ticket_number, t.amount AS tip,
                       CASE WHEN b.customer_user_id IS NULL THEN 0 ELSE (SELECT COUNT(*) FROM booking_incidents x
                            WHERE x.customer_user_id = b.customer_user_id AND x.business_id = :b AND x.kind = 'NO_SHOW') END AS no_shows,
                       CASE WHEN b.customer_user_id IS NULL THEN 0 ELSE (SELECT COUNT(*) FROM bookings p
                            WHERE p.customer_user_id = b.customer_user_id AND p.business_id = :b AND p.status = 'COMPLETED'
                              AND p.deleted_at IS NULL) END AS visits,
                       (SELECT string_agg(n.note, ' · ' ORDER BY n.created_at) FROM customer_business_notes n
                         WHERE n.business_id = :b AND n.customer_user_id = b.customer_user_id AND n.is_alert) AS alerts
                FROM bookings b
                LEFT JOIN users u ON u.id = b.customer_user_id
                LEFT JOIN LATERAL (SELECT service_id, staff_id FROM booking_items WHERE booking_id = b.id
                                   ORDER BY sort_order, id LIMIT 1) i ON TRUE
                LEFT JOIN services sv ON sv.id = i.service_id
                LEFT JOIN staff st ON st.id = i.staff_id
                LEFT JOIN queue_entries q ON q.booking_id = b.id
                LEFT JOIN booking_tips t ON t.booking_id = b.id
                WHERE b.deleted_at IS NULL
                  AND b.branch_id IN (SELECT id FROM branches WHERE business_id = :b)
                  AND (CAST(:br AS BIGINT) IS NULL OR b.branch_id = :br)
                  AND b.booking_time >= :d AND b.booking_time < :d1
                ORDER BY b.booking_time, b.id
                """, jdbc.params().addValue("b", businessId).addValue("br", branch)
                .addValue("d", Timestamp.valueOf(date.atStartOfDay()))
                .addValue("d1", Timestamp.valueOf(date.plusDays(1).atStartOfDay())));

        List<Map<String, Object>> visits = new ArrayList<>();
        int expected = 0, arrived = 0, inService = 0, done = 0, noShows = 0, cancelled = 0, late = 0, unconfirmed = 0;
        BigDecimal revenue = BigDecimal.ZERO;
        for (Map<String, Object> r : rows) {
            Map<String, Object> v = visit(r);
            String status = (String) r.get("status");
            LocalDateTime start = ((Timestamp) r.get("booking_time")).toLocalDateTime();
            String stage;
            switch (status) {
                case "COMPLETED" -> { stage = "DONE"; done++; if (r.get("total_price") != null) revenue = revenue.add((BigDecimal) r.get("total_price")); }
                case "IN_PROGRESS" -> { stage = "IN_SERVICE"; inService++; }
                case "CANCELLED" -> { stage = "CANCELLED"; cancelled++; }
                case "NO_SHOW" -> { stage = "NO_SHOW"; noShows++; }
                default -> {
                    if (r.get("checked_in_at") != null) { stage = "ARRIVED"; arrived++; }
                    else { stage = "EXPECTED"; expected++; }
                }
            }
            v.put("stage", stage);
            if ("EXPECTED".equals(stage) && isToday) {
                long lateBy = Duration.between(start, now).toMinutes();
                if (lateBy > 0) v.put("lateMinutes", lateBy);
                if (lateBy > settings.lateGraceMinutes()) { v.put("late", true); late++; }
                long startsIn = Duration.between(now, start).toMinutes();
                if (startsIn >= 0) v.put("startsInMinutes", startsIn);
            }
            if ("EXPECTED".equals(stage) && r.get("attendance_reply") == null && "CONFIRMED".equals(status)) unconfirmed++;
            if ("IN_SERVICE".equals(stage) && r.get("started_at") != null) {
                v.put("runningMinutes", Duration.between(toLocal(r.get("started_at"), businessId, branch), now).toMinutes());
            }
            visits.add(v);
        }

        // Staff lanes and the walk-in plan.
        List<DayPlanner.StaffDay> days = planner.build(businessId, branch, date, now);
        Map<Long, Boolean> clockedIn = clockedIn(days);
        List<Map<String, Object>> lanes = new ArrayList<>();
        for (DayPlanner.StaffDay d : days) {
            Map<String, Object> lane = new LinkedHashMap<>();
            lane.put("staffId", d.staffId);
            lane.put("name", d.name);
            lane.put("designation", d.designation);
            lane.put("branchId", d.branchId);
            lane.put("off", d.off);
            lane.put("offReason", d.offReason);
            lane.put("windows", d.windows.stream().map(FrontDeskService::span).toList());
            lane.put("breaks", d.breaks.stream().map(FrontDeskService::span).toList());
            lane.put("clockedIn", clockedIn.getOrDefault(d.staffId, false));
            int work = d.workingMinutes();
            lane.put("utilisation", work == 0 ? 0 : Math.min(100, Math.round(d.bookedMinutes() * 100f / work)));
            if (isToday) {
                DayPlanner.Span cur = d.current(now);
                if (d.off) lane.put("state", "OFF");
                else if (cur != null) { lane.put("state", "BUSY"); lane.put("busyUntil", cur.end().toString()); }
                else if (d.working(now)) {
                    lane.put("state", "FREE");
                    DayPlanner.Span next = d.nextBlock(now);
                    LocalDateTime windowEnd = d.windows.stream().filter(w -> w.end().isAfter(now))
                            .map(DayPlanner.Span::end).min(LocalDateTime::compareTo).orElse(now);
                    LocalDateTime freeUntil = next != null && next.start().isBefore(windowEnd) ? next.start() : windowEnd;
                    lane.put("freeMinutes", Duration.between(now, freeUntil).toMinutes());
                } else {
                    boolean onBreak = d.breaks.stream().anyMatch(b -> !b.start().isAfter(now) && b.end().isAfter(now));
                    lane.put("state", onBreak ? "BREAK" : "OUT_OF_HOURS");
                }
            }
            lanes.add(lane);
        }
        // Planned after the lanes so reserved queue time doesn't show as booked time.
        List<Map<String, Object>> queue = isToday ? planQueue(businessId, branch, days, now) : List.of();
        for (Map<String, Object> lane : lanes) {
            long id = ((Number) lane.get("staffId")).longValue();
            lane.put("queued", queue.stream().filter(q -> q.get("suggestedStaffId") != null
                    && ((Number) q.get("suggestedStaffId")).longValue() == id).count());
        }

        long waiting = queue.stream().filter(q -> "WAITING".equals(q.get("status"))).count();
        Map<String, Object> stats = new LinkedHashMap<>();
        stats.put("expected", expected);
        stats.put("arrived", arrived);
        stats.put("inService", inService);
        stats.put("done", done);
        stats.put("noShows", noShows);
        stats.put("cancelled", cancelled);
        stats.put("late", late);
        stats.put("unconfirmed", unconfirmed);
        stats.put("walkInsWaiting", waiting);
        stats.put("walkInsToday", visits.stream().filter(v -> "WALK_IN".equals(v.get("source"))).count() + waiting);
        stats.put("revenue", revenue);
        stats.put("staffWorking", days.stream().filter(d -> !d.off).count());
        stats.put("staffTotal", days.size());

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("date", date.toString());
        out.put("now", now.toString());
        out.put("isToday", isToday);
        out.put("branchId", branch);
        out.put("branches", ops.branches(businessId));
        out.put("settings", settings.toMap());
        out.put("stats", stats);
        out.put("visits", visits);
        out.put("queue", queue);
        out.put("lanes", lanes);
        out.put("services", jdbc.jdbc().queryForList("""
                SELECT id, name, COALESCE(NULLIF(duration_minutes, 0), estimated_duration_minutes, 20) AS minutes, base_price, currency
                FROM services WHERE business_id = :b AND deleted_at IS NULL AND COALESCE(is_active, TRUE)
                  AND COALESCE(requires_quote, FALSE) = FALSE
                ORDER BY sort_order NULLS LAST, name
                """, Map.of("b", businessId)));
        return out;
    }

    private LocalDateTime toLocal(Object ts, Long businessId, Long branchId) {
        // TIMESTAMPTZ columns: convert the instant into the branch's wall-clock time.
        return ((Timestamp) ts).toInstant().atZone(ops.zone(businessId, branchId)).toLocalDateTime();
    }

    private Map<Long, Boolean> clockedIn(List<DayPlanner.StaffDay> days) {
        Map<Long, Boolean> out = new HashMap<>();
        if (days.isEmpty()) return out;
        List<Long> ids = jdbc.jdbc().queryForList(
                "SELECT staff_id FROM staff_attendance WHERE clock_out_at IS NULL AND staff_id IN (:ids)",
                Map.of("ids", days.stream().map(d -> d.staffId).toList()), Long.class);
        ids.forEach(id -> out.put(id, true));
        return out;
    }

    private static Map<String, Object> span(DayPlanner.Span s) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("start", s.start().toString());
        m.put("end", s.end().toString());
        return m;
    }

    private static Map<String, Object> visit(Map<String, Object> r) {
        Map<String, Object> v = new LinkedHashMap<>();
        v.put("id", r.get("id"));
        v.put("code", r.get("public_code"));
        v.put("status", r.get("status"));
        v.put("start", ((Timestamp) r.get("booking_time")).toLocalDateTime().toString());
        v.put("end", ((Timestamp) r.get("end_time")).toLocalDateTime().toString());
        v.put("source", r.get("source"));
        v.put("walkIn", "WALK_IN".equals(r.get("source")));
        v.put("ticket", r.get("ticket_number"));
        v.put("paymentStatus", r.get("payment_status"));
        v.put("paymentMethod", r.get("payment_method"));
        v.put("price", r.get("total_price"));
        v.put("currency", r.get("currency"));
        v.put("checkedInAt", r.get("checked_in_at"));
        v.put("startedAt", r.get("started_at"));
        v.put("completedAt", r.get("completed_at"));
        v.put("attendance", r.get("attendance_reply"));
        v.put("notes", r.get("client_notes"));
        v.put("branchId", r.get("branch_id"));
        v.put("customerId", r.get("customer_user_id"));
        v.put("customerName", r.get("customer_name"));
        v.put("phone", r.get("phone"));
        v.put("serviceId", r.get("service_id"));
        v.put("serviceName", r.get("service_name"));
        v.put("staffId", r.get("staff_id"));
        v.put("staffName", r.get("staff_name"));
        v.put("tip", r.get("tip"));
        long visits = ((Number) r.get("visits")).longValue();
        long noShows = ((Number) r.get("no_shows")).longValue();
        v.put("visits", visits);
        v.put("noShows", noShows);
        v.put("firstVisit", r.get("customer_user_id") != null && visits == 0);
        v.put("alerts", r.get("alerts"));
        return OpsSupport.local(v);
    }

    // ------------------------------------------------------------------ walk-in planning

    /** Today's waiting walk-ins, each placed on the staff member who can take them soonest. */
    private List<Map<String, Object>> planQueue(Long businessId, Long branchId, List<DayPlanner.StaffDay> days, LocalDateTime now) {
        List<Map<String, Object>> entries = jdbc.jdbc().queryForList("""
                SELECT q.id, q.ticket_number, q.customer_name, q.phone, q.service_id, s.name AS service_name,
                       q.preferred_staff_id, ps.display_name AS preferred_staff_name, q.status, q.source, q.note,
                       q.created_at, q.branch_id
                FROM queue_entries q
                LEFT JOIN services s ON s.id = q.service_id
                LEFT JOIN staff ps ON ps.id = q.preferred_staff_id
                WHERE q.business_id = :b AND q.queue_date = :d AND q.status = 'WAITING'
                  AND (CAST(:br AS BIGINT) IS NULL OR q.branch_id IS NULL OR q.branch_id = :br)
                ORDER BY q.ticket_number
                """, jdbc.params().addValue("b", businessId).addValue("d", now.toLocalDate()).addValue("br", branchId));
        LocalDateTime from = roundUp(now);
        List<Map<String, Object>> out = new ArrayList<>();
        int position = 0;
        for (Map<String, Object> e : entries) {
            Map<String, Object> m = new LinkedHashMap<>(e);
            Long serviceId = e.get("service_id") == null ? null : ((Number) e.get("service_id")).longValue();
            Long preferred = e.get("preferred_staff_id") == null ? null : ((Number) e.get("preferred_staff_id")).longValue();
            int minutes = planner.serviceMinutes(serviceId);
            DayPlanner.Placement p = planner.place(days, serviceId, preferred, from, minutes);
            m.put("position", ++position);
            m.put("minutes", minutes);
            m.put("waitedMinutes", Math.max(0, Duration.between(
                    ((Timestamp) e.get("created_at")).toInstant().atZone(ops.zone(businessId, branchId)).toLocalDateTime(), now).toMinutes()));
            if (p != null) {
                m.put("suggestedStaffId", p.staffId());
                m.put("suggestedStaffName", p.staffName());
                m.put("estimatedStart", p.start().toString());
                m.put("estimatedWaitMinutes", Math.max(0, Duration.between(now, p.start()).toMinutes()));
                // Reserve the time so the next person in line is placed after this one.
                days.stream().filter(d -> d.staffId == p.staffId()).findFirst()
                        .ifPresent(d -> d.busy.add(new DayPlanner.Span(p.start(), p.end(), "QUEUE", null)));
            }
            out.add(OpsSupport.local(m));
        }
        return out;
    }

    /** Who could take a new walk-in and when, best first, without adding them. */
    public Map<String, Object> suggest(Long businessId, Long branchId, Long serviceId, Long preferredStaffId) {
        Long branch = ops.branchOrDefault(businessId, branchId);
        LocalDateTime now = ops.now(businessId, branch);
        List<DayPlanner.StaffDay> days = planner.build(businessId, branchId == null ? null : branch, now.toLocalDate(), now);
        planQueue(businessId, branchId == null ? null : branch, days, now); // people already waiting go first
        int minutes = planner.serviceMinutes(serviceId);
        List<Long> eligible = planner.eligibleStaff(serviceId);
        LocalDateTime from = roundUp(now);
        List<Map<String, Object>> options = new ArrayList<>();
        for (DayPlanner.StaffDay d : days) {
            if (!eligible.isEmpty() && !eligible.contains(d.staffId)) continue;
            if (preferredStaffId != null && d.staffId != preferredStaffId) continue;
            Map<String, Object> o = new LinkedHashMap<>();
            o.put("staffId", d.staffId);
            o.put("name", d.name);
            LocalDateTime start = d.earliest(from, minutes);
            if (start == null) {
                o.put("available", false);
                o.put("reason", d.off ? d.offReason : "No gap of " + minutes + " min left today");
            } else {
                o.put("available", true);
                o.put("start", start.toString());
                o.put("waitMinutes", Math.max(0, Duration.between(now, start).toMinutes()));
                DayPlanner.Span nextBlock = d.nextBlock(now);
                if (d.working(now) && d.current(now) == null && nextBlock != null && start.isAfter(from)
                        && Duration.between(from, nextBlock.start()).toMinutes() > 0) {
                    o.put("note", "Free now, but only " + Duration.between(from, nextBlock.start()).toMinutes()
                            + " min before " + ("BREAK".equals(nextBlock.kind()) ? "a break" : "the next booking")
                            + " at " + nextBlock.start().format(TIME) + ".");
                }
            }
            options.add(o);
        }
        options.sort((a, b) -> {
            boolean av = Boolean.TRUE.equals(a.get("available")), bv = Boolean.TRUE.equals(b.get("available"));
            if (av != bv) return av ? -1 : 1;
            if (!av) return 0;
            return ((String) a.get("start")).compareTo((String) b.get("start"));
        });
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("minutes", minutes);
        out.put("options", options);
        return out;
    }

    private static LocalDateTime roundUp(LocalDateTime t) {
        int m = t.getMinute() % 5;
        return m == 0 ? t : t.plusMinutes(5 - m);
    }

    @Transactional
    public Map<String, Object> addWalkIn(Long businessId, Long branchId, String name, String phone, Long serviceId,
                                         Long preferredStaffId, String note, String source) {
        String cleanName = name == null ? "" : name.trim();
        if (cleanName.isEmpty() || cleanName.length() > 120) {
            throw new IllegalArgumentException("Enter the customer's name (up to 120 characters).");
        }
        Long branch = ops.branchOrDefault(businessId, branchId);
        if (serviceId != null && !jdbc.exists("SELECT COUNT(*) FROM services WHERE id = :s AND business_id = :b AND deleted_at IS NULL",
                jdbc.params().addValue("s", serviceId).addValue("b", businessId))) {
            throw new IllegalArgumentException("Choose one of your own services.");
        }
        if (preferredStaffId != null) ops.requireStaff(businessId, preferredStaffId);
        LocalDate today = ops.now(businessId, branch).toLocalDate();
        jdbc.count("SELECT COUNT(*) FROM (SELECT pg_advisory_xact_lock(hashtext(:k))) l",
                jdbc.params().addValue("k", "queue:" + businessId + ":" + today));
        String token = OpsSupport.token();
        Long id = jdbc.insert("""
                INSERT INTO queue_entries (business_id, branch_id, queue_date, ticket_number, customer_name, phone,
                                           service_id, preferred_staff_id, note, source, public_token)
                VALUES (:b, :br, :d,
                        (SELECT COALESCE(MAX(ticket_number), 0) + 1 FROM queue_entries WHERE business_id = :b AND queue_date = :d),
                        :name, :phone, :service, :staff, :note, :source, :token)
                """, jdbc.params().addValue("b", businessId).addValue("br", branch).addValue("d", today)
                .addValue("name", cleanName)
                .addValue("phone", phone == null || phone.isBlank() ? null : phone.trim())
                .addValue("service", serviceId).addValue("staff", preferredStaffId)
                .addValue("note", note == null || note.isBlank() ? null : note.trim())
                .addValue("source", source).addValue("token", token));
        return jdbc.jdbc().queryForMap("SELECT id, ticket_number, public_token FROM queue_entries WHERE id = :id", Map.of("id", id));
    }

    /**
     * Seat a waiting walk-in now: creates a walk-in booking on the chosen (or best) staff member so the
     * time is blocked for online customers too, and moves the ticket to "serving".
     */
    @Transactional
    public Map<String, Object> seatWalkIn(Long businessId, Long entryId, Long staffId, Long serviceId, Long actorId) {
        Map<String, Object> entry = jdbc.findOne("""
                SELECT id, branch_id, customer_name, phone, service_id, preferred_staff_id, status, note
                FROM queue_entries WHERE id = :id AND business_id = :b FOR UPDATE
                """, jdbc.params().addValue("id", entryId).addValue("b", businessId), (rs, i) -> {
            Map<String, Object> m = new HashMap<>();
            m.put("branch_id", JdbcSupport.getLong(rs, "branch_id"));
            m.put("customer_name", rs.getString("customer_name"));
            m.put("phone", rs.getString("phone"));
            m.put("service_id", JdbcSupport.getLong(rs, "service_id"));
            m.put("preferred_staff_id", JdbcSupport.getLong(rs, "preferred_staff_id"));
            m.put("status", rs.getString("status"));
            m.put("note", rs.getString("note"));
            return m;
        }).orElseThrow(() -> new IllegalArgumentException("Walk-in ticket not found."));
        if (!"WAITING".equals(entry.get("status"))) {
            throw new IllegalStateException("This customer is no longer waiting.");
        }
        Long service = serviceId != null ? serviceId : (Long) entry.get("service_id");
        if (service == null) {
            throw new IllegalArgumentException("Choose the service before seating this customer.");
        }
        Map<String, Object> svc = jdbc.jdbc().queryForMap("""
                SELECT id, name, COALESCE(NULLIF(duration_minutes, 0), estimated_duration_minutes, 20) AS minutes,
                       COALESCE(base_price, 0) AS price, COALESCE(currency, 'PKR') AS currency
                FROM services WHERE id = :s AND business_id = :b
                """, Map.of("s", service, "b", businessId));
        Long branch = ops.branchOrDefault(businessId, (Long) entry.get("branch_id"));
        LocalDateTime now = ops.now(businessId, branch);
        int minutes = ((Number) svc.get("minutes")).intValue();
        List<DayPlanner.StaffDay> days = planner.build(businessId, branch, now.toLocalDate(), now);
        Long chosen = staffId != null ? staffId : (Long) entry.get("preferred_staff_id");
        DayPlanner.StaffDay day;
        if (chosen == null) {
            DayPlanner.Placement p = planner.place(days, service, null, now, minutes);
            if (p == null || p.start().isAfter(now.plusMinutes(5))) {
                throw new BookingConflictException("Nobody is free for " + minutes + " minutes right now"
                        + (p == null ? " today." : "; the earliest is " + p.staffName() + " at " + p.start().format(TIME) + "."));
            }
            chosen = p.staffId();
        }
        Long finalChosen = chosen;
        ops.requireStaff(businessId, chosen);
        day = days.stream().filter(d -> d.staffId == finalChosen).findFirst().orElse(null);
        LocalDateTime end = now.plusMinutes(minutes);
        if (day != null) {
            DayPlanner.Span clash = day.busy.stream().filter(s -> s.overlaps(now, end)).findFirst().orElse(null);
            if (clash != null) {
                throw new BookingConflictException(day.name + " is busy until " + clash.end().format(TIME)
                        + (clash.start().isAfter(now) ? " (a booking starts at " + clash.start().format(TIME) + ")" : "")
                        + ". Pick someone else or wait.");
            }
        }
        Map<String, Object> biz = jdbc.jdbc().queryForMap("SELECT organization_id FROM businesses WHERE id = :b", Map.of("b", businessId));
        Long bookingId;
        try {
            bookingId = jdbc.insert("""
                    INSERT INTO bookings (public_code, customer_user_id, organization_id, business_id, branch_id,
                        booking_time, end_time, status, total_price, currency, payment_status, payment_method,
                        client_notes, source, version, created_at, updated_at, guest_name, guest_phone,
                        checked_in_at, started_at)
                    VALUES (:code, NULL, :org, :b, :br, :start, :end, 'IN_PROGRESS', :price, :cur, 'UNPAID', 'VENUE',
                        :note, 'WALK_IN', 1, NOW(), NOW(), :name, :phone, NOW(), NOW())
                    """, jdbc.params().addValue("code", "TMP-" + System.nanoTime()).addValue("org", biz.get("organization_id"))
                    .addValue("b", businessId).addValue("br", branch)
                    .addValue("start", Timestamp.valueOf(now)).addValue("end", Timestamp.valueOf(end))
                    .addValue("price", svc.get("price")).addValue("cur", svc.get("currency"))
                    .addValue("note", entry.get("note")).addValue("name", entry.get("customer_name"))
                    .addValue("phone", entry.get("phone")));
            jdbc.update("UPDATE bookings SET public_code = :code WHERE id = :id",
                    jdbc.params().addValue("code", "HS" + String.format("%08d", bookingId)).addValue("id", bookingId));
            jdbc.update("""
                    INSERT INTO booking_items (booking_id, service_id, staff_id, start_time, end_time, unit_price,
                                               price_multiplier, line_total, sort_order)
                    VALUES (:bk, :s, :st, :start, :end, :price, 1, :price, 0)
                    """, jdbc.params().addValue("bk", bookingId).addValue("s", service).addValue("st", chosen)
                    .addValue("start", Timestamp.valueOf(now)).addValue("end", Timestamp.valueOf(end))
                    .addValue("price", svc.get("price")));
        } catch (DataIntegrityViolationException ex) {
            throw new BookingConflictException("That staff member already has a booking in this time. Pick someone else.");
        }
        jdbc.update("""
                UPDATE queue_entries SET status = 'SERVING', called_at = NOW(), booking_id = :bk, service_id = :s
                WHERE id = :id
                """, jdbc.params().addValue("bk", bookingId).addValue("s", service).addValue("id", entryId));
        history(bookingId, null, "IN_PROGRESS", actorId, "WALK_IN_SEATED");
        // Walk-ins count toward the monthly limit (never blocked: the customer is already at the counter).
        if (biz.get("organization_id") != null) {
            com.duemet.organization.model.Organization org = new com.duemet.organization.model.Organization();
            org.setId(((Number) biz.get("organization_id")).longValue());
            bookingQuota.afterBooking(org);
        }
        return Map.of("bookingId", bookingId, "staffId", chosen);
    }

    public void walkInLeft(Long businessId, Long entryId) {
        int n = jdbc.update("""
                UPDATE queue_entries SET status = 'LEFT', finished_at = NOW()
                WHERE id = :id AND business_id = :b AND status = 'WAITING'
                """, jdbc.params().addValue("id", entryId).addValue("b", businessId));
        if (n == 0) throw new IllegalStateException("This customer is no longer waiting.");
    }

    public void updateWalkIn(Long businessId, Long entryId, Long serviceId, Long preferredStaffId, boolean clearStaff) {
        if (serviceId != null && !jdbc.exists("SELECT COUNT(*) FROM services WHERE id = :s AND business_id = :b",
                jdbc.params().addValue("s", serviceId).addValue("b", businessId))) {
            throw new IllegalArgumentException("Choose one of your own services.");
        }
        if (preferredStaffId != null) ops.requireStaff(businessId, preferredStaffId);
        jdbc.update("""
                UPDATE queue_entries SET service_id = COALESCE(:s, service_id),
                       preferred_staff_id = CASE WHEN :clear THEN NULL ELSE COALESCE(:st, preferred_staff_id) END
                WHERE id = :id AND business_id = :b AND status = 'WAITING'
                """, jdbc.params().addValue("s", serviceId).addValue("st", preferredStaffId).addValue("clear", clearStaff)
                .addValue("id", entryId).addValue("b", businessId));
    }

    // ------------------------------------------------------------------ booking actions

    private Map<String, Object> requireBooking(Long businessId, Long bookingId) {
        List<Map<String, Object>> rows = jdbc.jdbc().queryForList("""
                SELECT b.id, b.status, b.checked_in_at, b.customer_user_id, b.booking_time, b.branch_id, b.public_code
                FROM bookings b JOIN branches br ON br.id = b.branch_id
                WHERE b.id = :id AND br.business_id = :b AND b.deleted_at IS NULL
                """, Map.of("id", bookingId, "b", businessId));
        if (rows.isEmpty()) throw new IllegalArgumentException("Booking not found at your business.");
        return rows.get(0);
    }

    public Map<String, Object> checkIn(Long businessId, Long bookingId, Long actorId) {
        Map<String, Object> b = requireBooking(businessId, bookingId);
        String status = (String) b.get("status");
        if (!"CONFIRMED".equals(status) && !"PENDING".equals(status)) {
            throw new IllegalStateException("Only upcoming bookings can be checked in.");
        }
        jdbc.update("UPDATE bookings SET checked_in_at = COALESCE(checked_in_at, NOW()), updated_at = NOW() WHERE id = :id",
                jdbc.params().addValue("id", bookingId));
        return Map.of("id", bookingId, "checkedIn", true);
    }

    public void undoCheckIn(Long businessId, Long bookingId) {
        requireBooking(businessId, bookingId);
        jdbc.update("UPDATE bookings SET checked_in_at = NULL WHERE id = :id AND status IN ('PENDING','CONFIRMED')",
                jdbc.params().addValue("id", bookingId));
    }

    /** Check in by the code printed on the booking ticket / QR. Today's bookings only. */
    public Map<String, Object> checkInByCode(Long businessId, String code, Long actorId) {
        String clean = code == null ? "" : code.trim().toUpperCase();
        if (clean.contains("/")) clean = clean.substring(clean.lastIndexOf('/') + 1);
        LocalDate today = ops.now(businessId, ops.branchOrDefault(businessId, null)).toLocalDate();
        List<Long> ids = jdbc.jdbc().queryForList("""
                SELECT b.id FROM bookings b JOIN branches br ON br.id = b.branch_id
                WHERE br.business_id = :b AND UPPER(b.public_code) = :c AND b.deleted_at IS NULL
                  AND b.booking_time >= :d AND b.booking_time < :d1
                """, jdbc.params().addValue("b", businessId).addValue("c", clean)
                .addValue("d", Timestamp.valueOf(today.atStartOfDay()))
                .addValue("d1", Timestamp.valueOf(today.plusDays(1).atStartOfDay())), Long.class);
        if (ids.isEmpty()) throw new IllegalArgumentException("No booking today with code " + clean + ".");
        return checkIn(businessId, ids.get(0), actorId);
    }

    @Transactional
    public void start(Long businessId, Long bookingId, Long actorId) {
        Map<String, Object> b = requireBooking(businessId, bookingId);
        String status = (String) b.get("status");
        if (!"CONFIRMED".equals(status) && !"PENDING".equals(status)) {
            throw new IllegalStateException("This booking can't be started (status " + status.toLowerCase() + ").");
        }
        jdbc.update("""
                UPDATE bookings SET status = 'IN_PROGRESS', started_at = NOW(),
                       checked_in_at = COALESCE(checked_in_at, NOW()), updated_at = NOW()
                WHERE id = :id
                """, jdbc.params().addValue("id", bookingId));
        history(bookingId, status, "IN_PROGRESS", actorId, "FRONT_DESK_START");
    }

    @Transactional
    public void complete(Long businessId, Long bookingId, BigDecimal tip, Long actorId) {
        Map<String, Object> b = requireBooking(businessId, bookingId);
        String status = (String) b.get("status");
        if (!"IN_PROGRESS".equals(status) && !"CONFIRMED".equals(status) && !"PENDING".equals(status)) {
            throw new IllegalStateException("This booking can't be finished (status " + status.toLowerCase() + ").");
        }
        jdbc.update("""
                UPDATE bookings SET status = 'COMPLETED', completed_at = NOW(),
                       started_at = COALESCE(started_at, NOW()), checked_in_at = COALESCE(checked_in_at, NOW()),
                       updated_at = NOW()
                WHERE id = :id
                """, jdbc.params().addValue("id", bookingId));
        // Free the rest of the slot if the visit finished early.
        // Item times are stored as branch wall-clock, so compare with the branch's "now", not the DB clock.
        LocalDateTime branchNow = ops.now(businessId, ((Number) b.get("branch_id")).longValue());
        jdbc.update("""
                UPDATE booking_items SET end_time = GREATEST(start_time, LEAST(end_time, :now))
                WHERE booking_id = :id
                """, jdbc.params().addValue("id", bookingId).addValue("now", Timestamp.valueOf(branchNow)));
        jdbc.update("UPDATE queue_entries SET status = 'DONE', finished_at = NOW() WHERE booking_id = :id AND status = 'SERVING'",
                jdbc.params().addValue("id", bookingId));
        history(bookingId, status, "COMPLETED", actorId, "FRONT_DESK_COMPLETE");
        if (tip != null && tip.signum() > 0) recordTip(businessId, bookingId, tip, actorId);
        Long customer = b.get("customer_user_id") == null ? null : ((Number) b.get("customer_user_id")).longValue();
        ops.notifyUser(customer, "BOOKING_COMPLETED", "Thanks for visiting",
                "Your visit (" + b.get("public_code") + ") is complete. We'd love a quick review.", bookingId);
    }

    public void recordTip(Long businessId, Long bookingId, BigDecimal tip, Long actorId) {
        requireBooking(businessId, bookingId);
        if (tip == null || tip.signum() < 0) throw new IllegalArgumentException("Enter a tip of zero or more.");
        jdbc.update("""
                INSERT INTO booking_tips (booking_id, staff_id, amount, recorded_by)
                VALUES (:id, (SELECT staff_id FROM booking_items WHERE booking_id = :id ORDER BY sort_order, id LIMIT 1), :amt, :u)
                ON CONFLICT (booking_id) DO UPDATE SET amount = EXCLUDED.amount, recorded_by = EXCLUDED.recorded_by
                """, jdbc.params().addValue("id", bookingId).addValue("amt", tip).addValue("u", actorId));
    }

    @Transactional
    public void noShow(Long businessId, Long bookingId, Long actorId) {
        requireBooking(businessId, bookingId);
        Booking booking = bookingRepository.findByIdWithDetails(bookingId)
                .orElseThrow(() -> new IllegalArgumentException("Booking not found."));
        User actor = actorId == null ? null : userRepository.findById(actorId).orElse(null);
        policyService.markNoShow(booking, actor);
        if (booking.getCustomerUser() != null) {
            ops.notifyUser(booking.getCustomerUser().getId(), "BOOKING_NO_SHOW", "Missed appointment",
                    "We marked booking " + booking.getPublicCode() + " as missed. Contact the business if this is wrong.", bookingId);
        }
    }

    /** Move a booking to another staff member. The database refuses it if they are already booked. */
    @Transactional
    public void reassign(Long businessId, Long bookingId, Long staffId, Long actorId) {
        Map<String, Object> b = requireBooking(businessId, bookingId);
        String status = (String) b.get("status");
        if (!List.of("PENDING", "CONFIRMED", "IN_PROGRESS").contains(status)) {
            throw new IllegalStateException("Only upcoming or running bookings can be moved.");
        }
        Map<String, Object> staff = ops.requireStaff(businessId, staffId);
        LocalDateTime start = ((Timestamp) b.get("booking_time")).toLocalDateTime();
        Long branch = ((Number) b.get("branch_id")).longValue();
        List<DayPlanner.StaffDay> days = planner.build(businessId, branch, start.toLocalDate(), ops.now(businessId, branch));
        DayPlanner.StaffDay day = days.stream().filter(d -> d.staffId == staffId).findFirst().orElse(null);
        if (day == null || day.off) {
            throw new IllegalStateException(staff.get("display_name") + " is not working that day.");
        }
        try {
            jdbc.update("UPDATE booking_items SET staff_id = :st WHERE booking_id = :id",
                    jdbc.params().addValue("st", staffId).addValue("id", bookingId));
        } catch (DataIntegrityViolationException ex) {
            throw new BookingConflictException(staff.get("display_name") + " already has a booking at that time.");
        }
        jdbc.update("UPDATE bookings SET updated_at = NOW() WHERE id = :id", jdbc.params().addValue("id", bookingId));
        ops.notifyStaff(staffId, "BOOKING_ASSIGNED", "Booking assigned to you",
                "You now have " + b.get("public_code") + " at " + start.format(TIME) + ".", bookingId);
    }

    private void history(Long bookingId, String from, String to, Long actorId, String reason) {
        jdbc.update("""
                INSERT INTO booking_status_history (booking_id, from_status, to_status, changed_by_user_id, reason)
                VALUES (:b, :f, :t, :u, :r)
                """, jdbc.params().addValue("b", bookingId).addValue("f", from).addValue("t", to)
                .addValue("u", actorId).addValue("r", reason));
    }

    // ------------------------------------------------------------------ customer alerts

    public void addAlert(Long businessId, Long customerId, String note, Long authorId) {
        String clean = note == null ? "" : note.trim();
        if (clean.isEmpty() || clean.length() > 300) throw new IllegalArgumentException("Write the alert (up to 300 characters).");
        if (!jdbc.exists("""
                SELECT COUNT(*) FROM bookings b JOIN branches br ON br.id = b.branch_id
                WHERE b.customer_user_id = :c AND br.business_id = :b
                """, jdbc.params().addValue("c", customerId).addValue("b", businessId))) {
            throw new IllegalArgumentException("This person is not one of your customers.");
        }
        jdbc.update("""
                INSERT INTO customer_business_notes (business_id, customer_user_id, author_user_id, note, is_alert)
                VALUES (:b, :c, :a, :n, TRUE)
                """, jdbc.params().addValue("b", businessId).addValue("c", customerId).addValue("a", authorId).addValue("n", clean));
    }

    public List<Map<String, Object>> alerts(Long businessId, Long customerId) {
        return OpsSupport.local(jdbc.jdbc().queryForList("""
                SELECT id, note, created_at FROM customer_business_notes
                WHERE business_id = :b AND customer_user_id = :c AND is_alert ORDER BY created_at
                """, Map.of("b", businessId, "c", customerId)));
    }

    public void removeAlert(Long businessId, Long noteId) {
        jdbc.update("DELETE FROM customer_business_notes WHERE id = :id AND business_id = :b AND is_alert",
                jdbc.params().addValue("id", noteId).addValue("b", businessId));
    }

    // ------------------------------------------------------------------ settings

    public void saveSettings(Long businessId, OpsSupport.Settings s) {
        if (s.lateGraceMinutes() < 0 || s.lateGraceMinutes() > 120) throw new IllegalArgumentException("Grace period must be 0-120 minutes.");
        if (s.lateClockInMinutes() < 0 || s.lateClockInMinutes() > 120) throw new IllegalArgumentException("Late clock-in limit must be 0-120 minutes.");
        jdbc.update("""
                INSERT INTO front_desk_settings (business_id, late_grace_minutes, auto_no_show, reminder_24h, reminder_2h,
                                                 ask_confirmation, self_join_queue, late_clock_in_minutes, updated_at)
                VALUES (:b, :g, :a, :r24, :r2, :ask, :self, :lc, NOW())
                ON CONFLICT (business_id) DO UPDATE SET late_grace_minutes = EXCLUDED.late_grace_minutes,
                    auto_no_show = EXCLUDED.auto_no_show, reminder_24h = EXCLUDED.reminder_24h,
                    reminder_2h = EXCLUDED.reminder_2h, ask_confirmation = EXCLUDED.ask_confirmation,
                    self_join_queue = EXCLUDED.self_join_queue, late_clock_in_minutes = EXCLUDED.late_clock_in_minutes,
                    updated_at = NOW()
                """, jdbc.params().addValue("b", businessId).addValue("g", s.lateGraceMinutes()).addValue("a", s.autoNoShow())
                .addValue("r24", s.reminder24h()).addValue("r2", s.reminder2h()).addValue("ask", s.askConfirmation())
                .addValue("self", s.selfJoinQueue()).addValue("lc", s.lateClockInMinutes()));
    }

    // ------------------------------------------------------------------ public queue

    public Map<String, Object> publicJoin(Long businessId, String name, String phone, Long serviceId) {
        if (!ops.settings(businessId).selfJoinQueue()) {
            throw new IllegalStateException("This business isn't taking queue sign-ups online. Please ask at the desk.");
        }
        long waiting = jdbc.count("SELECT COUNT(*) FROM queue_entries WHERE business_id = :b AND queue_date = CURRENT_DATE AND status = 'WAITING'",
                jdbc.params().addValue("b", businessId));
        if (waiting >= 60) throw new IllegalStateException("The queue is full right now. Please ask at the desk.");
        return addWalkIn(businessId, null, name, phone, serviceId, null, null, "SELF");
    }

    public Map<String, Object> publicTicket(String token) {
        List<Map<String, Object>> rows = jdbc.jdbc().queryForList("""
                SELECT q.id, q.business_id, q.branch_id, q.ticket_number, q.customer_name, q.status, q.queue_date,
                       s.name AS service_name, bz.name AS business_name, bz.slug, st.display_name AS staff_name
                FROM queue_entries q JOIN businesses bz ON bz.id = q.business_id
                LEFT JOIN services s ON s.id = q.service_id
                LEFT JOIN booking_items i ON i.booking_id = q.booking_id
                LEFT JOIN staff st ON st.id = i.staff_id
                WHERE q.public_token = :t
                """, Map.of("t", token == null ? "" : token));
        if (rows.isEmpty()) throw new IllegalArgumentException("Ticket not found.");
        Map<String, Object> r = rows.get(0);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ticket", r.get("ticket_number"));
        out.put("name", WalkInQueuePublic.firstName((String) r.get("customer_name")));
        out.put("status", r.get("status"));
        out.put("serviceName", r.get("service_name"));
        out.put("businessName", r.get("business_name"));
        out.put("slug", r.get("slug"));
        out.put("staffName", r.get("staff_name"));
        if ("WAITING".equals(r.get("status"))) {
            Long businessId = ((Number) r.get("business_id")).longValue();
            Long branch = r.get("branch_id") == null ? null : ((Number) r.get("branch_id")).longValue();
            LocalDateTime now = ops.now(businessId, branch);
            List<DayPlanner.StaffDay> days = planner.build(businessId, branch, now.toLocalDate(), now);
            for (Map<String, Object> q : planQueue(businessId, branch, days, now)) {
                if (((Number) q.get("id")).longValue() == ((Number) r.get("id")).longValue()) {
                    out.put("position", q.get("position"));
                    out.put("estimatedWaitMinutes", q.get("estimatedWaitMinutes"));
                    out.put("estimatedStart", q.get("estimatedStart"));
                }
            }
        }
        return out;
    }

    public void publicLeave(String token) {
        jdbc.update("UPDATE queue_entries SET status = 'LEFT', finished_at = NOW() WHERE public_token = :t AND status = 'WAITING'",
                jdbc.params().addValue("t", token == null ? "" : token));
    }

    public List<Map<String, Object>> publicServices(Long businessId) {
        return jdbc.jdbc().queryForList("""
                SELECT id, name FROM services WHERE business_id = :b AND deleted_at IS NULL AND COALESCE(is_active, TRUE)
                  AND COALESCE(requires_quote, FALSE) = FALSE ORDER BY sort_order NULLS LAST, name
                """, Map.of("b", businessId));
    }

    /** Short names for the public screen. */
    static final class WalkInQueuePublic {
        static String firstName(String name) {
            if (name == null || name.isBlank()) return "Guest";
            String[] parts = name.trim().split("\\s+");
            return parts.length > 1 ? parts[0] + " " + parts[parts.length - 1].charAt(0) + "." : parts[0];
        }
    }
}
