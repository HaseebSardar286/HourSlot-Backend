package com.duemet.community.services;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.duemet.shared.jdbc.JdbcSupport;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Social community feed: posts (with photos/videos), reviews and questions, threaded replies,
 * likes and @mentions of businesses / individual providers.
 *
 * Mentions are written inline in the text as {@code @[Display name](b:123)}; the server resolves
 * every token against the businesses table and stores the verified list in a JSONB column, so
 * the client can render links and the feed can be filtered by mentioned business.
 */
@Service
public class CommunityFeedService {
    private static final Pattern MENTION = Pattern.compile("@\\[([^\\]]{1,120})\\]\\(b:(\\d{1,18})\\)");
    private static final Set<String> POST_TYPES = Set.of("POST", "REVIEW", "QUESTION");
    private static final int MAX_MEDIA = 6;
    private static final int MAX_BODY = 5000;

    private final JdbcSupport jdbc;
    private final ObjectMapper json;

    public CommunityFeedService(JdbcSupport jdbc, ObjectMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    // ---------------------------------------------------------------- feed

    private static final String POST_SELECT = """
            SELECT p.id, p.community_id, c.name AS community_name, p.post_type, p.rating, p.title, p.body,
                   p.media::text AS media, p.mentions::text AS mentions, p.created_at, p.author_user_id,
                   u.first_name, u.last_name,
                   ab.id AS author_business_id, ab.name AS author_business_name, ab.slug AS author_business_slug,
                   ab.listing_mode AS author_listing_mode, ab.is_verified AS author_verified,
                   tb.id AS target_id, tb.name AS target_name, tb.slug AS target_slug,
                   tb.listing_mode AS target_listing_mode, tb.is_verified AS target_verified,
                   (SELECT COUNT(*) FROM community_reactions r WHERE r.post_id = p.id) AS like_count,
                   (SELECT COUNT(*) FROM community_comments cc
                      WHERE cc.post_id = p.id AND cc.deleted_at IS NULL AND cc.status = 'PUBLISHED') AS comment_count,
                   EXISTS (SELECT 1 FROM community_reactions r
                      WHERE r.post_id = p.id AND r.user_id = :viewerId) AS liked_by_me
            FROM community_posts p
            JOIN users u ON u.id = p.author_user_id
            LEFT JOIN communities c ON c.id = p.community_id
            LEFT JOIN businesses tb ON tb.id = p.provider_business_id
            LEFT JOIN LATERAL (
                SELECT b.id, b.name, b.slug, b.listing_mode, b.is_verified
                FROM organization_members om
                JOIN businesses b ON b.organization_id = om.organization_id AND b.deleted_at IS NULL
                WHERE om.user_id = p.author_user_id AND om.deleted_at IS NULL
                ORDER BY b.id LIMIT 1
            ) ab ON TRUE
            """;

    @Transactional(readOnly = true)
    public Map<String, Object> feed(Long viewerId, Long communityId, String type, Long businessId, Long authorId,
                                    String query, String sort, Long beforeId, int limit) {
        int size = Math.max(1, Math.min(limit, 30));
        StringBuilder where = new StringBuilder(" WHERE p.deleted_at IS NULL AND p.status = 'PUBLISHED'");
        var params = jdbc.params()
                .addValue("viewerId", viewerId == null ? -1L : viewerId)
                .addValue("limit", size + 1);
        if (communityId != null) {
            where.append(" AND p.community_id = :communityId");
            params.addValue("communityId", communityId);
        }
        if (type != null && POST_TYPES.contains(type.toUpperCase())) {
            where.append(" AND p.post_type = :type");
            params.addValue("type", type.toUpperCase());
        }
        if (businessId != null) {
            where.append(" AND (p.provider_business_id = :bid OR p.mentions @> CAST(:bidJson AS jsonb))");
            params.addValue("bid", businessId).addValue("bidJson", "[{\"id\":" + businessId + "}]");
        }
        if (authorId != null) {
            where.append(" AND p.author_user_id = :authorId");
            params.addValue("authorId", authorId);
        }
        if (query != null && !query.isBlank()) {
            where.append(" AND (p.body ILIKE :q OR p.title ILIKE :q)");
            params.addValue("q", "%" + query.trim().replace("%", "\\%") + "%");
        }
        boolean top = "top".equalsIgnoreCase(sort);
        if (beforeId != null && !top) {
            where.append(" AND p.id < :beforeId");
            params.addValue("beforeId", beforeId);
        }
        if (top && beforeId != null) {
            // "Top" is a single ranked page; no cursor paging.
            return Map.of("items", List.of(), "nextCursor", "");
        }
        // PostgreSQL can't use select-list aliases inside an ORDER BY expression, so "top" ranks
        // over a wrapped query where like_count / comment_count are real columns.
        String sql = top
                ? "SELECT * FROM (" + POST_SELECT + where + ") ranked"
                        + " ORDER BY ranked.like_count + ranked.comment_count * 2 DESC, ranked.id DESC LIMIT :limit"
                : POST_SELECT + where + " ORDER BY p.id DESC LIMIT :limit";
        List<Map<String, Object>> rows = jdbc.jdbc().query(sql, params, (rs, i) -> postRow(rs));
        boolean more = rows.size() > size;
        List<Map<String, Object>> items = more ? rows.subList(0, size) : rows;
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("items", items);
        out.put("nextCursor", more && !top ? String.valueOf(items.get(items.size() - 1).get("id")) : "");
        return out;
    }

    @Transactional(readOnly = true)
    public Map<String, Object> post(Long viewerId, Long postId) {
        var params = jdbc.params().addValue("viewerId", viewerId == null ? -1L : viewerId).addValue("id", postId);
        List<Map<String, Object>> rows = jdbc.jdbc().query(
                POST_SELECT + " WHERE p.id = :id AND p.deleted_at IS NULL AND p.status = 'PUBLISHED'",
                params, (rs, i) -> postRow(rs));
        if (rows.isEmpty()) throw new IllegalArgumentException("This post is no longer available.");
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("post", rows.get(0));
        out.put("comments", comments(postId));
        return out;
    }

    private List<Map<String, Object>> comments(Long postId) {
        return jdbc.jdbc().query("""
                SELECT cc.id, cc.parent_comment_id, cc.body, cc.mentions::text AS mentions, cc.created_at,
                       cc.author_user_id, u.first_name, u.last_name,
                       ab.name AS author_business_name, ab.slug AS author_business_slug,
                       ab.listing_mode AS author_listing_mode, ab.is_verified AS author_verified
                FROM community_comments cc
                JOIN users u ON u.id = cc.author_user_id
                LEFT JOIN LATERAL (
                    SELECT b.name, b.slug, b.listing_mode, b.is_verified
                    FROM organization_members om
                    JOIN businesses b ON b.organization_id = om.organization_id AND b.deleted_at IS NULL
                    WHERE om.user_id = cc.author_user_id AND om.deleted_at IS NULL
                    ORDER BY b.id LIMIT 1
                ) ab ON TRUE
                WHERE cc.post_id = :postId AND cc.deleted_at IS NULL AND cc.status = 'PUBLISHED'
                ORDER BY cc.created_at, cc.id
                """, jdbc.params().addValue("postId", postId), (rs, i) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", rs.getLong("id"));
            m.put("parentId", JdbcSupport.getLong(rs, "parent_comment_id"));
            m.put("body", rs.getString("body"));
            m.put("mentions", readList(rs.getString("mentions")));
            m.put("createdAt", JdbcSupport.localDateTime(rs, "created_at"));
            m.put("author", author(rs.getLong("author_user_id"), rs.getString("first_name"), rs.getString("last_name"),
                    rs.getString("author_business_name"), rs.getString("author_business_slug"),
                    rs.getString("author_listing_mode"), JdbcSupport.getBoolean(rs, "author_verified")));
            return m;
        });
    }

