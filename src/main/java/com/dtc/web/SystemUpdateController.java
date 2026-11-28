package com.dtc.web;

import com.dtc.core.ApiResult;
import com.dtc.core.AuthUser;
import com.dtc.core.UpdateService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Admin > Software Update: which version runs, upload a version package, install it. */
@RestController
public class SystemUpdateController {
    private final UpdateService updates;

    public SystemUpdateController(UpdateService updates) {
        this.updates = updates;
    }

    /** Open (no sign-in): the Launcher asks it to see that the new version is up. Says nothing but the version. */
    @GetMapping("/api/system/version")
    public ResponseEntity<Object> version() {
        return Http.send(ApiResult.ok(updates.version()));
    }

    @GetMapping("/api/system/update/status")
    public ResponseEntity<Object> status(@RequestAttribute(Http.USER) AuthUser me) throws Exception {
        return Http.send(ApiResult.ok(updates.status(me)));
    }

    /** The package file is the request body (streamed to disk, never held in memory). */
    @PostMapping("/api/system/update/upload")
    public ResponseEntity<Object> upload(@RequestAttribute(Http.USER) AuthUser me, HttpServletRequest req,
                                         @RequestParam(value = "name", required = false) String name) throws Exception {
        return Http.send(ApiResult.ok(updates.upload(me, name, req.getInputStream())));
    }

    @PostMapping("/api/system/update/apply")
    public ResponseEntity<Object> apply(@RequestAttribute(Http.USER) AuthUser me, HttpServletRequest req,
                                        @RequestBody(required = false) byte[] raw) throws Exception {
        return Http.send(ApiResult.ok(updates.apply(me, Http.body(req, raw))));
    }
}
