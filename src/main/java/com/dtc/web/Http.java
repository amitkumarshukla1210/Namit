package com.dtc.web;

import com.dtc.core.ApiResult;
import com.dtc.core.Json;
import com.fasterxml.jackson.databind.JsonNode;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.ResponseEntity;

/** Small helpers shared by the controllers. */
final class Http {
    private Http() {}

    /** Request attribute holding the signed-in user (set by AuthInterceptor). */
    static final String USER = "dtcUser";

    static ResponseEntity<Object> send(ApiResult r) {
        return ResponseEntity.status(r.status()).body(r.body());
    }

    /** req.body as express.json() would give it. */
    static JsonNode body(HttpServletRequest req, byte[] raw) {
        return Json.parseBody(req.getContentType(), raw);
    }

    /** CF-Connecting-IP (real visitor behind the Cloudflare tunnel) or the socket address. */
    static String caller(HttpServletRequest req) {
        String cf = req.getHeader("cf-connecting-ip");
        if (cf != null && !cf.isEmpty()) return cf;
        String ip = req.getRemoteAddr();
        return ip == null ? "" : ip;
    }
}