    // ---------------------------------------------------------------- writes

    @Transactional
    public Map<String, Object> createPost(Long userId, Long communityId, String type, String title, String body,
                                          Integer rating, Long reviewedBusinessId, List<Map<String, Object>> media) {
        String postType = type == null ? "POST" : type.toUpperCase();
        if (!POST_TYPES.contains(postType)) throw new IllegalArgumentException("Unknown post type.");
        String text = body == null ? "" : body.trim();
        List<Map<String, Object>> cleanMedia = cleanMedia(media);
        if (text.isEmpty() && cleanMedia.isEmpty()) throw new IllegalArgumentException("Write something or add a photo or video.");
        if (text.length() > MAX_BODY) throw new IllegalArgumentException("Posts can be up to " + MAX_BODY + " characters.");
        if (communityId != null && !jdbc.exists("SELECT COUNT(*) FROM communities WHERE id = :id AND status = 'ACTIVE'",
                jdbc.params().addValue("id", communityId))) {
            throw new IllegalArgumentException("Community not found.");
        }
        List<Map<String, Object>> mentions = resolveMentions(text);
        Long target = null;
        Integer stars = null;
        if ("REVIEW".equals(postType)) {
            target = reviewedBusinessId != null ? reviewedBusinessId
                    : mentions.isEmpty() ? null : ((Number) mentions.get(0).get("id")).longValue();
            if (target == null || !businessExists(target)) {
                throw new IllegalArgumentException("Choose the business or provider you are reviewing.");
            }
            if (rating == null || rating < 1 || rating > 5) throw new IllegalArgumentException("Give a rating from 1 to 5 stars.");
            stars = rating;
        }
        String cleanTitle = title == null || title.isBlank() ? null : title.trim();
        if (cleanTitle != null && cleanTitle.length() > 200) cleanTitle = cleanTitle.substring(0, 200);

        Long id = jdbc.insert("""
                INSERT INTO community_posts (community_id, author_user_id, provider_business_id, category, title, body,
                    status, post_type, rating, media, mentions, created_at, updated_at)
                VALUES (:communityId, :userId, :target, :category, :title, :body, 'PUBLISHED', :type, :rating,
                    CAST(:media AS jsonb), CAST(:mentions AS jsonb), NOW(), NOW())
                """, jdbc.params()
                .addValue("communityId", communityId)
                .addValue("userId", userId)
                .addValue("target", target)
                .addValue("category", postType)
                .addValue("title", cleanTitle)
                .addValue("body", text)
                .addValue("type", postType)
                .addValue("rating", stars)
                .addValue("media", write(cleanMedia))
                .addValue("mentions", write(mentions)));
        return post(userId, id);
    }

