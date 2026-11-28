package com.dtc.core;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.security.SecureRandom;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import static com.dtc.core.Js.get;

/**
 * routes/publicDemo.js -- "Request a demo" from the public Home page.
 * POST /api/public/demo-requests, no login, write-only, into
 * app_records collection 'dtc_demo_requests'. Same limits: 5 per visitor per
 * 10 minutes, 200 per day for the whole site, hidden "website" robot trap.
 */
public final class PublicDemoService {
    private static final String COLLECTION = "dtc_demo_requests";
    private static final long VISITOR_WINDOW_MS = 10 * 60 * 1000L;
    // JavaScript's \s, written out (Java's \s is ASCII only)
    private static final String WS = "\\t\\n\\u000B\\f\\r \\u00A0\\u1680\\u2000-\\u200A\\u2028\\u2029\\u202F\\u205F\\u3000\\uFEFF";
    private static final Pattern EMAIL = Pattern.compile("[^" + WS + "@]{1,64}@[^" + WS + "@]{1,190}\\.[^" + WS + "@]{2,}");
    private static final Pattern CONTROL = Pattern.compile("[\\u0000-\\u0008\\u000b\\u000c\\u000e-\\u001f]");
    private static final SecureRandom RANDOM = new SecureRandom();

    private final Db db;
    private final Env env;
    private final AuthService auth;
    private final Map<String, List<Long>> hits = new HashMap<>();
    private String day = "";
    private int dayCount = 0;

    public PublicDemoService(Db db, Env env, AuthService auth) {
        this.db = db;
        this.env = env;
        this.auth = auth;
    }

    private synchronized boolean allow(String visitor) {
        String today = LocalDate.now(ZoneOffset.UTC).toString();
        if (!today.equals(day)) {
            day = today;
            dayCount = 0;
        }
        if (dayCount >= env.number("DEMO_PER_DAY", 200)) return false;
        long now = System.currentTimeMillis();
        List<Long> list = new ArrayList<>(hits.getOrDefault(visitor, List.of()));
        list.removeIf(t -> now - t >= VISITOR_WINDOW_MS);
        if (list.size() >= env.number("DEMO_PER_VISITOR", 5)) {
            hits.put(visitor, list);
            return false;
        }
        list.add(now);
        hits.put(visitor, list);
        dayCount++;
        return true;
    }

    /** text(v, max): strings only, control characters removed, trimmed, cut to max. */
    private static String text(JsonNode v, int max) {
        if (v == null || !v.isTextual()) return "";
        String s = Js.trim(CONTROL.matcher(v.textValue()).replaceAll(""));
        return s.length() > max ? s.substring(0, max) : s;
    }

    /** A signed-in user sending the form is recorded by name; a visitor is not. */
    private JsonNode signedInAs(String authorization) {
        try {
            JsonNode loginId = Js.get(auth.requireAuth(authorization).claims(), "loginId");
            return Js.truthy(loginId) ? loginId : Json.MAPPER.getNodeFactory().textNode("");
        } catch (ApiError e) {
            return Json.MAPPER.getNodeFactory().textNode("");
        }
    }

    public ApiResult create(JsonNode b, String visitor, String authorization) {
        String name = text(get(b, "name"), 120), email = text(get(b, "email"), 200), company = text(get(b, "company"), 160);
        String phone = text(get(b, "phone"), 40), interest = text(get(b, "interest"), 80), message = text(get(b, "message"), 3000);
        if (name.isEmpty() || company.isEmpty() || !EMAIL.matcher(email).matches()) {
            throw new ApiError(400, "Please fill in your name, a valid work email and your company.");
        }
        if (!allow(visitor == null ? "" : visitor)) {
            throw new ApiError(429, "Too many requests just now. Please try again later, or email us.");
        }
        String id = "demo-" + Long.toString(System.currentTimeMillis(), 36) + "-"
                + HexFormat.of().formatHex(randomBytes(4));
        ObjectNode record = Json.object();
        record.put("id", id);
        record.put("createdAt", Json.iso(Instant.now()));
        record.put("name", name);
        record.put("email", email);
        record.put("company", company);
        record.put("phone", phone);
        record.put("interest", interest);
        record.put("message", message);
        record.set("sentBy", signedInAs(authorization));
        record.put("status", "New");
        ObjectNode out = Json.object();
        out.put("ok", true);
        out.set("record", record);
        if (!text(get(b, "website"), 200).isEmpty()) return ApiResult.created(out); // robot: looks sent, not stored

        Db.Row company0 = db.query("SELECT company_id FROM companies ORDER BY created_at LIMIT 1").first();
        if (company0 == null) throw new ApiError(503, "Not set up yet. Please email us instead.");
        db.query("INSERT INTO app_records (company_id, collection, record_key, row_data) VALUES ($1, $2, $3, $4)",
                company0.get("company_id"), COLLECTION, id, Js.stringify(record));
        return ApiResult.created(out);
    }

    private static byte[] randomBytes(int n) {
        byte[] b = new byte[n];
        RANDOM.nextBytes(b);
        return b;
    }
}
