package com.duemet.web.controller;

import com.duemet.community.services.CommunityFeedService;
import com.duemet.identity.dto.MessageResponse;
import com.duemet.identity.security.CustomUserDetails;
import com.duemet.media.services.ImageUploadValidator;
import com.duemet.media.services.ObjectStorageService;
import com.duemet.organization.services.FeatureFlagService;
import lombok.Data;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Public community feed (reads are open to guests; writes need a signed-in user). */
@RestController
@RequestMapping("/api/community")
public class CommunityFeedController {
    private static final long MAX_VIDEO_BYTES = 50L * 1024 * 1024;
    private static final long MAX_IMAGE_BYTES = 10L * 1024 * 1024;

    private final CommunityFeedService feed;
    private final FeatureFlagService featureFlagService;
    private final ObjectStorageService storage;
    private final String uploadDir;

    public CommunityFeedController(CommunityFeedService feed, FeatureFlagService featureFlagService,
                                   ObjectStorageService storage,
                                   @Value("${app.upload.dir:uploads}") String uploadDir) {
        this.feed = feed;
        this.featureFlagService = featureFlagService;
        this.storage = storage;
        this.uploadDir = uploadDir;
    }

    @Data
    public static class NewPost {
        private Long communityId;
        private String type;
        private String title;
        private String body;
        private Integer rating;
        private Long businessId;
        private List<Map<String, Object>> media;
    }

    @Data
    public static class NewComment {
        private String body;
        private Long parentId;
    }

    @GetMapping("/feed")
    public ResponseEntity<?> feed(
            @RequestParam(required = false) Long communityId,
            @RequestParam(required = false) String type,
            @RequestParam(required = false) Long businessId,
            @RequestParam(required = false) Long authorId,
            @RequestParam(required = false) String q,
            @RequestParam(required = false) String sort,
            @RequestParam(required = false) Long before,
            @RequestParam(defaultValue = "15") int limit,
            @AuthenticationPrincipal CustomUserDetails me) {
        requireEnabled();
        return ResponseEntity.ok(feed.feed(id(me), communityId, type, businessId, authorId, q, sort, before, limit));
    }

    @GetMapping("/feed/sidebar")
    public ResponseEntity<?> sidebar() {
        requireEnabled();
        return ResponseEntity.ok(feed.sidebar());
    }

    @GetMapping("/feed/posts/{id}")
    public ResponseEntity<?> post(@PathVariable Long id, @AuthenticationPrincipal CustomUserDetails me) {
        requireEnabled();
        return ResponseEntity.ok(feed.post(id(me), id));
    }

    @GetMapping("/mentions")
    public ResponseEntity<?> mentions(@RequestParam(defaultValue = "") String q) {
        requireEnabled();
        return ResponseEntity.ok(feed.searchMentionable(q));
    }

    @PostMapping("/feed/posts")
    public ResponseEntity<?> create(@RequestBody NewPost body, @AuthenticationPrincipal CustomUserDetails me) {
        requireEnabled();
        return ResponseEntity.ok(feed.createPost(requireId(me), body.getCommunityId(), body.getType(), body.getTitle(),
                body.getBody(), body.getRating(), body.getBusinessId(), body.getMedia()));
    }

    @DeleteMapping("/feed/posts/{id}")
    public ResponseEntity<?> delete(@PathVariable Long id, @AuthenticationPrincipal CustomUserDetails me) {
        requireEnabled();
        feed.deletePost(requireId(me), isAdmin(me), id);
        return ResponseEntity.ok(Map.of("deleted", true));
    }

    @PostMapping("/feed/posts/{id}/like")
    public ResponseEntity<?> like(@PathVariable Long id, @AuthenticationPrincipal CustomUserDetails me) {
        requireEnabled();
        return ResponseEntity.ok(feed.toggleLike(requireId(me), id));
    }

    @PostMapping("/feed/posts/{id}/comments")
    public ResponseEntity<?> comment(@PathVariable Long id, @RequestBody NewComment body,
                                     @AuthenticationPrincipal CustomUserDetails me) {
        requireEnabled();
        return ResponseEntity.ok(feed.addComment(requireId(me), id, body.getParentId(), body.getBody()));
    }

