package com.duemet.web.controller;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Server-side proxy for address search. Nominatim's usage policy forbids heavy per-keystroke browser
 * traffic: we cache results, throttle to one upstream request per second, and identify ourselves.
 * Swap {@code app.geocode.base-url} for a commercial geocoder at scale.
 */
@RestController
@RequestMapping("/api/public/geocode")
public class GeocodeController {

    private static final Logger log = LogManager.getLogger(GeocodeController.class);
    private static final int MAX_CACHE = 2000;
    private static final long MIN_GAP_MS = 1100;

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private final Map<String, String> cache = Collections.synchronizedMap(new LinkedHashMap<>(256, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, String> eldest) {
            return size() > MAX_CACHE;
        }
    });
    private long lastCallAt = 0;

    @Value("${app.geocode.base-url:https://nominatim.openstreetmap.org}")
    private String baseUrl;

    @Value("${app.frontend-base-url:http://localhost:3000}")
    private String frontendBaseUrl;

    @GetMapping(produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<String> search(@RequestParam("q") String query,
                                         @RequestParam(value = "limit", defaultValue = "1") int limit) {
        int n = Math.min(Math.max(limit, 1), 6);
        String q = query == null ? "" : query.trim();
        if (q.length() < 3 || q.length() > 200) {
            return ResponseEntity.badRequest().body("[]");
        }
        String key = n + "|" + q.toLowerCase(Locale.ROOT);
        String cached = cache.get(key);
        if (cached != null) {
            return ResponseEntity.ok(cached);
        }
        synchronized (this) {
            cached = cache.get(key);
            if (cached != null) {
                return ResponseEntity.ok(cached);
            }
            long wait = MIN_GAP_MS - (System.currentTimeMillis() - lastCallAt);
            if (wait > 1500) {
                return ResponseEntity.status(429).body("[]");
            }
            if (wait > 0) {
                try {
                    Thread.sleep(wait);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return ResponseEntity.status(503).body("[]");
                }
            }
            lastCallAt = System.currentTimeMillis();
            try {
                String url = baseUrl + "/search?format=json&accept-language=en&limit=" + n + "&q=" + URLEncoder.encode(q, StandardCharsets.UTF_8);
                HttpResponse<String> res = http.send(HttpRequest.newBuilder(URI.create(url))
                        .timeout(Duration.ofSeconds(8))
                        .header("User-Agent", "Duemet-Geocoder/1.0 (" + frontendBaseUrl + ")")
                        .header("Accept", "application/json")
                        .GET().build(), HttpResponse.BodyHandlers.ofString());
                if (res.statusCode() != 200) {
                    log.warn("Geocoder upstream status {}", res.statusCode());
                    return ResponseEntity.status(502).body("[]");
                }
                cache.put(key, res.body());
                return ResponseEntity.ok(res.body());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return ResponseEntity.status(503).body("[]");
            } catch (Exception e) {
                log.warn("Geocoder call failed: {}", e.getMessage());
                return ResponseEntity.status(502).body("[]");
            }
        }
    }
}
