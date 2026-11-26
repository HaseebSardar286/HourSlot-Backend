package com.duemet.web.controller;

import com.duemet.identity.repository.UserRepository;
import com.duemet.identity.security.CustomUserDetails;
import com.duemet.marketing.BusinessAnalyticsService;
import com.duemet.marketing.BusinessAnalyticsService.Filters;
import com.duemet.organization.services.TenancyService;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;
import java.util.Map;

/** Owner insights for multi-staff businesses: performance, team and customers & services. */
@RestController
@RequestMapping("/api/business/insights")
@PreAuthorize("hasRole('BUSINESS_OWNER')")
public class BusinessInsightsController {
    private final BusinessAnalyticsService analytics;
    private final TenancyService tenancy;
    private final UserRepository users;
    private final com.duemet.marketing.ReportExcelService excel;

    public BusinessInsightsController(BusinessAnalyticsService analytics, TenancyService tenancy, UserRepository users,
                                      com.duemet.marketing.ReportExcelService excel) {
        this.excel = excel;
        this.analytics = analytics;
        this.tenancy = tenancy;
        this.users = users;
    }

    private Long businessId(CustomUserDetails me) {
        return tenancy.requireBusinessForUser(users.findById(me.getId()).orElseThrow()).getId();
    }

    private Filters filters(CustomUserDetails me, String from, String to, Long branchId, Long staffId, Long serviceId) {
        return new Filters(businessId(me),
                from == null || from.isBlank() ? null : LocalDate.parse(from),
                to == null || to.isBlank() ? null : LocalDate.parse(to),
                branchId, staffId, serviceId);
    }

    /** Excel download: report = performance | team | customers | all, with the page's filters. */
    @GetMapping("/export")
    public ResponseEntity<byte[]> export(@RequestParam(defaultValue = "all") String report,
                                         @RequestParam(required = false) String from, @RequestParam(required = false) String to,
                                         @RequestParam(required = false) Long branchId, @RequestParam(required = false) Long staffId,
                                         @RequestParam(required = false) Long serviceId, @AuthenticationPrincipal CustomUserDetails me) {
        com.duemet.marketing.ReportExcelService.Kind kind;
        try {
            kind = com.duemet.marketing.ReportExcelService.Kind.valueOf(report.trim().toUpperCase());
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("report must be performance, team, customers or all.");
        }
        var business = tenancy.requireBusinessForUser(users.findById(me.getId()).orElseThrow());
        Filters f = filters(me, from, to, branchId, staffId, serviceId);
        Map<String, Object> options = analytics.options(business.getId());
        Map<String, String> labels = new java.util.HashMap<>();
        label(labels, "branch", options.get("branches"), branchId);
        label(labels, "staff", options.get("staff"), staffId);
        label(labels, "service", options.get("services"), serviceId);
        byte[] file = excel.build(kind, f, business.getName(), labels);
        String name = "duemet-" + (kind == com.duemet.marketing.ReportExcelService.Kind.ALL ? "full" : kind.name().toLowerCase()) + "-report-" + f.from() + "-to-" + f.to() + ".xlsx";
        return ResponseEntity.ok()
                .header(org.springframework.http.HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + name + "\"")
                .contentType(org.springframework.http.MediaType.parseMediaType(
                        "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"))
                .body(file);
    }

    @SuppressWarnings("unchecked")
    private static void label(Map<String, String> out, String key, Object rows, Long id) {
        if (id == null || !(rows instanceof java.util.List<?> list)) return;
        for (Object o : list) {
            Map<String, Object> m = (Map<String, Object>) o;
            if (m.get("id") instanceof Number n && n.longValue() == id) out.put(key, String.valueOf(m.get("name")));
        }
    }

    @GetMapping("/options")
    public ResponseEntity<?> options(@AuthenticationPrincipal CustomUserDetails me) {
        return ResponseEntity.ok(analytics.options(businessId(me)));
    }

    @GetMapping("/overview")
    public ResponseEntity<?> overview(@RequestParam(required = false) String from, @RequestParam(required = false) String to,
                                      @RequestParam(required = false) Long branchId, @RequestParam(required = false) Long staffId,
                                      @RequestParam(required = false) Long serviceId, @AuthenticationPrincipal CustomUserDetails me) {
        return ResponseEntity.ok(analytics.overview(filters(me, from, to, branchId, staffId, serviceId)));
    }

    @GetMapping("/team")
    public ResponseEntity<?> team(@RequestParam(required = false) String from, @RequestParam(required = false) String to,
                                  @RequestParam(required = false) Long branchId, @RequestParam(required = false) Long staffId,
                                  @RequestParam(required = false) Long serviceId, @AuthenticationPrincipal CustomUserDetails me) {
        return ResponseEntity.ok(analytics.team(filters(me, from, to, branchId, staffId, serviceId)));
    }

    @GetMapping("/customers")
    public ResponseEntity<?> customers(@RequestParam(required = false) String from, @RequestParam(required = false) String to,
                                       @RequestParam(required = false) Long branchId, @RequestParam(required = false) Long staffId,
                                       @RequestParam(required = false) Long serviceId, @AuthenticationPrincipal CustomUserDetails me) {
        return ResponseEntity.ok(analytics.customers(filters(me, from, to, branchId, staffId, serviceId)));
    }
}
