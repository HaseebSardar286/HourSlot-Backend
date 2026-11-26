package com.duemet.frontdesk;

import com.duemet.shared.jdbc.JdbcSupport;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Opening, closing and cleaning checklists; ticked off each day by whoever does the task. */
@Service
public class ChecklistService {

    private static final List<String> KINDS = List.of("OPENING", "CLOSING", "CLEANING", "OTHER");

    private final OpsSupport ops;
    private final JdbcSupport jdbc;

    public ChecklistService(OpsSupport ops) {
        this.ops = ops;
        this.jdbc = ops.jdbc();
    }

    /** Every active checklist with today's (or the given day's) ticks. */
    public Map<String, Object> day(Long businessId, LocalDate date, Long onlyAssigneeStaffId) {
        LocalDate d = date == null ? ops.now(businessId, null).toLocalDate() : date;
        List<Map<String, Object>> lists = jdbc.jdbc().queryForList("""
                SELECT c.id, c.name, c.kind, c.branch_id, br.name AS branch_name, c.assignee_staff_id,
                       s.display_name AS assignee_name, c.active
                FROM ops_checklists c LEFT JOIN branches br ON br.id = c.branch_id LEFT JOIN staff s ON s.id = c.assignee_staff_id
                WHERE c.business_id = :b AND c.active
                  AND (CAST(:only AS BIGINT) IS NULL OR c.assignee_staff_id IS NULL OR c.assignee_staff_id = :only)
                ORDER BY CASE c.kind WHEN 'OPENING' THEN 0 WHEN 'CLEANING' THEN 1 WHEN 'OTHER' THEN 2 ELSE 3 END, c.name
                """, jdbc.params().addValue("b", businessId).addValue("only", onlyAssigneeStaffId));
        List<Map<String, Object>> out = new ArrayList<>();
        int total = 0, done = 0;
        for (Map<String, Object> c : lists) {
            List<Map<String, Object>> items = jdbc.jdbc().queryForList("""
                    SELECT i.id, i.label, t.done_at,
                           COALESCE(NULLIF(TRIM(CONCAT(u.first_name, ' ', u.last_name)), ''), u.email) AS done_by
                    FROM ops_checklist_items i
                    LEFT JOIN ops_checklist_ticks t ON t.item_id = i.id AND t.run_date = :d
                    LEFT JOIN users u ON u.id = t.done_by
                    WHERE i.checklist_id = :c ORDER BY i.sort_order, i.id
                    """, jdbc.params().addValue("c", c.get("id")).addValue("d", d));
            Map<String, Object> m = new LinkedHashMap<>(c);
            m.put("items", OpsSupport.local(items));
            long ticked = items.stream().filter(i -> i.get("done_at") != null).count();
            m.put("done", ticked);
            m.put("total", items.size());
            total += items.size();
            done += (int) ticked;
            out.add(m);
        }
        Map<String, Object> res = new LinkedHashMap<>();
        res.put("date", d.toString());
        res.put("checklists", out);
        res.put("done", done);
        res.put("total", total);
        return res;
    }

    public List<Map<String, Object>> templates(Long businessId) {
        List<Map<String, Object>> lists = jdbc.jdbc().queryForList("""
                SELECT c.id, c.name, c.kind, c.branch_id, c.assignee_staff_id, c.active
                FROM ops_checklists c WHERE c.business_id = :b ORDER BY c.active DESC, c.name
                """, Map.of("b", businessId));
        for (Map<String, Object> c : lists) {
            c.put("items", jdbc.jdbc().queryForList(
                    "SELECT id, label FROM ops_checklist_items WHERE checklist_id = :c ORDER BY sort_order, id",
                    Map.of("c", c.get("id"))));
        }
        return lists;
    }

