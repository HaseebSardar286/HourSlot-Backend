package com.duemet.web.controller;

import com.duemet.organization.services.PlanCatalogService;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Owner app: which feature each menu needs (set by super admins in Plans & limits → Menus). */
@RestController
public class PlanMenuController {

    private final PlanCatalogService catalog;

    public PlanMenuController(PlanCatalogService catalog) {
        this.catalog = catalog;
    }

    @GetMapping("/api/workspace/plan-menus")
    @PreAuthorize("hasAnyRole('BUSINESS_OWNER', 'BUSINESS_STAFF')")
    public ResponseEntity<?> menus() {
        // Only what the sidebar needs; server addresses stay admin-only.
        List<Map<String, Object>> out = catalog.menus().stream().map(m -> {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("key", m.get("key"));
            row.put("featureCode", m.get("featureCode"));
            row.put("whenLocked", m.get("whenLocked"));
            return row;
        }).toList();
        return ResponseEntity.ok(out);
    }
}
