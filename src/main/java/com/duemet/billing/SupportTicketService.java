package com.duemet.billing;

import com.duemet.shared.jdbc.JdbcSupport;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Set;

/** Support tickets between any signed-in user (customer, business, solo provider) and the Duemet team. */
@Service
public class SupportTicketService {
    public static final Set<String> CATEGORIES = Set.of("BOOKING", "PAYMENT", "SUBSCRIPTION", "ACCOUNT", "VERIFICATION", "OTHER");
    public static final Set<String> STATUSES = Set.of("OPEN", "WAITING_ON_USER", "RESOLVED", "CLOSED");
    public static final Set<String> PRIORITIES = Set.of("LOW", "NORMAL", "HIGH", "URGENT");

    private static final String TICKET_SELECT = """
            SELECT t.id, t.ticket_number, t.user_id, t.business_id, t.category, t.subject, t.status, t.priority,
                   t.related_type, t.related_id, t.created_at, t.updated_at, t.last_message_at,
                   TRIM(COALESCE(u.first_name, '') || ' ' || COALESCE(u.last_name, '')) AS user_name, u.email AS user_email,
                   b.name AS business_name,
                   (SELECT COUNT(*) FROM support_ticket_messages m WHERE m.ticket_id = t.id) AS message_count,
                   (SELECT m.from_staff FROM support_ticket_messages m WHERE m.ticket_id = t.id
                     ORDER BY m.created_at DESC, m.id DESC LIMIT 1) AS last_from_staff
              FROM support_tickets t
              JOIN users u ON u.id = t.user_id
              LEFT JOIN businesses b ON b.id = t.business_id
            """;

    private final BillingSupport support;
    private final JdbcSupport jdbc;

    public SupportTicketService(BillingSupport support) {
        this.support = support;
        this.jdbc = support.jdbc();
    }

    public List<Map<String, Object>> mine(Long userId) {
        return BillingSupport.camel(jdbc.jdbc().queryForList(TICKET_SELECT
                + " WHERE t.user_id = :u ORDER BY t.last_message_at DESC", jdbc.params().addValue("u", userId)));
    }

    public List<Map<String, Object>> adminList(String status, String category) {
        var p = jdbc.params();
        StringBuilder where = new StringBuilder(" WHERE 1 = 1");
        if (status != null && !status.isBlank()) {
            if ("ACTIVE".equalsIgnoreCase(status)) {
                where.append(" AND t.status IN ('OPEN', 'WAITING_ON_USER')");
            } else {
                where.append(" AND t.status = :s");
                p.addValue("s", status.trim().toUpperCase());
            }
        }
        if (category != null && !category.isBlank()) {
            where.append(" AND t.category = :c");
            p.addValue("c", category.trim().toUpperCase());
        }
        return BillingSupport.camel(jdbc.jdbc().queryForList(TICKET_SELECT + where
                + " ORDER BY CASE t.priority WHEN 'URGENT' THEN 0 WHEN 'HIGH' THEN 1 WHEN 'NORMAL' THEN 2 ELSE 3 END,"
                + " t.last_message_at DESC", p));
    }

    public Map<String, Object> get(Long ticketId, Long userId, boolean staff) {
        List<Map<String, Object>> rows = jdbc.jdbc().queryForList(TICKET_SELECT + " WHERE t.id = :id",
                jdbc.params().addValue("id", ticketId));
        if (rows.isEmpty() || (!staff && !userId.equals(((Number) rows.get(0).get("user_id")).longValue()))) {
            throw new NoSuchElementException("Ticket not found.");
        }
        Map<String, Object> out = BillingSupport.camel(rows.get(0));
        out.put("messages", BillingSupport.camel(jdbc.jdbc().queryForList("""
                SELECT m.id, m.body, m.from_staff, m.created_at,
                       CASE WHEN m.from_staff THEN 'Duemet support'
                            ELSE TRIM(COALESCE(u.first_name, '') || ' ' || COALESCE(u.last_name, '')) END AS author_name
                  FROM support_ticket_messages m JOIN users u ON u.id = m.author_user_id
                 WHERE m.ticket_id = :id ORDER BY m.created_at, m.id
                """, jdbc.params().addValue("id", ticketId))));
        return out;
    }

    @org.springframework.beans.factory.annotation.Autowired
    private com.duemet.organization.services.EntitlementService entitlements;

