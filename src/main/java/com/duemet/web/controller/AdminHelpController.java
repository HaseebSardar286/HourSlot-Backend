package com.duemet.web.controller;

import com.duemet.help.HelpService;
import com.duemet.identity.security.CustomUserDetails;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.util.Map;

/** Super admin: every help article, tour and tip, plus pictures and feedback. */
@RestController
@RequestMapping("/api/admin/help")
@PreAuthorize("hasRole('SUPER_ADMIN')")
public class AdminHelpController {

    private final HelpService help;

    public AdminHelpController(HelpService help) {
        this.help = help;
    }

    /** Everything the Help content page needs in one call. */
    @GetMapping
    public ResponseEntity<?> all() {
        return ResponseEntity.ok(Map.of("articles", help.adminArticles(), "tours", help.allTours(),
                "tips", help.tips(), "pages", help.pages()));
    }

    @PostMapping("/articles")
    public ResponseEntity<?> createArticle(@RequestBody Map<String, Object> body, @AuthenticationPrincipal CustomUserDetails me) {
        return ResponseEntity.ok(help.saveArticle(null, body, me.getId()));
    }

    @PutMapping("/articles/{id}")
    public ResponseEntity<?> updateArticle(@PathVariable long id, @RequestBody Map<String, Object> body,
                                           @AuthenticationPrincipal CustomUserDetails me) {
        return ResponseEntity.ok(help.saveArticle(id, body, me.getId()));
    }

    @DeleteMapping("/articles/{id}")
    public ResponseEntity<?> deleteArticle(@PathVariable long id) {
        help.deleteArticle(id);
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/articles/{id}/reset-feedback")
    public ResponseEntity<?> resetFeedback(@PathVariable long id) {
        return ResponseEntity.ok(help.resetFeedback(id));
    }

    @PostMapping("/tours")
    public ResponseEntity<?> createTour(@RequestBody Map<String, Object> body) {
        return ResponseEntity.ok(help.saveTour(null, body, true));
    }

    @PutMapping("/tours/{key}")
    public ResponseEntity<?> updateTour(@PathVariable String key, @RequestBody Map<String, Object> body) {
        return ResponseEntity.ok(help.saveTour(key, body, false));
    }

    @DeleteMapping("/tours/{key}")
    public ResponseEntity<?> deleteTour(@PathVariable String key) {
        help.deleteTour(key);
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/tips")
    public ResponseEntity<?> createTip(@RequestBody Map<String, Object> body) {
        return ResponseEntity.ok(help.saveTip(null, body, true));
    }

    @PutMapping("/tips/{key}")
    public ResponseEntity<?> updateTip(@PathVariable String key, @RequestBody Map<String, Object> body) {
        return ResponseEntity.ok(help.saveTip(key, body, false));
    }

    @DeleteMapping("/tips/{key}")
    public ResponseEntity<?> deleteTip(@PathVariable String key) {
        help.deleteTip(key);
        return ResponseEntity.noContent().build();
    }

    @PostMapping(value = "/images", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<?> image(@RequestParam("file") MultipartFile file) {
        return ResponseEntity.ok(help.uploadImage(file));
    }
}