    @Transactional
    public Long save(Long businessId, Long id, String name, String kind, Long branchId, Long assigneeStaffId, List<String> items) {
        String clean = name == null ? "" : name.trim();
        if (clean.isEmpty() || clean.length() > 80) throw new IllegalArgumentException("Give the checklist a name (up to 80 characters).");
        String k = kind == null ? "OTHER" : kind.trim().toUpperCase();
        if (!KINDS.contains(k)) throw new IllegalArgumentException("Type must be one of " + KINDS + ".");
        List<String> labels = items == null ? List.of() : items.stream().map(s -> s == null ? "" : s.trim())
                .filter(s -> !s.isEmpty()).toList();
        if (labels.isEmpty()) throw new IllegalArgumentException("Add at least one task.");
        if (labels.size() > 40) throw new IllegalArgumentException("A checklist can have up to 40 tasks.");
        if (labels.stream().anyMatch(s -> s.length() > 160)) throw new IllegalArgumentException("Keep each task under 160 characters.");
        if (branchId != null) ops.branchOrDefault(businessId, branchId);
        if (assigneeStaffId != null) ops.requireStaff(businessId, assigneeStaffId);
        var p = jdbc.params().addValue("b", businessId).addValue("n", clean).addValue("k", k)
                .addValue("br", branchId).addValue("a", assigneeStaffId);
        Long listId = id;
        if (listId == null) {
            listId = jdbc.insert("""
                    INSERT INTO ops_checklists (business_id, name, kind, branch_id, assignee_staff_id)
                    VALUES (:b, :n, :k, :br, :a)
                    """, p);
        } else {
            int n = jdbc.update("""
                    UPDATE ops_checklists SET name = :n, kind = :k, branch_id = :br, assignee_staff_id = :a
                    WHERE id = :id AND business_id = :b
                    """, p.addValue("id", listId));
            if (n == 0) throw new IllegalArgumentException("Checklist not found.");
        }
        // Keep existing tasks (and their ticks) whose label is unchanged; replace the rest.
        List<Map<String, Object>> existing = jdbc.jdbc().queryForList(
                "SELECT id, label FROM ops_checklist_items WHERE checklist_id = :c", Map.of("c", listId));
        List<Long> keep = new ArrayList<>();
        for (int i = 0; i < labels.size(); i++) {
            String label = labels.get(i);
            Long match = existing.stream().filter(e -> label.equals(e.get("label")) && !keep.contains(((Number) e.get("id")).longValue()))
                    .map(e -> ((Number) e.get("id")).longValue()).findFirst().orElse(null);
            if (match != null) {
                jdbc.update("UPDATE ops_checklist_items SET sort_order = :o WHERE id = :id",
                        jdbc.params().addValue("o", i).addValue("id", match));
                keep.add(match);
            } else {
                keep.add(jdbc.insert("INSERT INTO ops_checklist_items (checklist_id, label, sort_order) VALUES (:c, :l, :o)",
                        jdbc.params().addValue("c", listId).addValue("l", label).addValue("o", i)));
            }
        }
        jdbc.update("DELETE FROM ops_checklist_items WHERE checklist_id = :c AND id NOT IN (:keep)",
                jdbc.params().addValue("c", listId).addValue("keep", keep));
        return listId;
    }

    public void setActive(Long businessId, Long id, boolean active) {
        jdbc.update("UPDATE ops_checklists SET active = :a WHERE id = :id AND business_id = :b",
                jdbc.params().addValue("a", active).addValue("id", id).addValue("b", businessId));
    }

    public void delete(Long businessId, Long id) {
        jdbc.update("DELETE FROM ops_checklists WHERE id = :id AND business_id = :b",
                jdbc.params().addValue("id", id).addValue("b", businessId));
    }

    public void tick(Long businessId, Long itemId, LocalDate date, boolean done, Long userId) {
        if (!jdbc.exists("""
                SELECT COUNT(*) FROM ops_checklist_items i JOIN ops_checklists c ON c.id = i.checklist_id
                WHERE i.id = :i AND c.business_id = :b
                """, jdbc.params().addValue("i", itemId).addValue("b", businessId))) {
            throw new IllegalArgumentException("Task not found.");
        }
        LocalDate d = date == null ? ops.now(businessId, null).toLocalDate() : date;
        if (done) {
            jdbc.update("""
                    INSERT INTO ops_checklist_ticks (item_id, run_date, done_by) VALUES (:i, :d, :u)
                    ON CONFLICT (item_id, run_date) DO NOTHING
                    """, jdbc.params().addValue("i", itemId).addValue("d", d).addValue("u", userId));
        } else {
            jdbc.update("DELETE FROM ops_checklist_ticks WHERE item_id = :i AND run_date = :d",
                    jdbc.params().addValue("i", itemId).addValue("d", d));
        }
    }
}
