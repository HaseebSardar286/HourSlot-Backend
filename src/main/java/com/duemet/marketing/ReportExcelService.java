package com.duemet.marketing;

import com.duemet.marketing.BusinessAnalyticsService.Filters;
import org.apache.poi.ss.usermodel.*;
import org.apache.poi.ss.util.CellRangeAddress;
import org.apache.poi.xssf.usermodel.XSSFCellStyle;
import org.apache.poi.xssf.usermodel.XSSFColor;
import org.apache.poi.xssf.usermodel.XSSFFont;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.springframework.stereotype.Service;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** Excel (.xlsx) downloads of the business reports, with the same filters as the page. */
@Service
public class ReportExcelService {

    public enum Kind { PERFORMANCE, TEAM, CUSTOMERS, ALL }

    private static final String[] WEEKDAYS = {"Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun"};
    private static final Map<String, String> STATUS = Map.of(
            "COMPLETED", "Completed", "CONFIRMED", "Confirmed", "PENDING", "Waiting for approval",
            "IN_PROGRESS", "In progress", "RESCHEDULED", "Rescheduled", "CANCELLED", "Cancelled",
            "NO_SHOW", "No-show", "REJECTED", "Declined");

    private final BusinessAnalyticsService analytics;

    public ReportExcelService(BusinessAnalyticsService analytics) {
        this.analytics = analytics;
    }

