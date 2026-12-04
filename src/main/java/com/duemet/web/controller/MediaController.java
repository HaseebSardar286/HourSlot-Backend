package com.duemet.web.controller;

import com.duemet.identity.dto.MessageResponse;
import com.duemet.organization.model.Business;
import com.duemet.identity.model.User;
import com.duemet.identity.repository.UserRepository;
import com.duemet.identity.security.CustomUserDetails;
import com.duemet.media.services.MediaAssetService;
import com.duemet.media.services.ObjectStorageService;
import com.duemet.organization.services.TenancyService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.UUID;

@RestController
@RequestMapping("/api/business/media")
public class MediaController {

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private TenancyService tenancyService;

    @Autowired
    private MediaAssetService mediaAssetService;

    @Autowired
    private ObjectStorageService objectStorageService;

    @Value("${app.upload.dir:uploads}")
    private String uploadDir;

    @Autowired
    private com.duemet.media.services.ImageStore imageStore;

    /**
     * Upload a business image. {@code purpose}: gallery (default), cover (added to the gallery and made the cover,
     * i.e. first) or logo (replaces the profile logo; not added to the gallery).
     */
    @PostMapping("/upload")
    @PreAuthorize("hasRole('BUSINESS_OWNER')")
    public ResponseEntity<?> upload(
            @RequestParam("file") MultipartFile file,
            @RequestParam(value = "purpose", required = false, defaultValue = "gallery") String purpose,
            @AuthenticationPrincipal CustomUserDetails userDetails) throws IOException {
        User user = userRepository.findById(userDetails.getId()).orElseThrow();
        Business business = tenancyService.findBusinessForUser(user)
                .orElseThrow(() -> new RuntimeException("Business not found."));
        String kind = purpose == null ? "gallery" : purpose.trim().toLowerCase(java.util.Locale.ROOT);
        String publicUrl;
        try {
            publicUrl = imageStore.store(file, ("logo".equals(kind) ? "logo-" : "biz-") + business.getId());
        } catch (IllegalArgumentException ex) {
            return ResponseEntity.badRequest().body(new MessageResponse(ex.getMessage()));
        }
        if ("logo".equals(kind)) {
            mediaAssetService.replaceLogo(business.getId(), publicUrl);
            return ResponseEntity.ok(java.util.Map.of("url", publicUrl, "logoUrl", publicUrl));
        }
        String galleryUrls = mediaAssetService.appendGalleryUrl(business.getId(), publicUrl);
        if ("cover".equals(kind)) {
            java.util.List<String> order = new java.util.ArrayList<>();
            order.add(publicUrl);
            for (String u : galleryUrls.split(",")) {
                if (!u.isBlank() && !u.equals(publicUrl)) order.add(u);
            }
            galleryUrls = String.join(",", order);
            mediaAssetService.replaceGallery(business.getId(), galleryUrls);
        }
        return ResponseEntity.ok(java.util.Map.of("url", publicUrl, "galleryUrls", galleryUrls));
    }

    @DeleteMapping("/gallery")
    @PreAuthorize("hasRole('BUSINESS_OWNER')")
    public ResponseEntity<?> removeGalleryUrl(
            @RequestParam String url,
            @AuthenticationPrincipal CustomUserDetails userDetails) {
        User user = userRepository.findById(userDetails.getId()).orElseThrow();
        Business business = tenancyService.findBusinessForUser(user)
                .orElseThrow(() -> new RuntimeException("Business not found."));
        if (!mediaAssetService.ownsGalleryUrl(business.getId(), url)) {
            return ResponseEntity.status(403).body(new MessageResponse("That image is not in your gallery."));
        }
        mediaAssetService.removeGalleryUrl(business.getId(), url);
        if (objectStorageService.isConfigured() && url.startsWith("http")) {
            objectStorageService.deleteByPublicUrl(url);
        }
        return ResponseEntity.ok(new MessageResponse("Image removed from gallery."));
    }
}
