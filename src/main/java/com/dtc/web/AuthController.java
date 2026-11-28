package com.dtc.web;

import com.dtc.core.AuthService;
import com.dtc.core.AuthUser;
import com.dtc.core.Json;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;

/** GET /api/health and routes/auth.js. */
@RestController
public class AuthController {
    private final AuthService auth;

    public AuthController(AuthService auth) {
        this.auth = auth;
    }

    @GetMapping("/api/health")
    public ObjectNode health() {
        ObjectNode out = Json.object();
        out.put("ok", true);
        out.put("time", Json.iso(Instant.now()));
        return out;
    }

    @PostMapping("/api/auth/login")
    public ResponseEntity<Object> login(HttpServletRequest req, @RequestBody(required = false) byte[] raw) {
        return Http.send(auth.login(Http.body(req, raw)));
    }

    @PostMapping("/api/auth/app-login")
    public ResponseEntity<Object> appLogin(HttpServletRequest req, @RequestBody(required = false) byte[] raw) {
        return Http.send(auth.appLogin(Http.body(req, raw), Http.caller(req)));
    }

    @PostMapping("/api/auth/change-password")
    public ResponseEntity<Object> changePassword(@RequestAttribute(Http.USER) AuthUser me, HttpServletRequest req,
                                                 @RequestBody(required = false) byte[] raw) {
        return Http.send(auth.changePassword(me, Http.body(req, raw)));
    }

    @GetMapping("/api/auth/users")
    public ResponseEntity<Object> users(@RequestAttribute(Http.USER) AuthUser me) {
        return Http.send(auth.listUsers(me));
    }

    @PostMapping("/api/auth/users")
    public ResponseEntity<Object> createUser(@RequestAttribute(Http.USER) AuthUser me, HttpServletRequest req,
                                             @RequestBody(required = false) byte[] raw) {
        return Http.send(auth.createUser(me, Http.body(req, raw)));
    }

    @PutMapping("/api/auth/users/{id}")
    public ResponseEntity<Object> updateUser(@RequestAttribute(Http.USER) AuthUser me, @PathVariable String id,
                                             HttpServletRequest req, @RequestBody(required = false) byte[] raw) {
        return Http.send(auth.updateUser(me, id, Http.body(req, raw)));
    }
}