    @Transactional
    public Map<String, Object> open(Long userId, Long businessId, Map<String, Object> body) {
        String category = pick(body.get("category"), CATEGORIES, "OTHER");
        String subject = BillingSupport.trimmed(str(body.get("subject")), 200);
        String message = BillingSupport.trimmed(str(body.get("message")), 5000);
        if (subject == null || message == null) {
            throw new IllegalArgumentException("Add a subject and describe the problem.");
        }
        String number = support.nextNumber("support_ticket_seq", "SUP");
        // Plan feature "priority_support": tickets jump the admin queue (the admin list sorts by priority).
        boolean priorityPlan = businessId != null && entitlements != null
                && entitlements.allowsForBusiness(businessId, com.duemet.organization.services.EntitlementService.PRIORITY_SUPPORT);
        boolean moneyTopic = "PAYMENT".equals(category) || "SUBSCRIPTION".equals(category);
        String priority = priorityPlan ? (moneyTopic ? "URGENT" : "HIGH") : moneyTopic ? "HIGH" : "NORMAL";
        Long id = jdbc.insert("""
                INSERT INTO support_tickets (ticket_number, user_id, business_id, category, subject, status, priority,
                                             related_type, related_id)
                VALUES (:n, :u, :b, :c, :s, 'OPEN', :pr, :rt, :ri) RETURNING id
                """, jdbc.params().addValue("n", number).addValue("u", userId).addValue("b", businessId)
                .addValue("c", category).addValue("s", subject)
                .addValue("pr", priority)
                .addValue("rt", BillingSupport.trimmed(str(body.get("relatedType")), 32))
                .addValue("ri", body.get("relatedId") instanceof Number n ? n.longValue() : null));
        addMessage(id, userId, false, message);
        support.notifyUsers(support.superAdminIds(), "SUPPORT_TICKET_OPENED",
                (priorityPlan ? "Priority ticket " : "New support ticket ") + number,
                category.charAt(0) + category.substring(1).toLowerCase() + ": " + subject, id);
        return get(id, userId, false);
    }

    @Transactional
    public Map<String, Object> reply(Long ticketId, Long userId, boolean staff, String body) {
        Map<String, Object> t = get(ticketId, userId, staff);
        String message = BillingSupport.trimmed(body, 5000);
        if (message == null) {
            throw new IllegalArgumentException("Write a message.");
        }
        if ("CLOSED".equals(t.get("status")) && !staff) {
            throw new IllegalStateException("This ticket is closed. Open a new one if you still need help.");
        }
        addMessage(ticketId, userId, staff, message);
        String next = staff ? "WAITING_ON_USER" : "OPEN";
        jdbc.update("UPDATE support_tickets SET status = :s, last_message_at = now(), updated_at = now() WHERE id = :id",
                jdbc.params().addValue("s", next).addValue("id", ticketId));
        Long ownerId = ((Number) t.get("userId")).longValue();
        // One notice per message: the message id is the reference, so repeated replies all notify.
        Long msgId = jdbc.jdbc().queryForObject("SELECT MAX(id) FROM support_ticket_messages WHERE ticket_id = :id",
                jdbc.params().addValue("id", ticketId), Long.class);
        if (staff) {
            support.notifyUsers(List.of(ownerId), "SUPPORT_REPLY", "Reply on " + t.get("ticketNumber"),
                    "Duemet support replied to \"" + t.get("subject") + "\".", msgId);
        } else {
            support.notifyUsers(support.superAdminIds(), "SUPPORT_USER_REPLY", "Update on " + t.get("ticketNumber"),
                    t.get("userName") + " replied to \"" + t.get("subject") + "\".", msgId);
        }
        return get(ticketId, userId, staff);
    }

    @Transactional
    public Map<String, Object> setStatus(Long ticketId, Long userId, boolean staff, String status, String priority) {
        Map<String, Object> t = get(ticketId, userId, staff);
        String s = status == null ? null : pick(status, STATUSES, null);
        if (!staff && s != null && !"RESOLVED".equals(s) && !"CLOSED".equals(s) && !"OPEN".equals(s)) {
            throw new IllegalArgumentException("You can close or reopen your ticket.");
        }
        var p = jdbc.params().addValue("id", ticketId)
                .addValue("s", s == null ? t.get("status") : s)
                .addValue("pr", staff && priority != null ? pick(priority, PRIORITIES, "NORMAL") : t.get("priority"));
        jdbc.update("UPDATE support_tickets SET status = :s, priority = :pr, updated_at = now() WHERE id = :id", p);
        return get(ticketId, userId, staff);
    }

    public Map<String, Object> adminCounts() {
        Map<String, Object> m = jdbc.jdbc().queryForMap("""
                SELECT COUNT(*) FILTER (WHERE status = 'OPEN') AS open,
                       COUNT(*) FILTER (WHERE status = 'WAITING_ON_USER') AS waiting,
                       COUNT(*) FILTER (WHERE status IN ('OPEN', 'WAITING_ON_USER') AND priority IN ('HIGH', 'URGENT')) AS high
                  FROM support_tickets
                """, jdbc.params());
        return new LinkedHashMap<>(m);
    }

    private void addMessage(Long ticketId, Long userId, boolean staff, String body) {
        jdbc.update("""
                INSERT INTO support_ticket_messages (ticket_id, author_user_id, from_staff, body)
                VALUES (:t, :u, :f, :b)
                """, jdbc.params().addValue("t", ticketId).addValue("u", userId).addValue("f", staff).addValue("b", body));
    }

    private static String pick(Object raw, Set<String> allowed, String fallback) {
        String v = raw == null ? "" : String.valueOf(raw).trim().toUpperCase();
        if (allowed.contains(v)) {
            return v;
        }
        if (fallback == null) {
            throw new IllegalArgumentException("Choose one of: " + String.join(", ", allowed) + ".");
        }
        return fallback;
    }

    private static String str(Object o) {
        return o == null ? null : String.valueOf(o);
    }
}
