package com.duemet.geo.services;

import com.duemet.shared.jdbc.JdbcSupport;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;

/**
 * Areas (neighbourhoods) from OpenStreetMap, worldwide. A search returns areas already saved plus places from Photon
 * (OpenStreetMap search, free, no key); picking one saves it once (keyed by its OpenStreetMap id) so everyone who
 * chooses "DHA Phase 6" shares the same area. Admins can still add, edit, hide and merge (Admin → Areas).
 */
@Service
public class GeoAreaService {

    private static final Logger log = LogManager.getLogger(GeoAreaService.class);

    /** OpenStreetMap place types that make sense as a service area. */
    private static final List<String> PLACE_TAGS = List.of(
            "place:suburb", "place:neighbourhood", "place:quarter", "place:city_district", "place:borough",
            "place:village", "place:town", "place:hamlet", "place:locality", "place:city");

    /** Tables that point at an area (merging moves them to the kept area). */
    private static final List<String> REFERENCING = List.of("business_service_areas", "customer_addresses", "service_requests");

    private final JdbcSupport jdbc;
    private final ObjectMapper json;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(4)).build();
    private final String photonUrl;
    private final Map<String, List<Map<String, Object>>> cache = Collections.synchronizedMap(new LinkedHashMap<>(256, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, List<Map<String, Object>>> e) {
            return size() > 1000;
        }
    });

    public GeoAreaService(JdbcSupport jdbc, ObjectMapper json,
                          @Value("${app.geo.photon-url:https://photon.komoot.io}") String photonUrl) {
        this.jdbc = jdbc;
        this.json = json;
        this.photonUrl = photonUrl.replaceAll("/+$", "");
    }

    // ------------------------------------------------------------------ search + resolve

    /**
     * Areas matching {@code q}: saved ones first (any source), then new places from OpenStreetMap. Each result
     * carries either {@code id} (already saved) or {@code osmKey} (save it with {@link #resolve} when picked).
     */
    public List<Map<String, Object>> search(String q, String country, String city) {
        String text = q == null ? "" : q.trim();
        if (text.length() < 2) {
            return List.of();
        }
        String cc = country == null || country.isBlank() ? null : country.trim().toUpperCase(Locale.ROOT);
        String ct = city == null || city.isBlank() ? null : city.trim();

        List<Map<String, Object>> out = new ArrayList<>(jdbc.jdbc().queryForList("""
                SELECT id, name, city, region, country_code AS "countryCode", latitude AS lat, longitude AS lon,
                       osm_key AS "osmKey", source
                  FROM geo_areas
                 WHERE deleted_at IS NULL AND status = 'ACTIVE' AND merged_into_id IS NULL
                   AND (lower(name) LIKE :q OR lower(COALESCE(display_name, '')) LIKE :q)
                   AND (CAST(:cc AS TEXT) IS NULL OR country_code = :cc)
                   AND (CAST(:ct AS TEXT) IS NULL OR lower(city) = lower(:ct))
                 ORDER BY lower(name) = lower(:exact) DESC, name
                 LIMIT 8
                """, jdbc.params().addValue("q", "%" + text.toLowerCase(Locale.ROOT) + "%").addValue("exact", text)
                .addValue("cc", cc).addValue("ct", ct).getValues()));
        Set<String> seen = new HashSet<>();
        for (Map<String, Object> r : out) {
            r.put("saved", true);
            if (r.get("osmKey") != null) seen.add((String) r.get("osmKey"));
            seen.add(key(r));
        }
        for (Map<String, Object> p : photon(text + (ct != null ? " " + ct : ""), cc)) {
            if (seen.contains(p.get("osmKey")) || seen.contains(key(p))) continue;
            if (ct != null && p.get("city") != null && !ct.equalsIgnoreCase(String.valueOf(p.get("city")))) continue;
            seen.add(key(p));
            p.put("saved", false);
            out.add(p);
            if (out.size() >= 12) break;
        }
        return out;
    }

    private static String key(Map<String, Object> r) {
        return (String.valueOf(r.get("name")) + "|" + r.get("city") + "|" + r.get("countryCode")).toLowerCase(Locale.ROOT);
    }

    /** Photon places, filtered to area-like types and (optionally) one country. Cached; failures return nothing. */
    private List<Map<String, Object>> photon(String text, String countryCode) {
        String cacheKey = text.toLowerCase(Locale.ROOT) + "|" + countryCode;
        List<Map<String, Object>> hit = cache.get(cacheKey);
        if (hit != null) {
            return copy(hit);
        }
        StringBuilder url = new StringBuilder(photonUrl).append("/api/?limit=15&lang=en&q=")
                .append(URLEncoder.encode(text, StandardCharsets.UTF_8));
        for (String tag : PLACE_TAGS) {
            url.append("&osm_tag=").append(URLEncoder.encode(tag, StandardCharsets.UTF_8));
        }
        List<Map<String, Object>> out = new ArrayList<>();
        try {
            HttpResponse<String> res = http.send(HttpRequest.newBuilder(URI.create(url.toString()))
                    .timeout(Duration.ofSeconds(6)).header("User-Agent", "Duemet-Areas/1.0").GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            if (res.statusCode() != 200) {
                log.warn("Area search upstream status {}", res.statusCode());
                return out;
            }
            for (JsonNode f : json.readTree(res.body()).path("features")) {
                JsonNode p = f.path("properties");
                String cc = p.path("countrycode").asText("").toUpperCase(Locale.ROOT);
                if (countryCode != null && !countryCode.equals(cc)) continue;
                String name = p.path("name").asText("");
                if (name.isBlank()) continue;
                String type = p.path("osm_type").asText("");
                long id = p.path("osm_id").asLong(0);
                String city = firstNonBlank(p.path("city").asText(""), p.path("county").asText(""), p.path("state").asText(""));
                if ("city".equals(p.path("osm_value").asText("")) || name.equalsIgnoreCase(city)) {
                    city = name;
                }
                JsonNode coords = f.path("geometry").path("coordinates");
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("osmKey", type.isEmpty() || id == 0 ? null : type + id);
                row.put("name", name);
                row.put("city", city.isBlank() ? null : city);
                row.put("region", blank(p.path("state").asText("")));
                row.put("countryCode", cc.isBlank() ? null : cc);
                row.put("lat", coords.size() > 1 ? coords.get(1).asDouble() : null);
                row.put("lon", coords.size() > 1 ? coords.get(0).asDouble() : null);
                row.put("kind", p.path("osm_value").asText(""));
                row.put("source", "OSM");
                if (row.get("osmKey") != null) out.add(row);
            }
            cache.put(cacheKey, copy(out));
        } catch (Exception e) {
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            log.warn("Area search failed: {}", e.getMessage());
        }
        return out;
    }

    private static List<Map<String, Object>> copy(List<Map<String, Object>> rows) {
        List<Map<String, Object>> c = new ArrayList<>();
        rows.forEach(r -> c.add(new LinkedHashMap<>(r)));
        return c;
    }

    /**
     * Saves a picked OpenStreetMap place once and returns the area (or the saved one it was merged into). A saved
     * area ({@code id}) is returned as is.
     */
    @Transactional
    public Map<String, Object> resolve(Map<String, Object> body) {
        if (body.get("id") instanceof Number n) {
            return area(followMerges(n.longValue()));
        }
        String osmKey = str(body.get("osmKey"));
        if (osmKey == null || !osmKey.matches("[NWR][0-9]{1,15}")) {
            throw new IllegalArgumentException("Choose an area from the list.");
        }
        Optional<Long> existing = jdbc.jdbc().queryForList("SELECT id FROM geo_areas WHERE osm_key = :k",
                jdbc.params().addValue("k", osmKey), Long.class).stream().findFirst();
        if (existing.isPresent()) {
            return area(followMerges(existing.get()));
        }
        String name = required(body.get("name"), "Area name", 128);
        String city = Optional.ofNullable(str(body.get("city"))).orElse(name);
        String cc = Optional.ofNullable(str(body.get("countryCode"))).map(s -> s.toUpperCase(Locale.ROOT)).orElse("");
        if (!cc.matches("[A-Z]{2}")) {
            throw new IllegalArgumentException("That place has no country; choose another.");
        }
        Long id = jdbc.insert("""
                INSERT INTO geo_areas (country_code, region, city, name, slug, latitude, longitude, status, source, osm_key,
                                       display_name, created_at)
                VALUES (:cc, :region, :city, :name, :slug, :lat, :lon, 'ACTIVE', 'OSM', :k, :display, now())
                ON CONFLICT (osm_key) WHERE osm_key IS NOT NULL DO NOTHING
                """, jdbc.params().addValue("cc", cc).addValue("region", trim(str(body.get("region")), 128))
                .addValue("city", trim(city, 128)).addValue("name", name)
                .addValue("slug", slug(name + "-" + city + "-" + osmKey))
                .addValue("lat", num(body.get("lat"))).addValue("lon", num(body.get("lon")))
                .addValue("k", osmKey).addValue("display", trim(name + ", " + city, 300)));
        if (id == null) { // saved by someone else a moment ago
            id = jdbc.jdbc().queryForObject("SELECT id FROM geo_areas WHERE osm_key = :k", jdbc.params().addValue("k", osmKey), Long.class);
        }
        return area(id);
    }

    private long followMerges(long id) {
        long cur = id;
        for (int i = 0; i < 10; i++) {
            Long next = jdbc.jdbc().queryForList("SELECT merged_into_id FROM geo_areas WHERE id = :id",
                    jdbc.params().addValue("id", cur), Long.class).stream().filter(Objects::nonNull).findFirst().orElse(null);
            if (next == null) return cur;
            cur = next;
        }
        return cur;
    }

    public Map<String, Object> area(long id) {
        return jdbc.jdbc().queryForList("""
                SELECT id, name, city, region, country_code AS "countryCode", latitude AS lat, longitude AS lon,
                       osm_key AS "osmKey", source, status
                  FROM geo_areas WHERE id = :id AND deleted_at IS NULL
                """, Map.of("id", id)).stream().findFirst().orElseThrow(() -> new NoSuchElementException("Area not found."));
    }

    // ------------------------------------------------------------------ admin

    /** Every area with where it came from and how many places use it. */
    public List<Map<String, Object>> adminList() {
        StringBuilder usage = new StringBuilder();
        for (String t : REFERENCING) {
            if (!usage.isEmpty()) usage.append(" + ");
            usage.append("(SELECT count(*) FROM ").append(t).append(" x WHERE x.geo_area_id = g.id)");
        }
        return jdbc.jdbc().queryForList("""
                SELECT g.id, g.name, g.city, g.region, g.country_code AS "countryCode", g.latitude AS lat, g.longitude AS lon,
                       g.status, g.source, g.osm_key AS "osmKey", g.merged_into_id AS "mergedIntoId", g.created_at AS "createdAt",
                """ + usage + """
                        AS "usage"
                  FROM geo_areas g
                 WHERE g.deleted_at IS NULL
                 ORDER BY g.country_code, g.city, g.name
                """, Map.of());
    }

    @Transactional
    public void setStatus(long id, String status) {
        String s = status == null ? "" : status.trim().toUpperCase(Locale.ROOT);
        if (!s.equals("ACTIVE") && !s.equals("HIDDEN")) {
            throw new IllegalArgumentException("Status must be ACTIVE or HIDDEN.");
        }
        jdbc.update("UPDATE geo_areas SET status = :s, updated_at = now() WHERE id = :id AND merged_into_id IS NULL",
                jdbc.params().addValue("s", s).addValue("id", id));
    }

    /** Moves everything that uses {@code fromId} to {@code intoId} and retires the duplicate. */
    @Transactional
    public Map<String, Object> merge(long fromId, long intoId) {
        if (fromId == intoId) {
            throw new IllegalArgumentException("Choose a different area to merge into.");
        }
        long target = followMerges(intoId);
        if (target == fromId) {
            throw new IllegalArgumentException("That would merge an area into itself.");
        }
        area(fromId);
        area(target);
        int moved = 0;
        for (String t : REFERENCING) {
            moved += jdbc.update("UPDATE " + t + " SET geo_area_id = :to WHERE geo_area_id = :from",
                    jdbc.params().addValue("to", target).addValue("from", fromId));
        }
        jdbc.update("UPDATE geo_areas SET status = 'MERGED', merged_into_id = :to, updated_at = now() WHERE id = :from",
                jdbc.params().addValue("to", target).addValue("from", fromId));
        return Map.of("moved", moved, "into", area(target));
    }

    // ------------------------------------------------------------------ helpers

    private static String firstNonBlank(String... v) {
        for (String s : v) if (s != null && !s.isBlank()) return s;
        return "";
    }

    private static String blank(String s) {
        return s == null || s.isBlank() ? null : s;
    }

    private static String str(Object o) {
        return o == null || String.valueOf(o).isBlank() ? null : String.valueOf(o).trim();
    }

    private static String trim(String s, int max) {
        return s == null ? null : s.length() > max ? s.substring(0, max) : s;
    }

    private static Double num(Object o) {
        if (o instanceof Number n) return n.doubleValue();
        try {
            return o == null ? null : Double.parseDouble(String.valueOf(o));
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static String required(Object o, String what, int max) {
        String s = str(o);
        if (s == null) throw new IllegalArgumentException(what + " is required.");
        return trim(s, max);
    }

    private static String slug(String s) {
        String v = s.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", "-").replaceAll("(^-|-$)", "");
        return v.length() > 150 ? v.substring(0, 150) : v;
    }
}
