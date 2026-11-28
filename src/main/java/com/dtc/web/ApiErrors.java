package com.dtc.web;

import com.dtc.core.ApiError;
import com.dtc.core.Json;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.servlet.NoHandlerFoundException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

import java.sql.SQLException;

/** server.js error handler: {error} JSON; duplicate / still-referenced records -> 409; anything else -> 500. */
@RestControllerAdvice
public class ApiErrors {
    private static final Logger log = LoggerFactory.getLogger(ApiErrors.class);

    private static ResponseEntity<Object> error(int status, String message) {
        ObjectNode body = Json.object();
        body.put("error", message);
        return ResponseEntity.status(status).contentType(MediaType.APPLICATION_JSON).body(body);
    }

    @ExceptionHandler(ApiError.class)
    public ResponseEntity<Object> apiError(ApiError e) {
        if (e.code == null) return error(e.status, e.getMessage());
        ObjectNode body = Json.object();
        body.put("error", e.getMessage());
        body.put("code", e.code);
        return ResponseEntity.status(e.status).contentType(MediaType.APPLICATION_JSON).body(body);
    }

    /** Express answers an unknown path (or wrong method) with 404 "Cannot GET /x". */
    @ExceptionHandler({NoHandlerFoundException.class, NoResourceFoundException.class, HttpRequestMethodNotSupportedException.class})
    public ResponseEntity<String> notFound(HttpServletRequest req) {
        String text = "Cannot " + req.getMethod() + " " + req.getRequestURI();
        String html = "<!DOCTYPE html>\n<html lang=\"en\">\n<head>\n<meta charset=\"utf-8\">\n<title>Error</title>\n</head>\n<body>\n<pre>"
                + text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;") + "</pre>\n</body>\n</html>\n";
        return ResponseEntity.status(404).contentType(new MediaType("text", "html", java.nio.charset.StandardCharsets.UTF_8)).body(html);
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<Object> other(Exception e) {
        log.error("Request failed", e);
        String state = null;
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof SQLException s && s.getSQLState() != null) {
                state = s.getSQLState();
                break;
            }
        }
        if ("23505".equals(state)) return error(409, "That record already exists (a unique value was duplicated).");
        if ("23503".equals(state)) return error(409, "That record is referenced elsewhere and cannot be changed this way.");
        return error(500, "Unexpected server error.");
    }
}
