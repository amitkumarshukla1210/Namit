package com.dtc.web;

import org.springframework.core.io.FileSystemResource;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Hands out the app itself (http://<this PC>:8080 opens Design to Cost.html,
 * read fresh on every visit) and the Home page's overview video.
 *
 * V5 (Amit, 2026-10-26): every screen has its own address --
 * /home, /industries ..., /admin, /costing/part-costing/reference-data/ghg-value ...
 * The same one page is handed out for each of them; the page itself opens the
 * screen the address names (and asks for the sign-in for Costing / Admin --
 * the page carries no company data, that only comes from /api after sign-in).
 */
@RestController
public class AppFilesController {
    private final AppPaths paths;

    public AppFilesController(AppPaths paths) {
        this.paths = paths;
    }

    private static ResponseEntity<Object> missing(String what, Path p, String setting) {
        return ResponseEntity.status(404).contentType(new MediaType("text", "html", StandardCharsets.UTF_8))
                .body(what + " not found: " + p + " (set " + setting + " in .env)");
    }

    @GetMapping({"/", "/index.html", "/home", "/industries", "/dtc-modules", "/how-it-connects", "/request-a-demo",
            "/contact-us", "/admin", "/costing", "/costing/**"})
    public ResponseEntity<Object> app() throws IOException {
        Path p = paths.appHtml();
        if (!Files.isRegularFile(p)) return missing("App file", p, "APP_HTML");
        return ResponseEntity.ok()
                .header("Cache-Control", "no-cache")
                .lastModified(Files.getLastModifiedTime(p).toMillis())
                .contentType(new MediaType("text", "html", StandardCharsets.UTF_8))
                .body(new FileSystemResource(p));
    }

    /** Range requests (seeking) are handled by Spring for file bodies, so the video starts quickly. */
    @GetMapping("/media/overview.mp4")
    public ResponseEntity<Object> video() throws IOException {
        Path p = paths.overviewVideo();
        if (!Files.isRegularFile(p)) return missing("Overview video", p, "OVERVIEW_VIDEO");
        return ResponseEntity.ok()
                .header("Cache-Control", "public, max-age=3600")
                .lastModified(Files.getLastModifiedTime(p).toMillis())
                .contentType(MediaType.parseMediaType("video/mp4"))
                .body(new FileSystemResource(p));
    }
}
