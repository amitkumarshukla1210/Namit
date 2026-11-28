package com.dtc.web;

import com.dtc.core.ApiError;
import com.dtc.core.AuthService;
import com.dtc.core.Json;
import com.dtc.core.UpdateService;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.web.cors.CorsUtils;
import org.springframework.web.servlet.HandlerInterceptor;

import java.nio.charset.StandardCharsets;

/** middleware/auth.js requireAuth, for every /api route except sign-in, health and the public demo form. */
public class AuthInterceptor implements HandlerInterceptor {
    private final AuthService auth;

    public AuthInterceptor(AuthService auth) {
        this.auth = auth;
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) throws Exception {
        if (CorsUtils.isPreFlightRequest(request)) return true;
        // a version update has been requested: the server is about to restart -- nothing new is started or saved
        if (UpdateService.maintenance() && !request.getRequestURI().startsWith("/api/system/")) {
            ObjectNode busy = Json.object();
            busy.put("error", "The software is being updated -- nothing was saved. Please wait a minute and try again.");
            busy.put("code", "updating");
            response.setStatus(503);
            response.setContentType("application/json;charset=UTF-8");
            response.getOutputStream().write(Json.MAPPER.writeValueAsString(busy).getBytes(StandardCharsets.UTF_8));
            return false;
        }
        try {
            request.setAttribute(Http.USER, auth.requireAuth(request.getHeader("Authorization")));
            return true;
        } catch (ApiError e) {
            ObjectNode body = Json.object();
            body.put("error", e.getMessage());
            response.setStatus(e.status);
            response.setContentType("application/json;charset=UTF-8");
            response.getOutputStream().write(Json.MAPPER.writeValueAsString(body).getBytes(StandardCharsets.UTF_8));
            return false;
        }
    }
}