    @Transactional
    public List<Map<String, Object>> addComment(Long userId, Long postId, Long parentId, String body) {
        requirePost(postId);
        String text = body == null ? "" : body.trim();
        if (text.isEmpty()) throw new IllegalArgumentException("Write a reply first.");
        if (text.length() > 2000) throw new IllegalArgumentException("Replies can be up to 2000 characters.");
        Long parent = null;
        if (parentId != null) {
            // Replies stay one level deep: replying to a reply attaches to its top-level comment.
            Map<String, Object> row = jdbc.jdbc().queryForList("""
                    SELECT id, parent_comment_id FROM community_comments
                    WHERE id = :id AND post_id = :postId AND deleted_at IS NULL
                    """, jdbc.params().addValue("id", parentId).addValue("postId", postId))
                    .stream().findFirst()
                    .orElseThrow(() -> new IllegalArgumentException("That comment was removed."));
            Object grand = row.get("parent_comment_id");
            parent = grand != null ? ((Number) grand).longValue() : parentId;
        }
        jdbc.insert("""
                INSERT INTO community_comments (post_id, author_user_id, parent_comment_id, body, mentions,
                    status, created_at, updated_at)
                VALUES (:postId, :userId, :parent, :body, CAST(:mentions AS jsonb), 'PUBLISHED', NOW(), NOW())
                """, jdbc.params()
                .addValue("postId", postId)
                .addValue("userId", userId)
                .addValue("parent", parent)
                .addValue("body", text)
                .addValue("mentions", write(resolveMentions(text))));
        return comments(postId);
    }

    @Transactional
    public Map<String, Object> toggleLike(Long userId, Long postId) {
        requirePost(postId);
        var p = jdbc.params().addValue("postId", postId).addValue("userId", userId);
        int removed = jdbc.update("DELETE FROM community_reactions WHERE post_id = :postId AND user_id = :userId", p);
        if (removed == 0) {
            jdbc.update("""
                    INSERT INTO community_reactions (post_id, user_id, reaction_type, created_at)
                    VALUES (:postId, :userId, 'LIKE', NOW()) ON CONFLICT DO NOTHING
                    """, p);
        }
        long count = jdbc.count("SELECT COUNT(*) FROM community_reactions WHERE post_id = :postId", p);
        return Map.of("liked", removed == 0, "likeCount", count);
    }

    @Transactional
    public void deletePost(Long userId, boolean admin, Long postId) {
        int n = jdbc.update("""
                UPDATE community_posts SET status = 'REMOVED', deleted_at = NOW(), updated_at = NOW()
                WHERE id = :id AND deleted_at IS NULL AND (author_user_id = :userId OR :admin)
                """, jdbc.params().addValue("id", postId).addValue("userId", userId).addValue("admin", admin));
        if (n == 0) throw new IllegalArgumentException("You can only delete your own posts.");
    }

