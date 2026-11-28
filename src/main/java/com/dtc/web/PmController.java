package com.dtc.web;

import com.dtc.core.AuthUser;
import com.dtc.core.costing.PmService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/** Stage P: Project Management on the server -- its figures (calc) and every change to its data (save). */
@RestController
public class PmController {
    private final PmService pm;

    public PmController(PmService pm) {
        this.pm = pm;
    }

    @PostMapping("/api/pm/calc")
    public ResponseEntity<Object> calc(@RequestAttribute(Http.USER) AuthUser me, HttpServletRequest req,
                                       @RequestBody(required = false) byte[] raw) {
        return Http.send(pm.calc(me, Http.body(req, raw)));
    }

    @PostMapping("/api/pm/save")
    public ResponseEntity<Object> save(@RequestAttribute(Http.USER) AuthUser me, HttpServletRequest req,
                                       @RequestBody(required = false) byte[] raw) {
        return Http.send(pm.save(me, Http.body(req, raw)));
    }
}
