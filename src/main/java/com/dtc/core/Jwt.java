package com.dtc.core;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Login tokens, byte-compatible with the Node backend's `jsonwebtoken`
 * (HS256 signed with JWT_SECRET, lifetime JWT_EXPIRES_IN, default "12h").
 * A token issued by Node on port 4000 works on Spring Boot on 8080 and the
 * other way round, so both servers can run side by side on one database.
 */
public final class Jwt {
    private static final String HEADER = "{\"alg\":\"HS256\",\"typ\":\"JWT\"}";
    private static final Pattern SHAPE = Pattern.compile("[a-zA-Z0-9\\-_]+?\\.[a-zA-Z0-9\\-_]+?\\.([a-zA-Z0-9\\-_]+)?");
    private static final Base64.Encoder B64 = Base64.getUrlEncoder().withoutPadding();

    private final Env env;

    public Jwt(Env env) {
        this.env = env;
    }

    /** jwt.sign(payload, JWT_SECRET, { expiresIn: JWT_EXPIRES_IN || '12h' }) */
    public String sign(ObjectNode payload) {
        String secret = env.get("JWT_SECRET");
        if (secret == null || secret.isEmpty()) throw new IllegalStateException("secretOrPrivateKey must have a value");
        long now = System.currentTimeMillis() / 1000;
        Double ms = ms(env.or("JWT_EXPIRES_IN", "12h"));
        if (ms == null) throw new IllegalStateException("\"expiresIn\" should be a number of seconds or string representing a timespan");
        ObjectNode p = payload.deepCopy();
        p.put("iat", now);
        p.put("exp", (long) Math.floor(now + ms / 1000));
        String head = B64.encodeToString(HEADER.getBytes(StandardCharsets.UTF_8))
                + "." + B64.encodeToString(Js.stringify(p).getBytes(StandardCharsets.UTF_8));
        return head + "." + B64.encodeToString(hmac("HmacSHA256", secret, head));
    }

    /** jwt.verify(token, JWT_SECRET): the claims, or null when the token is not valid now. */
    public ObjectNode verify(String token) {
        String secret = env.get("JWT_SECRET");
        if (secret == null || secret.isEmpty() || token == null || !SHAPE.matcher(token).matches()) return null;
        try {
            String[] parts = token.split("\\.", -1);
            JsonNode header = Json.parse(new String(Base64.getUrlDecoder().decode(parts[0]), StandardCharsets.UTF_8));
            String alg = header.path("alg").asText("");
            String macAlg = switch (alg) {
                case "HS256" -> "HmacSHA256";
                case "HS384" -> "HmacSHA384";
                case "HS512" -> "HmacSHA512";
                default -> null;
            };
            if (macAlg == null) return null;
            String expected = B64.encodeToString(hmac(macAlg, secret, parts[0] + "." + parts[1]));
            if (!MessageDigest.isEqual(expected.getBytes(StandardCharsets.US_ASCII), parts[2].getBytes(StandardCharsets.US_ASCII))) {
                return null;
            }
            JsonNode payload = Json.parse(new String(Base64.getUrlDecoder().decode(parts[1]), StandardCharsets.UTF_8));
            if (!(payload instanceof ObjectNode claims)) return null;
            long now = System.currentTimeMillis() / 1000;
            JsonNode nbf = claims.get("nbf");
            if (nbf != null) {
                if (!nbf.isNumber() || nbf.doubleValue() > now) return null;
            }
            JsonNode exp = claims.get("exp");
            if (exp != null) {
                if (!exp.isNumber() || now >= exp.doubleValue()) return null;
            }
            return claims;
        } catch (Exception e) {
            return null;
        }
    }

    private static byte[] hmac(String alg, String secret, String data) {
        try {
            Mac mac = Mac.getInstance(alg);
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), alg));
            return mac.doFinal(data.getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static final Pattern MS = Pattern.compile(
            "(-?(?:\\d+)?\\.?\\d+) *(milliseconds?|msecs?|ms|seconds?|secs?|s|minutes?|mins?|m|hours?|hrs?|h|days?|d|weeks?|w|years?|yrs?|y)?",
            Pattern.CASE_INSENSITIVE);

    /** The `ms` package: "12h" -> 43200000, "90" -> 90 (milliseconds); null when not understood. */
    static Double ms(String s) {
        if (s == null || s.length() > 100) return null;
        Matcher m = MS.matcher(s);
        if (!m.matches()) return null;
        double n = Double.parseDouble(m.group(1));
        String unit = m.group(2) == null ? "ms" : m.group(2).toLowerCase(Locale.ROOT);
        double s1 = 1000, mi = s1 * 60, h = mi * 60, d = h * 24, w = d * 7, y = d * 365.25;
        return switch (unit) {
            case "years", "year", "yrs", "yr", "y" -> n * y;
            case "weeks", "week", "w" -> n * w;
            case "days", "day", "d" -> n * d;
            case "hours", "hour", "hrs", "hr", "h" -> n * h;
            case "minutes", "minute", "mins", "min", "m" -> n * mi;
            case "seconds", "second", "secs", "sec", "s" -> n * s1;
            default -> n; // milliseconds, msecs, ms
        };
    }
}
