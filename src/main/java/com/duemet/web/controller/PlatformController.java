package com.duemet.web.controller;

import com.duemet.organization.services.SystemSettingService;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.concurrent.TimeUnit;

/** Public platform settings the site needs: brand and contact, sign-up switches, maintenance, regional defaults. */
@RestController
@PreAuthorize("permitAll()") // read-only and public on purpose
public class PlatformController {

    private final SystemSettingService settings;

    public PlatformController(SystemSettingService settings) {
        this.settings = settings;
    }

    @GetMapping("/api/public/platform")
    public ResponseEntity<?> platform() {
        return ResponseEntity.ok().cacheControl(CacheControl.maxAge(60, TimeUnit.SECONDS).cachePublic())
                .body(settings.publicValues());
    }
}
