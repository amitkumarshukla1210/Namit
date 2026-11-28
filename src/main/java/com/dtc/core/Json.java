package com.dtc.core;

import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.JsonSerializer;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializerProvider;
import com.fasterxml.jackson.databind.module.SimpleModule;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;

/**
 * JSON in and out, matching the Node backend.
 *
 * Out: node-pg turns NUMERIC and BIGINT into text ("1.2300"), dates into
 * JavaScript Dates (sent as "2026-10-01T05:30:00.000Z"), and JSON columns into
 * objects. The serializers below give the very same JSON.
 *
 * In: express.json() -- a body is parsed only when Content-Type is
 * application/json; an empty body becomes {}.
 */
public final class Json {
    private Json() {}

    public static final ObjectMapper MAPPER = build();

    private static final DateTimeFormatter JS_ISO =
            DateTimeFormatter.ofPattern("uuuu-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(ZoneOffset.UTC);

    /** JavaScript Date#toJSON(). */
    public static String iso(Instant t) {
        return JS_ISO.format(t);
    }

    private static ObjectMapper build() {
        ObjectMapper m = new ObjectMapper();
        m.enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
        SimpleModule mod = new SimpleModule("dtc-node-pg");
        mod.addSerializer(OffsetDateTime.class, new JsonSerializer<>() {
            @Override public void serialize(OffsetDateTime v, JsonGenerator g, SerializerProvider p) throws IOException {
                g.writeString(iso(v.toInstant()));
            }
        });
        // node-pg reads DATE as local midnight (this computer's time zone).
        mod.addSerializer(LocalDate.class, new JsonSerializer<>() {
            @Override public void serialize(LocalDate v, JsonGenerator g, SerializerProvider p) throws IOException {
                g.writeString(iso(v.atStartOfDay(ZoneId.systemDefault()).toInstant()));
            }
        });
        mod.addSerializer(LocalDateTime.class, new JsonSerializer<>() {
            @Override public void serialize(LocalDateTime v, JsonGenerator g, SerializerProvider p) throws IOException {
                g.writeString(iso(v.atZone(ZoneId.systemDefault()).toInstant()));
            }
        });
        mod.addSerializer(BigDecimal.class, new JsonSerializer<>() {
            @Override public void serialize(BigDecimal v, JsonGenerator g, SerializerProvider p) throws IOException {
                g.writeString(v.toPlainString());
            }
        });
        mod.addSerializer(Long.class, new JsonSerializer<>() {
            @Override public void serialize(Long v, JsonGenerator g, SerializerProvider p) throws IOException {
                g.writeString(v.toString());
            }
        });
        mod.addSerializer(Db.PgJson.class, new JsonSerializer<>() {
            @Override public void serialize(Db.PgJson v, JsonGenerator g, SerializerProvider p) throws IOException {
                g.writeRawValue(v.text());
            }
        });
        m.registerModule(mod);
        return m;
    }

    public static ObjectNode object() {
        return MAPPER.createObjectNode();
    }

    /** Thrown for a body express.json() would refuse (Node answers those with 500). */
    public static final class BadBody extends RuntimeException {
        public BadBody(String msg, Throwable cause) {
            super(msg, cause);
        }
    }

    /** express.json(): req.body for this Content-Type and raw body. */
    public static JsonNode parseBody(String contentType, byte[] raw) {
        if (!isJson(contentType) || raw == null || raw.length == 0) return object();
        String text = new String(raw, StandardCharsets.UTF_8);
        // strict mode: only an object or array at the top level
        int i = 0;
        while (i < text.length() && " \t\n\r".indexOf(text.charAt(i)) >= 0) i++;
        if (i >= text.length() || (text.charAt(i) != '{' && text.charAt(i) != '[')) {
            throw new BadBody("Body is not a JSON object or array", null);
        }
        try {
            return MAPPER.readTree(text);
        } catch (IOException e) {
            throw new BadBody("Body is not valid JSON", e);
        }
    }

    public static JsonNode parse(String text) throws IOException {
        return MAPPER.readTree(text);
    }

    static boolean isJson(String contentType) {
        if (contentType == null) return false;
        String t = contentType;
        int semi = t.indexOf(';');
        if (semi >= 0) t = t.substring(0, semi);
        return t.trim().equalsIgnoreCase("application/json");
    }
}
