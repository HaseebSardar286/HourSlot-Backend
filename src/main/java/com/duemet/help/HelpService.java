package com.duemet.help;

import com.duemet.media.services.ImageUploadValidator;
import com.duemet.media.services.ObjectStorageService;
import com.duemet.shared.jdbc.JdbcSupport;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.*;

/**
 * In-app help: articles (Help Centre and the "?" panel on each page), guided tours and field tips.
 * Super admins edit all of it in Admin → Help content; nothing here is fixed in code.
 */
@Service
public class HelpService {

    public static final Set<String> AUDIENCES = Set.of("CUSTOMER", "OWNER", "PROVIDER", "STAFF");

    private static final String ARTICLE_COLS = """
            id, slug, category, audiences, page_paths AS "pagePaths", title, summary, body, title_ur AS "titleUr",
            summary_ur AS "summaryUr", body_ur AS "bodyUr", video_url AS "videoUrl", sort_order AS "sortOrder",
            published, helpful_yes AS "helpfulYes", helpful_no AS "helpfulNo", updated_at AS "updatedAt"
            """;

    private final JdbcSupport jdbc;
    private final ObjectStorageService storage;
    private final ObjectMapper json;
    private final String uploadDir;

    public HelpService(JdbcSupport jdbc, ObjectStorageService storage, ObjectMapper json,
                       @Value("${app.upload.dir:uploads}") String uploadDir) {
        this.jdbc = jdbc;
        this.storage = storage;
        this.json = json;
        this.uploadDir = uploadDir;
    }

    // ================================================================== public reads

    /** Published articles for an audience (or all), optionally searched (English and Urdu). Bodies included. */
    public List<Map<String, Object>> articles(String audience, String query) {
        String aud = audience == null || audience.isBlank() ? null : audience.trim().toUpperCase(Locale.ROOT);
        String q = query == null || query.isBlank() ? null : "%" + query.trim().toLowerCase(Locale.ROOT) + "%";
        return jdbc.jdbc().queryForList("SELECT " + ARTICLE_COLS + """
                 FROM help_articles
                WHERE published
                  AND (CAST(:a AS TEXT) IS NULL OR (',' || audiences || ',') LIKE '%,' || :a || ',%')
                  AND (CAST(:q AS TEXT) IS NULL OR lower(title || ' ' || COALESCE(summary, '') || ' ' || body || ' '
                       || COALESCE(title_ur, '') || ' ' || COALESCE(body_ur, '')) LIKE :q)
                ORDER BY sort_order, title
                """, jdbc.params().addValue("a", aud).addValue("q", q).getValues());
    }

    public Map<String, Object> article(String slug) {
        return jdbc.jdbc().queryForList("SELECT " + ARTICLE_COLS + " FROM help_articles WHERE slug = :s AND published",
                Map.of("s", slug)).stream().findFirst().orElseThrow(() -> new NoSuchElementException("Help article not found."));
    }

