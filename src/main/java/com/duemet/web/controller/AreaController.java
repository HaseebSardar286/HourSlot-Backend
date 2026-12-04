package com.duemet.web.controller;

import com.duemet.geo.services.GeoAreaService;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/** Saves an area picked from the worldwide search (signed-in users only, so the list isn't spammed). */
@RestController
@PreAuthorize("isAuthenticated()")
public class AreaController {

    private final GeoAreaService areas;

    public AreaController(GeoAreaService areas) {
        this.areas = areas;
    }

    @PostMapping("/api/geo/areas/resolve")
    public ResponseEntity<?> resolve(@RequestBody Map<String, Object> body) {
        return ResponseEntity.ok(areas.resolve(body));
    }
}
