package com.duemet.web.controller;

import com.duemet.help.HelpService;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

/** Public help: anyone (signed in or not) can read guides, tours and tips. Edited in Admin → Help content. */
@RestController
@RequestMapping("/api/public/help")
@org.springframework.security.access.prepost.PreAuthorize("permitAll()") // help is public on purpose
public class HelpController {

    private final HelpService help;

    public HelpController(HelpService help) {
        this.help = help;
    }

    @GetMapping("/articles")
    public ResponseEntity<?> articles(@RequestParam(required = false) String audience, @RequestParam(required = false) String q) {
        return ResponseEntity.ok(help.articles(audience, q));
    }

    @GetMapping("/articles/{slug}")
    public ResponseEntity<?> article(@PathVariable String slug) {
        return ResponseEntity.ok(help.article(slug));
    }

    /** Guides for the "?" panel on one page. */
    @GetMapping("/page")
    public ResponseEntity<?> forPage(@RequestParam String path, @RequestParam(required = false) String audience) {
        return ResponseEntity.ok(help.forPage(path, audience));
    }

    @PostMapping("/articles/{slug}/feedback")
    public ResponseEntity<?> feedback(@PathVariable String slug, @RequestBody Map<String, Object> body) {
        return ResponseEntity.ok(help.feedback(slug, Boolean.TRUE.equals(body.get("helpful"))));
    }

    @GetMapping("/tours")
    public ResponseEntity<?> tours(@RequestParam(required = false) String path, @RequestParam(required = false) String audience) {
        return ResponseEntity.ok(help.tours(path, audience));
    }

    @GetMapping("/tips")
    public ResponseEntity<?> tips() {
        return ResponseEntity.ok(help.tips());
    }
}