    /** Articles for the "?" panel: those whose page list matches this page, for this audience. */
    public List<Map<String, Object>> forPage(String path, String audience) {
        List<Map<String, Object>> all = articles(audience, null);
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> a : all) {
            if (matchesPage((String) a.get("pagePaths"), path)) {
                out.add(a);
            }
        }
        return out;
    }

    /** "/business/bookings*" matches the page and everything under it; without * only that exact page. */
    static boolean matchesPage(String patterns, String path) {
        if (patterns == null || path == null) {
            return false;
        }
        String p = path.length() > 1 && path.endsWith("/") ? path.substring(0, path.length() - 1) : path;
        for (String raw : patterns.split(",")) {
            String pat = raw.trim();
            if (pat.isEmpty()) continue;
            if (pat.endsWith("*")) {
                String base = pat.substring(0, pat.length() - 1);
                if (base.endsWith("/")) base = base.substring(0, base.length() - 1);
                // Whole path segments only: /b/* must not match /business/…
                if (p.equals(base) || p.startsWith(base + "/")) return true;
            } else if (p.equals(pat)) {
                return true;
            }
        }
        return false;
    }

    @Transactional
    public Map<String, Object> feedback(String slug, boolean helpful) {
        int n = jdbc.update(helpful
                        ? "UPDATE help_articles SET helpful_yes = helpful_yes + 1 WHERE slug = :s AND published"
                        : "UPDATE help_articles SET helpful_no = helpful_no + 1 WHERE slug = :s AND published",
                jdbc.params().addValue("s", slug));
        if (n == 0) {
            throw new NoSuchElementException("Help article not found.");
        }
        return Map.of("ok", true);
    }

    public List<Map<String, Object>> tours(String path, String audience) {
        String aud = audience == null ? "" : audience.trim().toUpperCase(Locale.ROOT);
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> t : allTours()) {
            if (!Boolean.TRUE.equals(t.get("active"))) continue;
            if (path != null && !matchesPage((String) t.get("pagePath"), path)) continue;
            if (!aud.isEmpty() && !("," + t.get("audiences") + ",").contains("," + aud + ",")) continue;
            out.add(t);
        }
        return out;
    }

    public List<Map<String, Object>> tips() {
        return jdbc.jdbc().queryForList("""
                SELECT tip_key AS "key", label, page_path AS "pagePath", text, text_ur AS "textUr", updated_at AS "updatedAt"
                FROM help_tips ORDER BY page_path NULLS LAST, label
                """, Map.of());
    }

    // ================================================================== admin: articles

    public List<Map<String, Object>> adminArticles() {
        return jdbc.jdbc().queryForList("SELECT " + ARTICLE_COLS + " FROM help_articles ORDER BY sort_order, title", Map.of());
    }

    public Map<String, Object> adminArticle(long id) {
        return jdbc.jdbc().queryForList("SELECT " + ARTICLE_COLS + " FROM help_articles WHERE id = :id", Map.of("id", id))
                .stream().findFirst().orElseThrow(() -> new NoSuchElementException("Help article not found."));
    }

    @Transactional
    public Map<String, Object> saveArticle(Long id, Map<String, Object> body, Long adminId) {
        String title = required(body.get("title"), "Title", 160);
        String text = required(body.get("body"), "Article text", 40_000);
        String slug = slug(body.get("slug") == null || String.valueOf(body.get("slug")).isBlank() ? title : String.valueOf(body.get("slug")));
        String audiences = audiences(body.get("audiences"));
        var p = jdbc.params()
                .addValue("slug", slug)
                .addValue("category", optional(body.get("category"), 60, "General"))
                .addValue("aud", audiences)
                .addValue("pages", pages(body.get("pagePaths")))
                .addValue("title", title)
                .addValue("summary", optional(body.get("summary"), 300, null))
                .addValue("body", text)
                .addValue("titleUr", optional(body.get("titleUr"), 200, null))
                .addValue("summaryUr", optional(body.get("summaryUr"), 400, null))
                .addValue("bodyUr", optional(body.get("bodyUr"), 40_000, null))
                .addValue("video", videoUrl(body.get("videoUrl")))
                .addValue("sort", intValue(body.get("sortOrder"), 100))
                .addValue("pub", !Boolean.FALSE.equals(body.get("published")) && !"false".equals(String.valueOf(body.get("published"))))
                .addValue("u", adminId);
        if (jdbc.exists("SELECT count(*) FROM help_articles WHERE slug = :slug AND (CAST(:id AS BIGINT) IS NULL OR id <> :id)",
                p.addValue("id", id))) {
            throw new IllegalArgumentException("Another article already uses the link /help/" + slug + ". Change the link.");
        }
        if (id == null) {
            Long newId = jdbc.insert("""
                    INSERT INTO help_articles (slug, category, audiences, page_paths, title, summary, body, title_ur, summary_ur,
                                               body_ur, video_url, sort_order, published, updated_at, updated_by)
                    VALUES (:slug, :category, :aud, :pages, :title, :summary, :body, :titleUr, :summaryUr, :bodyUr, :video,
                            :sort, :pub, now(), :u)
                    """, p);
            return adminArticle(newId);
        }
        int n = jdbc.update("""
                UPDATE help_articles SET slug = :slug, category = :category, audiences = :aud, page_paths = :pages,
                       title = :title, summary = :summary, body = :body, title_ur = :titleUr, summary_ur = :summaryUr,
                       body_ur = :bodyUr, video_url = :video, sort_order = :sort, published = :pub, updated_at = now(),
                       updated_by = :u
                 WHERE id = :id
                """, p);
        if (n == 0) {
            throw new NoSuchElementException("Help article not found.");
        }
        return adminArticle(id);
    }

    @Transactional
    public void deleteArticle(long id) {
        jdbc.update("DELETE FROM help_articles WHERE id = :id", jdbc.params().addValue("id", id));
    }

    @Transactional
    public Map<String, Object> resetFeedback(long id) {
        jdbc.update("UPDATE help_articles SET helpful_yes = 0, helpful_no = 0 WHERE id = :id", jdbc.params().addValue("id", id));
        return adminArticle(id);
    }

    // ================================================================== admin: tours

    public List<Map<String, Object>> allTours() {
        List<Map<String, Object>> rows = jdbc.jdbc().queryForList("""
                SELECT tour_key AS "key", title, audiences, page_path AS "pagePath", steps::text AS steps, active, version,
                       updated_at AS "updatedAt"
                FROM help_tours ORDER BY audiences, title
                """, Map.of());
        for (Map<String, Object> r : rows) {
            try {
                r.put("steps", json.readValue(String.valueOf(r.get("steps")), List.class));
            } catch (IOException e) {
                r.put("steps", List.of());
            }
        }
        return rows;
    }

    @Transactional
    public Map<String, Object> saveTour(String key, Map<String, Object> body, boolean create) {
        String k = create ? slug(String.valueOf(body.getOrDefault("key", ""))) : key;
        if (create && jdbc.exists("SELECT count(*) FROM help_tours WHERE tour_key = :k", jdbc.params().addValue("k", k))) {
            throw new IllegalArgumentException("A tour called " + k + " already exists.");
        }
        Object stepsRaw = body.get("steps");
        if (!(stepsRaw instanceof List<?> steps)) {
            throw new IllegalArgumentException("Add at least one step.");
        }
        List<Map<String, Object>> clean = new ArrayList<>();
        for (Object o : steps) {
            if (!(o instanceof Map<?, ?> m)) continue;
            Map<String, Object> s = new LinkedHashMap<>();
            s.put("selector", optional(m.get("selector"), 200, "[data-tour=help-button]"));
            s.put("title", required(m.get("title"), "Step title", 120));
            s.put("text", required(m.get("text"), "Step text", 600));
            s.put("titleUr", optional(m.get("titleUr"), 160, null));
            s.put("textUr", optional(m.get("textUr"), 800, null));
            clean.add(s);
        }
        if (clean.isEmpty()) {
            throw new IllegalArgumentException("Add at least one step.");
        }
        String stepsJson;
        try {
            stepsJson = json.writeValueAsString(clean);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        boolean showAgain = Boolean.TRUE.equals(body.get("showAgain"));
        var p = jdbc.params().addValue("k", k)
                .addValue("title", required(body.get("title"), "Tour name", 120))
                .addValue("aud", audiences(body.get("audiences")))
                .addValue("path", required(body.get("pagePath"), "Page", 160))
                .addValue("steps", stepsJson)
                .addValue("active", !Boolean.FALSE.equals(body.get("active")))
                .addValue("bump", showAgain ? 1 : 0);
        if (create) {
            jdbc.update("""
                    INSERT INTO help_tours (tour_key, title, audiences, page_path, steps, active, updated_at)
                    VALUES (:k, :title, :aud, :path, CAST(:steps AS jsonb), :active, now())
                    """, p);
        } else if (jdbc.update("""
                UPDATE help_tours SET title = :title, audiences = :aud, page_path = :path, steps = CAST(:steps AS jsonb),
                       active = :active, version = version + :bump, updated_at = now()
                 WHERE tour_key = :k
                """, p) == 0) {
            throw new NoSuchElementException("Tour not found.");
        }
        return allTours().stream().filter(t -> k.equals(t.get("key"))).findFirst().orElseThrow();
    }

    @Transactional
    public void deleteTour(String key) {
        jdbc.update("DELETE FROM help_tours WHERE tour_key = :k", jdbc.params().addValue("k", key));
    }

    // ================================================================== admin: tips

    @Transactional
    public Map<String, Object> saveTip(String key, Map<String, Object> body, boolean create) {
        String k = create ? tipKey(String.valueOf(body.getOrDefault("key", ""))) : key;
        if (create && jdbc.exists("SELECT count(*) FROM help_tips WHERE tip_key = :k", jdbc.params().addValue("k", k))) {
            throw new IllegalArgumentException("A tip called " + k + " already exists.");
        }
        var p = jdbc.params().addValue("k", k)
                .addValue("label", required(body.get("label"), "Name", 120))
                .addValue("path", optional(body.get("pagePath"), 160, null))
                .addValue("text", required(body.get("text"), "Tip text", 500))
                .addValue("ur", optional(body.get("textUr"), 700, null));
        if (create) {
            jdbc.update("""
                    INSERT INTO help_tips (tip_key, label, page_path, text, text_ur, updated_at)
                    VALUES (:k, :label, :path, :text, :ur, now())
                    """, p);
        } else if (jdbc.update("""
                UPDATE help_tips SET label = :label, page_path = :path, text = :text, text_ur = :ur, updated_at = now()
                 WHERE tip_key = :k
                """, p) == 0) {
            throw new NoSuchElementException("Tip not found.");
        }
        return tips().stream().filter(t -> k.equals(t.get("key"))).findFirst().orElseThrow();
    }

    @Transactional
    public void deleteTip(String key) {
        jdbc.update("DELETE FROM help_tips WHERE tip_key = :k", jdbc.params().addValue("k", key));
    }

    // ================================================================== admin: images and page list

    /** Uploads a picture for an article and returns its public address (to paste as ![text](url)). */
    public Map<String, Object> uploadImage(MultipartFile file) {
        if (file == null || file.isEmpty()) {
            throw new IllegalArgumentException("Choose an image.");
        }
        if (file.getSize() > 8L * 1024 * 1024) {
            throw new IllegalArgumentException("The image must be 8 MB or smaller.");
        }
        try {
            byte[] bytes = file.getBytes();
            String type = file.getContentType() == null ? "" : file.getContentType();
            if (!ImageUploadValidator.isAllowed(type) || !ImageUploadValidator.hasImageSignature(bytes)) {
                throw new IllegalArgumentException("Upload a JPG, PNG or WebP image.");
            }
            String ext = ImageUploadValidator.extensionFor(type);
            String url;
            if (storage.isConfigured()) {
                url = storage.upload("help", "help", type, bytes, ext).publicUrl();
            } else {
                String name = "help-" + UUID.randomUUID() + ext;
                Path dir = Paths.get(uploadDir).toAbsolutePath().normalize().resolve("help");
                Files.createDirectories(dir);
                Files.write(dir.resolve(name), bytes);
                url = "/uploads/help/" + name;
            }
            return Map.of("url", url);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** Pages an admin can attach articles to: every owner menu page plus the customer pages. */
    public List<Map<String, Object>> pages() {
        List<Map<String, Object>> out = new ArrayList<>(jdbc.jdbc().queryForList("""
                SELECT menu_key AS "path", (CASE audience WHEN 'PROVIDER' THEN 'Solo provider' ELSE 'Business' END)
                       || ' · ' || group_label || ' › ' || label AS "label"
                FROM plan_menus ORDER BY audience, sort_order
                """, Map.of()));
        String[][] customer = {
                {"/profile/explore", "Customer · Explore"}, {"/profile/bookings", "Customer · Bookings"},
                {"/profile/requests", "Customer · Requests"}, {"/profile/jobs", "Customer · Jobs"},
                {"/profile/packages", "Customer · Packages"}, {"/profile/addresses", "Customer · Addresses"},
                {"/profile/support", "Customer · Help & support"}, {"/profile", "Customer · Account"},
                {"/profile/book", "Customer · Booking screen"}, {"/profile/business", "Customer · Provider profile"}};
        for (String[] c : customer) {
            out.add(Map.of("path", c[0], "label", c[1]));
        }
        return out;
    }

    // ================================================================== helpers

    private static String audiences(Object raw) {
        List<String> list = new ArrayList<>();
        if (raw instanceof Collection<?> c) {
            c.forEach(x -> list.add(String.valueOf(x)));
        } else if (raw != null) {
            list.addAll(Arrays.asList(String.valueOf(raw).split(",")));
        }
        LinkedHashSet<String> clean = new LinkedHashSet<>();
        for (String a : list) {
            String v = a.trim().toUpperCase(Locale.ROOT);
            if (AUDIENCES.contains(v)) clean.add(v);
        }
        if (clean.isEmpty()) {
            throw new IllegalArgumentException("Choose who it is for: customers, business owners, solo providers or staff.");
        }
        return String.join(",", clean);
    }

    private static String pages(Object raw) {
        List<String> list = new ArrayList<>();
        if (raw instanceof Collection<?> c) {
            c.forEach(x -> list.add(String.valueOf(x)));
        } else if (raw != null) {
            list.addAll(Arrays.asList(String.valueOf(raw).split(",")));
        }
        LinkedHashSet<String> clean = new LinkedHashSet<>();
        for (String p : list) {
            String v = p.trim();
            if (v.isEmpty()) continue;
            if (!v.matches("/[A-Za-z0-9_\\-/\\[\\]]*\\*?")) {
                throw new IllegalArgumentException("Pages must look like /business/bookings (add * for its sub-pages).");
            }
            clean.add(v);
        }
        return clean.isEmpty() ? null : String.join(",", clean);
    }

    private static String videoUrl(Object raw) {
        String v = raw == null ? null : String.valueOf(raw).trim();
        if (v == null || v.isEmpty()) return null;
        if (!v.matches("https://\\S{4,390}")) {
            throw new IllegalArgumentException("The video link must start with https:// (for example a YouTube link).");
        }
        return v;
    }

    private static String slug(String raw) {
        String s = raw == null ? "" : raw.trim().toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", "-").replaceAll("(^-|-$)", "");
        if (s.length() < 2) {
            throw new IllegalArgumentException("Give it a name of at least 2 letters or numbers.");
        }
        return s.length() > 80 ? s.substring(0, 80) : s;
    }

    private static String tipKey(String raw) {
        String s = raw == null ? "" : raw.trim().toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9.\\-]+", "-");
        if (!s.matches("[a-z0-9][a-z0-9.\\-]{1,79}")) {
            throw new IllegalArgumentException("Tip codes use letters, numbers, dots and dashes, like service.duration.");
        }
        return s;
    }

    private static String required(Object raw, String what, int max) {
        String v = raw == null ? "" : String.valueOf(raw).trim();
        if (v.isEmpty()) throw new IllegalArgumentException(what + " is required.");
        if (v.length() > max) throw new IllegalArgumentException(what + " must be " + max + " characters or fewer.");
        return v;
    }

    private static String optional(Object raw, int max, String fallback) {
        String v = raw == null ? "" : String.valueOf(raw).trim();
        if (v.isEmpty()) return fallback;
        return v.length() > max ? v.substring(0, max) : v;
    }

    private static int intValue(Object raw, int fallback) {
        if (raw instanceof Number n) return n.intValue();
        try {
            return Integer.parseInt(String.valueOf(raw).trim());
        } catch (RuntimeException e) {
            return fallback;
        }
    }
}