    @Transactional
    public void deleteComment(Long userId, boolean admin, Long commentId) {
        int n = jdbc.update("""
                UPDATE community_comments SET status = 'REMOVED', deleted_at = NOW(), updated_at = NOW()
                WHERE (id = :id OR parent_comment_id = :id) AND deleted_at IS NULL
                  AND ((SELECT author_user_id FROM community_comments WHERE id = :id) = :userId OR :admin)
                """, jdbc.params().addValue("id", commentId).addValue("userId", userId).addValue("admin", admin));
        if (n == 0) throw new IllegalArgumentException("You can only delete your own replies.");
    }

    // ---------------------------------------------------------------- mentions & sidebar

    @Transactional(readOnly = true)
    public List<Map<String, Object>> searchMentionable(String q) {
        String term = q == null ? "" : q.trim();
        return jdbc.jdbc().query("""
                SELECT b.id, b.name, b.slug, b.listing_mode, b.is_verified, b.category, b.rating_avg,
                       (SELECT br.city FROM branches br WHERE br.business_id = b.id AND br.deleted_at IS NULL
                         ORDER BY br.sort_order NULLS LAST, br.id LIMIT 1) AS city
                FROM businesses b
                WHERE b.deleted_at IS NULL AND b.slug IS NOT NULL
                  AND COALESCE(b.publish_status, 'PUBLISHED') <> 'DRAFT'
                  AND (:term = '' OR b.name ILIKE :like)
                ORDER BY (b.name ILIKE :prefix) DESC, b.is_verified DESC, b.rating_count DESC NULLS LAST, b.name
                LIMIT 8
                """, jdbc.params().addValue("term", term).addValue("like", "%" + term + "%")
                .addValue("prefix", term + "%"), (rs, i) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", rs.getLong("id"));
            m.put("name", rs.getString("name"));
            m.put("slug", rs.getString("slug"));
            m.put("kind", kind(rs.getString("listing_mode")));
            m.put("verified", JdbcSupport.getBoolean(rs, "is_verified"));
            m.put("category", rs.getString("category"));
            m.put("rating", JdbcSupport.getDouble(rs, "rating_avg"));
            m.put("city", rs.getString("city"));
            return m;
        });
    }

    @Transactional(readOnly = true)
    public Map<String, Object> sidebar() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("communities", jdbc.jdbc().queryForList("""
                SELECT c.id, c.name, c.slug, c.description, c.city,
                       (SELECT COUNT(*) FROM community_members m WHERE m.community_id = c.id) AS members,
                       (SELECT COUNT(*) FROM community_posts p WHERE p.community_id = c.id AND p.deleted_at IS NULL) AS posts
                FROM communities c WHERE c.status = 'ACTIVE' ORDER BY c.name
                """, jdbc.params()));
        out.put("trending", jdbc.jdbc().query("""
                SELECT b.id, b.name, b.slug, b.listing_mode, b.is_verified, COUNT(*) AS mentions
                FROM community_posts p
                CROSS JOIN LATERAL jsonb_array_elements(p.mentions) m
                JOIN businesses b ON b.id = (m->>'id')::bigint AND b.deleted_at IS NULL
                WHERE p.deleted_at IS NULL AND p.created_at > NOW() - INTERVAL '30 days'
                GROUP BY b.id, b.name, b.slug, b.listing_mode, b.is_verified
                ORDER BY COUNT(*) DESC, b.name LIMIT 5
                """, jdbc.params(), (rs, i) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", rs.getLong("id"));
            m.put("name", rs.getString("name"));
            m.put("slug", rs.getString("slug"));
            m.put("kind", kind(rs.getString("listing_mode")));
            m.put("verified", JdbcSupport.getBoolean(rs, "is_verified"));
            m.put("mentions", rs.getLong("mentions"));
            return m;
        }));
        out.put("stats", jdbc.jdbc().queryForMap("""
                SELECT (SELECT COUNT(*) FROM community_posts WHERE deleted_at IS NULL) AS posts,
                       (SELECT COUNT(*) FROM community_posts WHERE deleted_at IS NULL AND post_type = 'REVIEW') AS reviews,
                       (SELECT COUNT(DISTINCT author_user_id) FROM community_posts WHERE deleted_at IS NULL) AS members
                """, jdbc.params()));
        return out;
    }

    // ---------------------------------------------------------------- helpers

    private Map<String, Object> postRow(java.sql.ResultSet rs) throws java.sql.SQLException {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", rs.getLong("id"));
        m.put("communityId", JdbcSupport.getLong(rs, "community_id"));
        m.put("communityName", rs.getString("community_name"));
        m.put("type", rs.getString("post_type"));
        m.put("rating", JdbcSupport.getInt(rs, "rating"));
        m.put("title", rs.getString("title"));
        m.put("body", rs.getString("body"));
        m.put("media", readList(rs.getString("media")));
        m.put("mentions", readList(rs.getString("mentions")));
        m.put("createdAt", JdbcSupport.localDateTime(rs, "created_at"));
        m.put("likeCount", rs.getLong("like_count"));
        m.put("commentCount", rs.getLong("comment_count"));
        m.put("likedByMe", rs.getBoolean("liked_by_me"));
        m.put("author", author(rs.getLong("author_user_id"), rs.getString("first_name"), rs.getString("last_name"),
                rs.getString("author_business_name"), rs.getString("author_business_slug"),
                rs.getString("author_listing_mode"), JdbcSupport.getBoolean(rs, "author_verified")));
        Long target = JdbcSupport.getLong(rs, "target_id");
        if (target != null) {
            Map<String, Object> t = new LinkedHashMap<>();
            t.put("id", target);
            t.put("name", rs.getString("target_name"));
            t.put("slug", rs.getString("target_slug"));
            t.put("kind", kind(rs.getString("target_listing_mode")));
            t.put("verified", JdbcSupport.getBoolean(rs, "target_verified"));
            m.put("subject", t);
        }
        return m;
    }

    private static Map<String, Object> author(Long id, String first, String last, String bizName, String bizSlug,
                                              String listingMode, Boolean verified) {
        Map<String, Object> a = new LinkedHashMap<>();
        a.put("id", id);
        String name = ((first == null ? "" : first) + " " + (last == null ? "" : last)).trim();
        a.put("name", name.isEmpty() ? "Duemet member" : name);
        if (bizSlug != null) {
            a.put("businessName", bizName);
            a.put("businessSlug", bizSlug);
            a.put("kind", kind(listingMode));
            a.put("verified", Boolean.TRUE.equals(verified));
        } else {
            a.put("kind", "member");
        }
        return a;
    }

    private static String kind(String listingMode) {
        return "INDIVIDUAL".equalsIgnoreCase(listingMode) ? "provider" : "business";
    }

    private List<Map<String, Object>> resolveMentions(String text) {
        Matcher m = MENTION.matcher(text);
        LinkedHashSet<Long> ids = new LinkedHashSet<>();
        while (m.find() && ids.size() < 10) ids.add(Long.parseLong(m.group(2)));
        if (ids.isEmpty()) return List.of();
        return jdbc.jdbc().query("""
                SELECT id, name, slug, listing_mode FROM businesses
                WHERE id IN (:ids) AND deleted_at IS NULL AND slug IS NOT NULL
                """, jdbc.params().addValue("ids", ids), (rs, i) -> {
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("id", rs.getLong("id"));
            r.put("name", rs.getString("name"));
            r.put("slug", rs.getString("slug"));
            r.put("kind", kind(rs.getString("listing_mode")));
            return r;
        });
    }

    private List<Map<String, Object>> cleanMedia(List<Map<String, Object>> media) {
        if (media == null) return List.of();
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> item : media) {
            if (out.size() >= MAX_MEDIA) break;
            Object url = item == null ? null : item.get("url");
            if (!(url instanceof String s) || s.isBlank() || s.length() > 1000) continue;
            if (!(s.startsWith("https://") || s.startsWith("/uploads/"))) continue;
            String type = "video".equals(item.get("type")) ? "video" : "image";
            out.add(Map.of("url", s, "type", type));
        }
        return out;
    }

    private boolean businessExists(Long id) {
        return jdbc.exists("SELECT COUNT(*) FROM businesses WHERE id = :id AND deleted_at IS NULL", jdbc.params().addValue("id", id));
    }

    private void requirePost(Long postId) {
        if (!jdbc.exists("SELECT COUNT(*) FROM community_posts WHERE id = :id AND deleted_at IS NULL AND status = 'PUBLISHED'",
                jdbc.params().addValue("id", postId))) {
            throw new IllegalArgumentException("This post is no longer available.");
        }
    }

    private List<Map<String, Object>> readList(String raw) {
        if (raw == null || raw.isBlank()) return List.of();
        try {
            return json.readValue(raw, new TypeReference<List<Map<String, Object>>>() {});
        } catch (Exception e) {
            return List.of();
        }
    }

    private String write(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (Exception e) {
            return "[]";
        }
    }
}
