package com.duemet.frontdesk;

import com.duemet.shared.jdbc.JdbcSupport;
import org.apache.poi.ss.usermodel.BorderStyle;
import org.apache.poi.ss.usermodel.CellStyle;
import org.apache.poi.ss.usermodel.FillPatternType;
import org.apache.poi.ss.usermodel.Font;
import org.apache.poi.ss.usermodel.IndexedColors;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.util.CellRangeAddress;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.springframework.stereotype.Service;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Commission rules, tips, pay summary (commission + tips + hours) with Excel export, and monthly targets. */
@Service
public class PayrollService {

    private final OpsSupport ops;
    private final JdbcSupport jdbc;
    private final TimeClockService timeClock;

    public PayrollService(OpsSupport ops, TimeClockService timeClock) {
        this.ops = ops;
        this.jdbc = ops.jdbc();
        this.timeClock = timeClock;
    }

    // ------------------------------------------------------------------ commission rules

    public List<Map<String, Object>> rules(Long businessId) {
        return jdbc.jdbc().queryForList("""
                SELECT r.id, r.staff_id, s.display_name AS staff_name, r.service_id, sv.name AS service_name, r.percent
                FROM staff_commission_rates r
                LEFT JOIN staff s ON s.id = r.staff_id LEFT JOIN services sv ON sv.id = r.service_id
                WHERE r.business_id = :b
                ORDER BY (r.staff_id IS NULL) DESC, s.display_name NULLS FIRST, sv.name NULLS FIRST
                """, Map.of("b", businessId));
    }

    public void setRule(Long businessId, Long staffId, Long serviceId, BigDecimal percent) {
        if (percent == null || percent.signum() < 0 || percent.compareTo(BigDecimal.valueOf(100)) > 0) {
            throw new IllegalArgumentException("Commission must be between 0 and 100%.");
        }
        if (staffId != null) ops.requireStaff(businessId, staffId);
        if (serviceId != null && !jdbc.exists("SELECT COUNT(*) FROM services WHERE id = :s AND business_id = :b",
                jdbc.params().addValue("s", serviceId).addValue("b", businessId))) {
            throw new IllegalArgumentException("Choose one of your own services.");
        }
        jdbc.update("""
                INSERT INTO staff_commission_rates (business_id, staff_id, service_id, percent)
                VALUES (:b, :st, :sv, :p)
                ON CONFLICT (business_id, COALESCE(staff_id, 0), COALESCE(service_id, 0))
                DO UPDATE SET percent = EXCLUDED.percent, updated_at = NOW()
                """, jdbc.params().addValue("b", businessId).addValue("st", staffId).addValue("sv", serviceId).addValue("p", percent));
    }

    public void deleteRule(Long businessId, Long ruleId) {
        jdbc.update("DELETE FROM staff_commission_rates WHERE id = :id AND business_id = :b",
                jdbc.params().addValue("id", ruleId).addValue("b", businessId));
    }

    // ------------------------------------------------------------------ pay summary