    public byte[] build(Kind kind, Filters f, String businessName, Map<String, String> filterLabels) {
        Map<String, Object> options = analytics.options(f.businessId());
        String cur = String.valueOf(options.getOrDefault("currency", "PKR"));
        try (XSSFWorkbook wb = new XSSFWorkbook(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            Styles st = new Styles(wb, cur);
            cover(wb, st, kind, f, businessName, filterLabels);
            if (kind == Kind.PERFORMANCE || kind == Kind.ALL) performance(wb, st, analytics.overview(f));
            if (kind == Kind.TEAM || kind == Kind.ALL) team(wb, st, analytics.team(f));
            if (kind == Kind.CUSTOMERS || kind == Kind.ALL) customers(wb, st, analytics.customers(f));
            wb.write(out);
            return out.toByteArray();
        } catch (IOException e) {
            throw new IllegalStateException("Could not build the Excel report.", e);
        }
    }

    // ------------------------------------------------------------------ sheets

    private void cover(XSSFWorkbook wb, Styles st, Kind kind, Filters f, String business, Map<String, String> labels) {
        Sheet s = wb.createSheet("Summary");
        s.setDisplayGridlines(false);
        s.setColumnWidth(0, 26 * 256);
        s.setColumnWidth(1, 48 * 256);
        Row title = s.createRow(0);
        title.setHeightInPoints(30);
        cell(title, 0, "Duemet business report", st.title);
        s.addMergedRegion(new CellRangeAddress(0, 0, 0, 1));
        int r = 2;
        r = kv(s, st, r, "Business", business);
        r = kv(s, st, r, "Report", switch (kind) {
            case PERFORMANCE -> "Performance";
            case TEAM -> "Team";
            case CUSTOMERS -> "Customers & services";
            case ALL -> "Performance, Team, Customers & services";
        });
        r = kv(s, st, r, "Period", f.from() + " to " + f.to() + " (" + (java.time.temporal.ChronoUnit.DAYS.between(f.from(), f.to()) + 1) + " days)");
        r = kv(s, st, r, "Branch", labels.getOrDefault("branch", "All branches"));
        r = kv(s, st, r, "Staff", labels.getOrDefault("staff", "Everyone"));
        r = kv(s, st, r, "Service", labels.getOrDefault("service", "All services"));
        r = kv(s, st, r, "Generated", LocalDateTime.now().format(DateTimeFormatter.ofPattern("d MMM yyyy, h:mm a")));
        r++;
        Row note = s.createRow(r);
        cell(note, 0, "Earned = value of completed bookings. Payments confirmed = money customers paid you directly that you recorded in Duemet.", st.note);
        s.addMergedRegion(new CellRangeAddress(r, r, 0, 1));
    }

    private void performance(XSSFWorkbook wb, Styles st, Map<String, Object> d) {
        Map<String, Object> k = map(d.get("kpis"));
        Map<String, Object> p = map(d.get("previous"));
        Sheet s = sheet(wb, "Performance KPIs", st, new String[]{"Measure", "This period", "Previous period", "Change"});
        int r = 1;
        Object[][] rows = {
                {"Earned", "earned", st.money}, {"Booked value", "bookedValue", st.money},
                {"Payments confirmed", "collected", st.money}, {"Average per visit", "averageValue", st.money},
                {"Bookings", "bookings", st.integer}, {"Completed", "completed", st.integer},
                {"Upcoming", "upcoming", st.integer}, {"Cancelled", "cancelled", st.integer},
                {"No-shows", "noShows", st.integer}, {"No-show rate %", "noShowRate", st.decimal},
                {"Cancellation rate %", "cancellationRate", st.decimal}, {"Customers", "customers", st.integer},
                {"New customers", "newCustomers", st.integer}, {"Returning customers", "returningCustomers", st.integer},
                {"Hours booked", "bookedHours", st.decimal}, {"Days booked ahead (avg)", "leadDays", st.decimal},
                {"Average rating", "rating", st.decimal}, {"Reviews", "reviews", st.integer},
        };
        for (Object[] m : rows) {
            Row row = s.createRow(r);
            CellStyle fmt = (CellStyle) m[2];
            cell(row, 0, m[0], st.text);
            cell(row, 1, k.get((String) m[1]), fmt);
            cell(row, 2, p.get((String) m[1]), fmt);
            int excelRow = r + 1;
            row.createCell(3).setCellFormula("IF(C" + excelRow + "=0,\"\",(B" + excelRow + "-C" + excelRow + ")/C" + excelRow + ")");
            row.getCell(3).setCellStyle(st.percent);
            r++;
        }
        finish(s, 4, new int[]{30, 18, 18, 12});

        Sheet t = sheet(wb, "Trend", st, new String[]{"Period starting", "Bookings", "Completed", "Earned"});
        r = 1;
        for (Map<String, Object> x : list(d.get("trend"))) {
            Row row = t.createRow(r++);
            cell(row, 0, String.valueOf(x.get("period")), st.text);
            cell(row, 1, x.get("bookings"), st.integer);
            cell(row, 2, x.get("completed"), st.integer);
            cell(row, 3, x.get("earned"), st.money);
        }
        total(t, st, r, new int[]{1, 2, 3}, new CellStyle[]{st.integerBold, st.integerBold, st.moneyBold});
        finish(t, 4, new int[]{18, 12, 12, 16});

        Sheet o = sheet(wb, "Outcomes", st, new String[]{"Status", "Bookings", "Share"});
        r = 1;
        List<Map<String, Object>> status = list(d.get("status"));
        int first = r + 1;
        for (Map<String, Object> x : status) {
            Row row = o.createRow(r++);
            cell(row, 0, STATUS.getOrDefault(String.valueOf(x.get("status")), String.valueOf(x.get("status"))), st.text);
            cell(row, 1, x.get("count"), st.integer);
        }
        int last = r;
        for (int i = first; i <= last; i++) {
            Row row = o.getRow(i - 1);
            row.createCell(2).setCellFormula("B" + i + "/SUM(B$" + first + ":B$" + last + ")");
            row.getCell(2).setCellStyle(st.percent);
        }
        finish(o, 3, new int[]{24, 12, 10});

        Sheet m = sheet(wb, "Payment methods", st, new String[]{"Method", "Payments", "Amount"});
        r = 1;
        for (Map<String, Object> x : list(d.get("paymentMethods"))) {
            Row row = m.createRow(r++);
            cell(row, 0, method(String.valueOf(x.get("method"))), st.text);
            cell(row, 1, x.get("payments"), st.integer);
            cell(row, 2, x.get("amount"), st.money);
        }
        if (r > 1) total(m, st, r, new int[]{1, 2}, new CellStyle[]{st.integerBold, st.moneyBold});
        finish(m, 3, new int[]{20, 12, 16});

        Sheet h = sheet(wb, "Busy times", st, hoursHeader());
        for (int day = 1; day <= 7; day++) {
            Row row = h.createRow(day);
            cell(row, 0, WEEKDAYS[day - 1], st.textBold);
            for (int hr = 0; hr < 24; hr++) cell(row, hr + 1, 0, st.integer);
        }
        for (Map<String, Object> x : list(d.get("heatmap"))) {
            int day = num(x.get("weekday"));
            int hr = num(x.get("hour"));
            if (day >= 1 && day <= 7 && hr >= 0 && hr < 24) h.getRow(day).getCell(hr + 1).setCellValue(num(x.get("bookings")));
        }
        int[] widths = new int[25];
        widths[0] = 8;
        for (int i = 1; i < 25; i++) widths[i] = 6;
        finish(h, 25, widths);

        List<Map<String, Object>> branches = list(d.get("branches"));
        if (branches.size() > 1) {
            Sheet b = sheet(wb, "Branches", st, new String[]{"Branch", "Bookings", "No-shows", "Earned"});
            r = 1;
            for (Map<String, Object> x : branches) {
                Row row = b.createRow(r++);
                cell(row, 0, x.get("name"), st.text);
                cell(row, 1, x.get("bookings"), st.integer);
                cell(row, 2, x.get("noShows"), st.integer);
                cell(row, 3, x.get("earned"), st.money);
            }
            total(b, st, r, new int[]{1, 2, 3}, new CellStyle[]{st.integerBold, st.integerBold, st.moneyBold});
            finish(b, 4, new int[]{24, 12, 12, 16});
        }
    }

    private void team(XSSFWorkbook wb, Styles st, Map<String, Object> d) {
        Sheet s = sheet(wb, "Team", st, new String[]{"Staff member", "Role", "Branch", "Active", "Bookings", "Completed",
                "Upcoming", "Cancelled", "No-shows", "No-show rate %", "Hours booked", "Customers", "Earned",
                "Average per visit", "Share of earnings", "Rating", "Most booked service"});
        int r = 1;
        for (Map<String, Object> x : list(d.get("staff"))) {
            Row row = s.createRow(r++);
            cell(row, 0, x.get("name"), st.textBold);
            cell(row, 1, x.get("designation"), st.text);
            cell(row, 2, x.get("branch"), st.text);
            cell(row, 3, Boolean.TRUE.equals(x.get("active")) ? "Yes" : "No", st.text);
            cell(row, 4, x.get("bookings"), st.integer);
            cell(row, 5, x.get("completed"), st.integer);
            cell(row, 6, x.get("upcoming"), st.integer);
            cell(row, 7, x.get("cancelled"), st.integer);
            cell(row, 8, x.get("noShows"), st.integer);
            cell(row, 9, x.get("noShowRate"), st.decimal);
            cell(row, 10, x.get("bookedHours"), st.decimal);
            cell(row, 11, x.get("customers"), st.integer);
            cell(row, 12, x.get("earned"), st.money);
            cell(row, 13, x.get("averageValue"), st.money);
            Object share = x.get("share");
            cell(row, 14, share instanceof Number n ? n.doubleValue() / 100 : null, st.percent);
            cell(row, 15, x.get("rating"), st.decimal);
            cell(row, 16, x.get("topService"), st.text);
        }
        if (r > 1) total(s, st, r, new int[]{4, 5, 6, 7, 8, 10, 12},
                new CellStyle[]{st.integerBold, st.integerBold, st.integerBold, st.integerBold, st.integerBold, st.decimalBold, st.moneyBold});
        finish(s, 17, new int[]{22, 16, 18, 8, 10, 11, 10, 10, 10, 14, 13, 11, 14, 16, 15, 8, 24});
    }

    private void customers(XSSFWorkbook wb, Styles st, Map<String, Object> d) {
        Sheet s = sheet(wb, "Services", st, new String[]{"Service", "List price", "Bookings", "Completed", "Cancelled", "Customers", "Earned"});
        int r = 1;
        for (Map<String, Object> x : list(d.get("services"))) {
            Row row = s.createRow(r++);
            cell(row, 0, x.get("name"), st.textBold);
            cell(row, 1, x.get("listPrice"), st.money);
            cell(row, 2, x.get("bookings"), st.integer);
            cell(row, 3, x.get("completed"), st.integer);
            cell(row, 4, x.get("cancelled"), st.integer);
            cell(row, 5, x.get("customers"), st.integer);
            cell(row, 6, x.get("earned"), st.money);
        }
        if (r > 1) total(s, st, r, new int[]{2, 3, 4, 6}, new CellStyle[]{st.integerBold, st.integerBold, st.integerBold, st.moneyBold});
        finish(s, 7, new int[]{26, 14, 11, 12, 12, 12, 16});

        Sheet c = sheet(wb, "Top customers", st, new String[]{"Rank", "Customer", "Email", "Visits", "No-shows", "Spend", "Last visit"});
        r = 1;
        for (Map<String, Object> x : list(d.get("topCustomers"))) {
            Row row = c.createRow(r);
            cell(row, 0, r, st.integer);
            cell(row, 1, x.get("name"), st.textBold);
            cell(row, 2, x.get("email"), st.text);
            cell(row, 3, x.get("visits"), st.integer);
            cell(row, 4, x.get("noShows"), st.integer);
            cell(row, 5, x.get("spend"), st.money);
            cell(row, 6, date(x.get("lastVisit")), st.text);
            r++;
        }
        finish(c, 7, new int[]{7, 22, 30, 9, 10, 14, 14});

        Sheet a = sheet(wb, "Customers at risk", st, new String[]{"Customer", "Email", "Phone", "Visits", "Total spend", "Last visit"});
        r = 1;
        for (Map<String, Object> x : list(d.get("atRisk"))) {
            Row row = a.createRow(r++);
            cell(row, 0, x.get("name"), st.textBold);
            cell(row, 1, x.get("email"), st.text);
            cell(row, 2, x.get("phone"), st.text);
            cell(row, 3, x.get("visits"), st.integer);
            cell(row, 4, x.get("spend"), st.money);
            cell(row, 5, date(x.get("lastVisit")), st.text);
        }
        if (r == 1) cell(a.createRow(1), 0, "No regular customers have gone quiet.", st.note);
        finish(a, 6, new int[]{22, 30, 16, 9, 14, 14});

        Sheet v = sheet(wb, "Reviews", st, new String[]{"Date", "Customer", "Stars", "Comment", "Replied"});
        r = 1;
        for (Map<String, Object> x : list(d.get("latestReviews"))) {
            Row row = v.createRow(r++);
            cell(row, 0, date(x.get("createdAt")), st.text);
            cell(row, 1, x.get("customer"), st.text);
            cell(row, 2, x.get("rating"), st.integer);
            cell(row, 3, x.get("comment"), st.wrap);
            cell(row, 4, Boolean.TRUE.equals(x.get("replied")) ? "Yes" : "No", st.text);
        }
        r++;
        Row head = v.createRow(r++);
        cell(head, 0, "Stars", st.header);
        cell(head, 1, "Reviews", st.header);
        for (Map<String, Object> x : list(d.get("ratings"))) {
            Row row = v.createRow(r++);
            cell(row, 0, num(x.get("stars")) + " star", st.text);
            cell(row, 1, x.get("count"), st.integer);
        }
        finish(v, 5, new int[]{14, 20, 8, 60, 9});
    }

    // ------------------------------------------------------------------ helpers

    private static Sheet sheet(XSSFWorkbook wb, String name, Styles st, String[] headers) {
        Sheet s = wb.createSheet(name);
        Row h = s.createRow(0);
        h.setHeightInPoints(22);
        for (int i = 0; i < headers.length; i++) cell(h, i, headers[i], st.header);
        s.createFreezePane(1, 1);
        return s;
    }

    private static void finish(Sheet s, int cols, int[] widths) {
        for (int i = 0; i < cols && i < widths.length; i++) s.setColumnWidth(i, widths[i] * 256);
        if (s.getLastRowNum() > 0) s.setAutoFilter(new CellRangeAddress(0, s.getLastRowNum(), 0, cols - 1));
    }

    private static void total(Sheet s, Styles st, int r, int[] cols, CellStyle[] styles) {
        Row row = s.createRow(r);
        cell(row, 0, "Total", st.textBold);
        for (int i = 0; i < cols.length; i++) {
            String col = CellReferenceCol(cols[i]);
            Cell c = row.createCell(cols[i]);
            c.setCellFormula("SUM(" + col + "2:" + col + r + ")");
            c.setCellStyle(styles[i]);
        }
    }

    private static String CellReferenceCol(int idx) {
        return org.apache.poi.ss.util.CellReference.convertNumToColString(idx);
    }

    private static int kv(Sheet s, Styles st, int r, String k, String v) {
        Row row = s.createRow(r);
        cell(row, 0, k, st.label);
        cell(row, 1, v, st.text);
        return r + 1;
    }

    private static String[] hoursHeader() {
        String[] h = new String[25];
        h[0] = "Day";
        for (int i = 0; i < 24; i++) h[i + 1] = (((i + 11) % 12) + 1) + (i < 12 ? "am" : "pm");
        return h;
    }

    private static void cell(Row row, int col, Object v, CellStyle style) {
        Cell c = row.createCell(col);
        if (v instanceof Number n) c.setCellValue(n.doubleValue());
        else if (v != null) c.setCellValue(String.valueOf(v));
        c.setCellStyle(style);
    }

    private static String date(Object v) {
        if (v == null) return "";
        String s = String.valueOf(v);
        return s.length() >= 10 ? s.substring(0, 10) : s;
    }

    private static String method(String m) {
        return switch (m) {
            case "JAZZCASH" -> "JazzCash";
            case "EASYPAISA" -> "Easypaisa";
            case "BANK_TRANSFER" -> "Bank transfer";
            case "RAAST" -> "Raast";
            case "CARD_AT_VENUE" -> "Card at the venue";
            case "CASH" -> "Cash";
            default -> "Other";
        };
    }

    private static int num(Object v) {
        return v instanceof Number n ? n.intValue() : 0;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> map(Object v) {
        return v instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> list(Object v) {
        return v instanceof List<?> l ? (List<Map<String, Object>>) l : new ArrayList<>();
    }

    /** Workbook styles: Duemet navy headers, PKR money, percent and integer formats, a total row. */
    private static final class Styles {
        final CellStyle title, header, label, text, textBold, wrap, note, money, moneyBold, integer, integerBold, decimal, decimalBold, percent;

        Styles(XSSFWorkbook wb, String currency) {
            DataFormat df = wb.createDataFormat();
            XSSFFont white = wb.createFont();
            white.setBold(true);
            white.setColor(new XSSFColor(new byte[]{(byte) 255, (byte) 255, (byte) 255}, null));
            XSSFFont bold = wb.createFont();
            bold.setBold(true);
            XSSFFont big = wb.createFont();
            big.setBold(true);
            big.setFontHeightInPoints((short) 16);
            big.setColor(new XSSFColor(new byte[]{15, 27, 51}, null));
            XSSFFont muted = wb.createFont();
            muted.setItalic(true);
            muted.setColor(new XSSFColor(new byte[]{90, 104, (byte) 133}, null));

            title = wb.createCellStyle();
            title.setFont(big);
            title.setVerticalAlignment(VerticalAlignment.CENTER);

            XSSFCellStyle h = wb.createCellStyle();
            h.setFont(white);
            h.setFillForegroundColor(new XSSFColor(new byte[]{15, 27, 51}, null));
            h.setFillPattern(FillPatternType.SOLID_FOREGROUND);
            h.setVerticalAlignment(VerticalAlignment.CENTER);
            h.setBorderBottom(BorderStyle.MEDIUM);
            h.setBottomBorderColor(new XSSFColor(new byte[]{37, 99, (byte) 235}, null));
            header = h;

            XSSFCellStyle l = wb.createCellStyle();
            l.setFont(bold);
            l.setFillForegroundColor(new XSSFColor(new byte[]{(byte) 232, (byte) 239, (byte) 254}, null));
            l.setFillPattern(FillPatternType.SOLID_FOREGROUND);
            label = l;

            text = wb.createCellStyle();
            textBold = wb.createCellStyle();
            textBold.setFont(bold);
            wrap = wb.createCellStyle();
            wrap.setWrapText(true);
            wrap.setVerticalAlignment(VerticalAlignment.TOP);
            note = wb.createCellStyle();
            note.setFont(muted);
            note.setWrapText(true);

            String moneyFmt = "\"" + currency + " \"#,##0";
            money = wb.createCellStyle();
            money.setDataFormat(df.getFormat(moneyFmt));
            integer = wb.createCellStyle();
            integer.setDataFormat(df.getFormat("#,##0"));
            decimal = wb.createCellStyle();
            decimal.setDataFormat(df.getFormat("#,##0.0"));
            percent = wb.createCellStyle();
            percent.setDataFormat(df.getFormat("0.0%"));

            moneyBold = totalStyle(wb, bold, df.getFormat(moneyFmt));
            integerBold = totalStyle(wb, bold, df.getFormat("#,##0"));
            decimalBold = totalStyle(wb, bold, df.getFormat("#,##0.0"));
        }

        private static CellStyle totalStyle(XSSFWorkbook wb, XSSFFont bold, short fmt) {
            XSSFCellStyle s = wb.createCellStyle();
            s.setFont(bold);
            s.setDataFormat(fmt);
            s.setBorderTop(BorderStyle.THIN);
            return s;
        }
    }
}