    @DeleteMapping("/feed/comments/{id}")
    public ResponseEntity<?> deleteComment(@PathVariable Long id, @AuthenticationPrincipal CustomUserDetails me) {
        requireEnabled();
        feed.deleteComment(requireId(me), isAdmin(me), id);
        return ResponseEntity.ok(Map.of("deleted", true));
    }

    /** Uploads one photo (JPEG/PNG/WebP/GIF, 10 MB) or video (MP4/WebM/MOV, 50 MB) for a post. */
    @PostMapping("/media")
    public ResponseEntity<?> upload(@RequestParam("file") MultipartFile file,
                                    @AuthenticationPrincipal CustomUserDetails me) throws IOException {
        requireEnabled();
        Long userId = requireId(me);
        if (file == null || file.isEmpty()) {
            return ResponseEntity.badRequest().body(new MessageResponse("File is empty."));
        }
        String contentType = file.getContentType() == null ? "" : file.getContentType().toLowerCase();
        byte[] bytes = file.getBytes();
        String type;
        String ext;
        if (contentType.startsWith("video/")) {
            ext = switch (contentType) {
                case "video/mp4" -> ".mp4";
                case "video/webm" -> ".webm";
                case "video/quicktime" -> ".mov";
                default -> null;
            };
            if (ext == null || !looksLikeVideo(bytes)) {
                return ResponseEntity.badRequest().body(new MessageResponse("Videos must be MP4, WebM or MOV."));
            }
            if (bytes.length > MAX_VIDEO_BYTES) {
                return ResponseEntity.badRequest().body(new MessageResponse("Videos can be up to 50 MB."));
            }
            type = "video";
        } else {
            if (!ImageUploadValidator.isAllowed(contentType) || !ImageUploadValidator.hasImageSignature(bytes)) {
                return ResponseEntity.badRequest().body(new MessageResponse(ImageUploadValidator.rejectionMessage()));
            }
            if (bytes.length > MAX_IMAGE_BYTES) {
                return ResponseEntity.badRequest().body(new MessageResponse("Photos can be up to 10 MB."));
            }
            ext = ImageUploadValidator.extensionFor(contentType);
            type = "image";
        }
        String folder = "community";
        String url;
        if (storage.isConfigured()) {
            url = storage.upload(folder, "user-" + userId, contentType, bytes, ext).publicUrl();
        } else {
            Path dir = Paths.get(uploadDir).toAbsolutePath().normalize().resolve(folder);
            Files.createDirectories(dir);
            String filename = "user-" + userId + "-" + UUID.randomUUID() + ext;
            Files.write(dir.resolve(filename), bytes);
            url = "/uploads/" + folder + "/" + filename;
        }
        return ResponseEntity.ok(Map.of("url", url, "type", type));
    }

    private static boolean looksLikeVideo(byte[] b) {
        if (b.length < 12) return false;
        boolean isoBmff = b[4] == 'f' && b[5] == 't' && b[6] == 'y' && b[7] == 'p'; // MP4 / MOV
        boolean ebml = (b[0] & 0xFF) == 0x1A && (b[1] & 0xFF) == 0x45 && (b[2] & 0xFF) == 0xDF && (b[3] & 0xFF) == 0xA3; // WebM
        return isoBmff || ebml;
    }

    private void requireEnabled() {
        if (!featureFlagService.isEnabled("community")) {
            throw new IllegalStateException("Community feature is not enabled.");
        }
    }

    private static Long id(CustomUserDetails me) {
        return me == null ? null : me.getId();
    }

    private static Long requireId(CustomUserDetails me) {
        if (me == null) throw new org.springframework.security.access.AccessDeniedException("Sign in to take part.");
        return me.getId();
    }

    private static boolean isAdmin(CustomUserDetails me) {
        return me != null && me.getRole() != null && me.getRole().name().contains("ADMIN");
    }
}