    /** Completed work per person in the range, with the commission rule that applied to each line. */
    public Map<String, Object> summary(Long businessId, LocalDate from, LocalDate to) {
        if (to.isBefore(from)) throw new IllegalArgumentException("The end date must be after the start date.");
        List<Map<String, Object>> rules = rules(businessId);
        List<Map<String, Object>> lines = jdbc.jdbc().queryForList("""
                SELECT b.id AS booking_id, b.public_code, b.booking_time, i.staff_id, s.display_name AS staff_name,
                       i.service_id, sv.name AS service_name, i.line_total,
                       COALESCE(NULLIF(TRIM(CONCAT(u.first_name, ' ', u.last_name)), ''), b.guest_name, 'Guest') AS customer_name
                FROM bookings b JOIN booking_items i ON i.booking_id = b.id
                JOIN staff s ON s.id = i.staff_id JOIN branches br ON br.id = b.branch_id
                LEFT JOIN services sv ON sv.id = i.service_id LEFT JOIN users u ON u.id = b.customer_user_id
                WHERE br.business_id = :b AND b.deleted_at IS NULL AND b.status = 'COMPLETED'
                  AND b.booking_time >= :f AND b.booking_time < :t
                ORDER BY s.display_name, b.booking_time
                """, jdbc.params().addValue("b", businessId)
                .addValue("f", Timestamp.valueOf(from.atStartOfDay())).addValue("t", Timestamp.valueOf(to.plusDays(1).atStartOfDay())));
        List<Map<String, Object>> tips = jdbc.jdbc().queryForList("""
                SELECT t.staff_id, SUM(t.amount) AS amount FROM booking_tips t JOIN bookings b ON b.id = t.booking_id
                JOIN branches br ON br.id = b.branch_id
                WHERE br.business_id = :b AND b.booking_time >= :f AND b.booking_time < :t AND t.staff_id IS NOT NULL
                GROUP BY t.staff_id
                """, jdbc.params().addValue("b", businessId)
                .addValue("f", Timestamp.valueOf(from.atStartOfDay())).addValue("t", Timestamp.valueOf(to.plusDays(1).atStartOfDay())));
        Map<Long, BigDecimal> tipBy = new HashMap<>();
        tips.forEach(t -> tipBy.put(((Number) t.get("staff_id")).longValue(), (BigDecimal) t.get("amount")));
        Map<Long, Double> hoursBy = new HashMap<>();
        for (Map<String, Object> p : castList(timeClock.report(businessId, from, to.isAfter(from.plusDays(92)) ? from.plusDays(92) : to, null).get("people"))) {
            hoursBy.put(((Number) p.get("staffId")).longValue(), ((Number) p.get("workedHours")).doubleValue());
        }

        Map<Long, Map<String, Object>> people = new LinkedHashMap<>();
        for (Map<String, Object> s : jdbc.jdbc().queryForList("""
                SELECT s.id, s.display_name FROM staff s JOIN branches br ON br.id = s.branch_id
                WHERE br.business_id = :b AND s.deleted_at IS NULL ORDER BY s.sort_order NULLS LAST, s.display_name
                """, Map.of("b", businessId))) {
            Map<String, Object> p = new LinkedHashMap<>();
            long id = ((Number) s.get("id")).longValue();
            p.put("staffId", id);
            p.put("name", s.get("display_name"));
            p.put("services", 0);
            p.put("revenue", BigDecimal.ZERO);
            p.put("commission", BigDecimal.ZERO);
            p.put("tips", tipBy.getOrDefault(id, BigDecimal.ZERO));
            p.put("hours", hoursBy.getOrDefault(id, 0.0));
            people.put(id, p);
        }
        List<Map<String, Object>> outLines = new ArrayList<>();
        for (Map<String, Object> l : lines) {
            long staffId = ((Number) l.get("staff_id")).longValue();
            Long serviceId = l.get("service_id") == null ? null : ((Number) l.get("service_id")).longValue();
            BigDecimal amount = l.get("line_total") == null ? BigDecimal.ZERO : (BigDecimal) l.get("line_total");
            BigDecimal rate = rateFor(rules, staffId, serviceId);
            BigDecimal commission = amount.multiply(rate).divide(BigDecimal.valueOf(100), 2, RoundingMode.HALF_UP);
            Map<String, Object> p = people.get(staffId);
            if (p != null) {
                p.put("services", (int) p.get("services") + 1);
                p.put("revenue", ((BigDecimal) p.get("revenue")).add(amount));
                p.put("commission", ((BigDecimal) p.get("commission")).add(commission));
            }
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("bookingId", l.get("booking_id"));
            m.put("code", l.get("public_code"));
            m.put("date", ((Timestamp) l.get("booking_time")).toLocalDateTime().toString());
            m.put("staffName", l.get("staff_name"));
            m.put("customerName", l.get("customer_name"));
            m.put("serviceName", l.get("service_name"));
            m.put("amount", amount);
            m.put("rate", rate);
            m.put("commission", commission);
            outLines.add(m);
        }
        BigDecimal totalPay = BigDecimal.ZERO, totalRevenue = BigDecimal.ZERO, totalTips = BigDecimal.ZERO, totalCommission = BigDecimal.ZERO;
        for (Map<String, Object> p : people.values()) {
            BigDecimal pay = ((BigDecimal) p.get("commission")).add((BigDecimal) p.get("tips"));
            p.put("payout", pay);
            totalPay = totalPay.add(pay);
            totalRevenue = totalRevenue.add((BigDecimal) p.get("revenue"));
            totalTips = totalTips.add((BigDecimal) p.get("tips"));
            totalCommission = totalCommission.add((BigDecimal) p.get("commission"));
        }
        Map<String, Object> totals = new LinkedHashMap<>();
        totals.put("revenue", totalRevenue);
        totals.put("commission", totalCommission);
        totals.put("tips", totalTips);
        totals.put("payout", totalPay);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("from", from.toString());
        out.put("to", to.toString());
        out.put("currency", currency(businessId));
        out.put("totals", totals);
        out.put("people", new ArrayList<>(people.values()));
        out.put("lines", outLines);
        out.put("hasRules", !rules.isEmpty());
        return out;
    }

    /** Most specific rule wins: person+service, person, service, business default; none = 0%. */
    static BigDecimal rateFor(List<Map<String, Object>> rules, long staffId, Long serviceId) {
        BigDecimal best = null;
        int bestScore = -1;
        for (Map<String, Object> r : rules) {
            Long rs = r.get("staff_id") == null ? null : ((Number) r.get("staff_id")).longValue();
            Long rv = r.get("service_id") == null ? null : ((Number) r.get("service_id")).longValue();
            if (rs != null && rs != staffId) continue;
            if (rv != null && !rv.equals(serviceId)) continue;
            int score = (rs != null ? 2 : 0) + (rv != null ? 1 : 0);
            if (score > bestScore) {
                bestScore = score;
                best = (BigDecimal) r.get("percent");
            }
        }
        return best == null ? BigDecimal.ZERO : best;
    }

    private String currency(Long businessId) {
        return jdbc.jdbc().queryForList("""
                SELECT COALESCE(currency, 'PKR') FROM services WHERE business_id = :b AND deleted_at IS NULL
                GROUP BY 1 ORDER BY COUNT(*) DESC LIMIT 1
                """, Map.of("b", businessId), String.class).stream().findFirst().orElse("PKR");
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> castList(Object o) {
        return (List<Map<String, Object>>) o;
    }

    public byte[] exportXlsx(Long businessId, LocalDate from, LocalDate to) {
        Map<String, Object> s = summary(businessId, from, to);
        String cur = (String) s.get("currency");
        try (XSSFWorkbook wb = new XSSFWorkbook(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            CellStyle head = wb.createCellStyle();
            Font bold = wb.createFont();
            bold.setBold(true);
            bold.setColor(IndexedColors.WHITE.getIndex());
            head.setFont(bold);
            head.setFillForegroundColor(IndexedColors.ROYAL_BLUE.getIndex());
            head.setFillPattern(FillPatternType.SOLID_FOREGROUND);
            head.setBorderBottom(BorderStyle.THIN);
            CellStyle money = wb.createCellStyle();
            money.setDataFormat(wb.createDataFormat().getFormat("#,##0.00 \"" + cur + "\""));
            CellStyle pct = wb.createCellStyle();
            pct.setDataFormat(wb.createDataFormat().getFormat("0.0\"%\""));

            Sheet sum = wb.createSheet("Pay summary");
            sum.createRow(0).createCell(0).setCellValue("Staff pay " + from + " to " + to);
            String[] cols = {"Staff", "Services done", "Revenue", "Commission", "Tips", "Hours worked", "Total pay"};
            header(sum.createRow(2), cols, head);
            int r = 3;
            for (Map<String, Object> p : castList(s.get("people"))) {
                Row row = sum.createRow(r++);
                row.createCell(0).setCellValue(String.valueOf(p.get("name")));
                row.createCell(1).setCellValue(((Number) p.get("services")).doubleValue());
                moneyCell(row, 2, (BigDecimal) p.get("revenue"), money);
                moneyCell(row, 3, (BigDecimal) p.get("commission"), money);
                moneyCell(row, 4, (BigDecimal) p.get("tips"), money);
                row.createCell(5).setCellValue(((Number) p.get("hours")).doubleValue());
                row.createCell(6).setCellFormula("D" + r + "+E" + r);
                row.getCell(6).setCellStyle(money);
            }
            Row total = sum.createRow(r);
            total.createCell(0).setCellValue("Total");
            for (int c = 1; c <= 6; c++) {
                char col = (char) ('A' + c);
                total.createCell(c).setCellFormula("SUM(" + col + "4:" + col + r + ")");
                if (c != 1 && c != 5) total.getCell(c).setCellStyle(money);
            }
            sum.createFreezePane(0, 3);
            if (r > 3) sum.setAutoFilter(new CellRangeAddress(2, r - 1, 0, cols.length - 1));
            for (int c = 0; c < cols.length; c++) sum.autoSizeColumn(c);

            Sheet det = wb.createSheet("Commission lines");
            String[] dcols = {"Date", "Booking", "Staff", "Customer", "Service", "Amount", "Rate", "Commission"};
            header(det.createRow(0), dcols, head);
            r = 1;
            for (Map<String, Object> l : castList(s.get("lines"))) {
                Row row = det.createRow(r++);
                row.createCell(0).setCellValue(String.valueOf(l.get("date")).replace('T', ' '));
                row.createCell(1).setCellValue(String.valueOf(l.get("code")));
                row.createCell(2).setCellValue(String.valueOf(l.get("staffName")));
                row.createCell(3).setCellValue(String.valueOf(l.get("customerName")));
                row.createCell(4).setCellValue(l.get("serviceName") == null ? "" : String.valueOf(l.get("serviceName")));
                moneyCell(row, 5, (BigDecimal) l.get("amount"), money);
                row.createCell(6).setCellValue(((BigDecimal) l.get("rate")).doubleValue());
                row.getCell(6).setCellStyle(pct);
                row.createCell(7).setCellFormula("ROUND(F" + r + "*G" + r + "/100,2)");
                row.getCell(7).setCellStyle(money);
            }
            det.createFreezePane(0, 1);
            if (r > 1) det.setAutoFilter(new CellRangeAddress(0, r - 1, 0, dcols.length - 1));
            for (int c = 0; c < dcols.length; c++) det.autoSizeColumn(c);
            wb.write(out);
            return out.toByteArray();
        } catch (IOException ex) {
            throw new IllegalStateException("Could not build the pay report.", ex);
        }
    }

    private static void header(Row row, String[] cols, CellStyle style) {
        for (int i = 0; i < cols.length; i++) {
            row.createCell(i).setCellValue(cols[i]);
            row.getCell(i).setCellStyle(style);
        }
    }

    private static void moneyCell(Row row, int col, BigDecimal value, CellStyle style) {
        row.createCell(col).setCellValue(value == null ? 0 : value.doubleValue());
        row.getCell(col).setCellStyle(style);
    }

    // ------------------------------------------------------------------ targets

    public Map<String, Object> targets(Long businessId, LocalDate month) {
        LocalDate first = month.withDayOfMonth(1);
        LocalDate next = first.plusMonths(1);
        List<Map<String, Object>> rows = jdbc.jdbc().queryForList("""
                SELECT s.id AS staff_id, s.display_name, t.revenue_target, t.bookings_target,
                       COALESCE(a.revenue, 0) AS revenue, COALESCE(a.bookings, 0) AS bookings,
                       r.avg_rating, COALESCE(r.reviews, 0) AS reviews
                FROM staff s JOIN branches br ON br.id = s.branch_id
                LEFT JOIN staff_targets t ON t.staff_id = s.id AND t.target_month = :m
                LEFT JOIN (SELECT i.staff_id, SUM(i.line_total) AS revenue, COUNT(DISTINCT b.id) AS bookings
                           FROM booking_items i JOIN bookings b ON b.id = i.booking_id
                           WHERE b.status = 'COMPLETED' AND b.deleted_at IS NULL AND b.booking_time >= :f AND b.booking_time < :n
                           GROUP BY i.staff_id) a ON a.staff_id = s.id
                LEFT JOIN (SELECT i.staff_id, ROUND(AVG(rv.rating)::numeric, 2) AS avg_rating, COUNT(*) AS reviews
                           FROM reviews rv JOIN booking_items i ON i.booking_id = rv.booking_id
                           WHERE rv.deleted_at IS NULL AND rv.created_at >= :f AND rv.created_at < :n
                           GROUP BY i.staff_id) r ON r.staff_id = s.id
                WHERE br.business_id = :b AND s.deleted_at IS NULL AND COALESCE(s.is_active, TRUE)
                ORDER BY s.sort_order NULLS LAST, s.display_name
                """, jdbc.params().addValue("b", businessId).addValue("m", first)
                .addValue("f", Timestamp.valueOf(first.atStartOfDay())).addValue("n", Timestamp.valueOf(next.atStartOfDay())));
        LocalDate today = ops.now(businessId, null).toLocalDate();
        double monthShare = today.isBefore(first) ? 0 : today.isBefore(next)
                ? (today.getDayOfMonth()) / (double) first.lengthOfMonth() : 1;
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("staffId", r.get("staff_id"));
            m.put("name", r.get("display_name"));
            m.put("revenueTarget", r.get("revenue_target"));
            m.put("bookingsTarget", r.get("bookings_target"));
            m.put("revenue", r.get("revenue"));
            m.put("bookings", r.get("bookings"));
            m.put("rating", r.get("avg_rating"));
            m.put("reviews", r.get("reviews"));
            if (r.get("revenue_target") != null && ((BigDecimal) r.get("revenue_target")).signum() > 0) {
                double pct = ((BigDecimal) r.get("revenue")).doubleValue() / ((BigDecimal) r.get("revenue_target")).doubleValue() * 100;
                m.put("revenuePct", Math.round(pct));
                // On track when progress keeps pace with how much of the month has gone.
                m.put("onTrack", pct >= monthShare * 100 - 5);
            }
            if (r.get("bookings_target") != null && ((Number) r.get("bookings_target")).intValue() > 0) {
                m.put("bookingsPct", Math.round(((Number) r.get("bookings")).doubleValue() * 100 / ((Number) r.get("bookings_target")).intValue()));
            }
            out.add(m);
        }
        Map<String, Object> res = new LinkedHashMap<>();
        res.put("month", first.toString());
        res.put("monthElapsedPct", Math.round(monthShare * 100));
        res.put("currency", currency(businessId));
        res.put("staff", out);
        return res;
    }

    public void setTarget(Long businessId, Long staffId, LocalDate month, BigDecimal revenue, Integer bookings) {
        ops.requireStaff(businessId, staffId);
        if ((revenue != null && revenue.signum() < 0) || (bookings != null && bookings < 0)) {
            throw new IllegalArgumentException("Targets can't be negative.");
        }
        jdbc.update("""
                INSERT INTO staff_targets (staff_id, target_month, revenue_target, bookings_target)
                VALUES (:s, :m, :r, :n)
                ON CONFLICT (staff_id, target_month) DO UPDATE SET revenue_target = EXCLUDED.revenue_target,
                    bookings_target = EXCLUDED.bookings_target
                """, jdbc.params().addValue("s", staffId).addValue("m", month.withDayOfMonth(1))
                .addValue("r", revenue).addValue("n", bookings));
    }
}
