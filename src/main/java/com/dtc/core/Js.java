package com.dtc.core;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.MissingNode;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.Iterator;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * JavaScript semantics, in Java.
 *
 * The Node backend relies on JavaScript's own rules in many small places:
 * "x || null" (truthiness), String(x), Number(x), "s.trim()", and
 * JSON.stringify(x) when it stores a record. Milestone 1 promises the SAME
 * API, so every one of those rules is reproduced here exactly, in one place,
 * instead of being approximated route by route.
 */
public final class Js {
    private Js() {}

    /** Field of a JSON value; MissingNode (= JS undefined) when absent or when the value is not an object. */
    public static JsonNode get(JsonNode obj, String field) {
        if (obj == null || !obj.isObject()) return MissingNode.getInstance();
        JsonNode v = obj.get(field);
        return v == null ? MissingNode.getInstance() : v;
    }

    /** JS "x !== undefined". */
    public static boolean present(JsonNode v) {
        return v != null && !v.isMissingNode();
    }

    /** JS "x == null" (undefined or null). */
    public static boolean nullish(JsonNode v) {
        return v == null || v.isMissingNode() || v.isNull();
    }

    /** JS truthiness: false for undefined, null, false, 0, NaN and "". */
    public static boolean truthy(JsonNode v) {
        if (nullish(v)) return false;
        if (v.isBoolean()) return v.booleanValue();
        if (v.isTextual()) return !v.textValue().isEmpty();
        if (v.isNumber()) {
            double d = v.doubleValue();
            return d != 0 && !Double.isNaN(d);
        }
        return true; // objects and arrays
    }

    /** JS "a || b". */
    public static Object or(JsonNode a, Object b) {
        return truthy(a) ? a : b;
    }

    /** JS "a ?? b". */
    public static Object coalesce(JsonNode a, Object b) {
        return nullish(a) ? b : a;
    }

    // ---- trim -------------------------------------------------------------

    private static boolean isJsSpace(char c) {
        switch (c) {
            case '\t': case '\n': case '\u000B': case '\f': case '\r': case ' ':
            case ' ': case ' ': case ' ': case ' ': case ' ':
            case ' ': case '　': case '﻿':
                return true;
            default:
                return c >= ' ' && c <= ' ';
        }
    }

    /** JS String.prototype.trim(). */
    public static String trim(String s) {
        int a = 0, b = s.length();
        while (a < b && isJsSpace(s.charAt(a))) a++;
        while (b > a && isJsSpace(s.charAt(b - 1))) b--;
        return s.substring(a, b);
    }

    // ---- numbers ----------------------------------------------------------

    /** JS Number.prototype.toString() for a double. */
    public static String numberToString(double d) {
        if (Double.isNaN(d)) return "NaN";
        if (Double.isInfinite(d)) return d > 0 ? "Infinity" : "-Infinity";
        if (d == 0) return "0"; // also -0
        // Java (JDK 19+) Double.toString gives the shortest digits that round-trip,
        // which is the same digit string JavaScript picks; only the layout differs.
        BigDecimal bd = new BigDecimal(Double.toString(Math.abs(d))).stripTrailingZeros();
        String digits = bd.unscaledValue().toString();
        int k = digits.length();
        int n = k - bd.scale(); // value = 0.digits * 10^n
        StringBuilder sb = new StringBuilder();
        if (d < 0) sb.append('-');
        if (k <= n && n <= 21) {
            sb.append(digits);
            for (int i = 0; i < n - k; i++) sb.append('0');
        } else if (0 < n && n <= 21) {
            sb.append(digits, 0, n).append('.').append(digits, n, k);
        } else if (-6 < n && n <= 0) {
            sb.append("0.");
            for (int i = 0; i < -n; i++) sb.append('0');
            sb.append(digits);
        } else {
            int e = n - 1;
            sb.append(digits.charAt(0));
            if (k > 1) sb.append('.').append(digits, 1, k);
            sb.append('e').append(e >= 0 ? "+" : "-").append(Math.abs(e));
        }
        return sb.toString();
    }

    private static final BigInteger MAX_SAFE = BigInteger.valueOf(9007199254740992L);

    /** The JS number a JSON number literal turns into (JSON.parse gives a double). */
    public static double numberValue(JsonNode n) {
        return n.doubleValue();
    }

    /** JSON number -> the text JS would print for it. */
    public static String numberText(JsonNode n) {
        if (n.isIntegralNumber()) {
            BigInteger bi = n.bigIntegerValue();
            if (bi.abs().compareTo(MAX_SAFE) <= 0) return bi.toString();
        }
        return numberToString(n.doubleValue());
    }

    private static final Pattern DEC = Pattern.compile("[+-]?(?:\\d+\\.?\\d*|\\.\\d+)(?:[eE][+-]?\\d+)?");
    private static final Pattern HEX = Pattern.compile("0[xX][0-9a-fA-F]+");
    private static final Pattern OCT = Pattern.compile("0[oO][0-7]+");
    private static final Pattern BIN = Pattern.compile("0[bB][01]+");

    /** JS Number(string). */
    public static double stringToNumber(String s) {
        String t = trim(s);
        if (t.isEmpty()) return 0;
        switch (t) {
            case "Infinity": case "+Infinity": return Double.POSITIVE_INFINITY;
            case "-Infinity": return Double.NEGATIVE_INFINITY;
            default: break;
        }
        if (DEC.matcher(t).matches()) return Double.parseDouble(t);
        if (HEX.matcher(t).matches()) return new BigInteger(t.substring(2), 16).doubleValue();
        if (OCT.matcher(t).matches()) return new BigInteger(t.substring(2), 8).doubleValue();
        if (BIN.matcher(t).matches()) return new BigInteger(t.substring(2), 2).doubleValue();
        return Double.NaN;
    }

    /** JS Number(v) for a JSON value. */
    public static double toNumber(JsonNode v) {
        if (v == null || v.isMissingNode()) return Double.NaN;
        if (v.isNull()) return 0;
        if (v.isBoolean()) return v.booleanValue() ? 1 : 0;
        if (v.isNumber()) return v.doubleValue();
        if (v.isTextual()) return stringToNumber(v.textValue());
        if (v.isArray()) return stringToNumber(string(v)); // [] -> 0, [5] -> 5, [1,2] -> NaN
        return Double.NaN; // "[object Object]"
    }

    // ---- String(v) ----------------------------------------------------------

    /** JS String(v) for a JSON value. */
    public static String string(JsonNode v) {
        if (v == null || v.isMissingNode()) return "undefined";
        if (v.isNull()) return "null";
        if (v.isTextual()) return v.textValue();
        if (v.isBoolean()) return v.booleanValue() ? "true" : "false";
        if (v.isNumber()) return numberText(v);
        if (v.isArray()) {
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < v.size(); i++) {
                if (i > 0) sb.append(',');
                JsonNode e = v.get(i);
                if (!nullish(e)) sb.append(string(e));
            }
            return sb.toString();
        }
        return "[object Object]";
    }

    // ---- JSON.stringify ---------------------------------------------------

    /** JSON.stringify(v), byte for byte (key order, number text, escapes). */
    public static String stringify(JsonNode v) {
        StringBuilder sb = new StringBuilder();
        write(sb, v);
        return sb.toString();
    }

    private static void write(StringBuilder sb, JsonNode v) {
        if (v == null || v.isMissingNode() || v.isNull()) { sb.append("null"); return; }
        if (v.isTextual()) { quote(sb, v.textValue()); return; }
        if (v.isBoolean()) { sb.append(v.booleanValue()); return; }
        if (v.isNumber()) {
            double d = v.doubleValue();
            if (Double.isNaN(d) || Double.isInfinite(d)) sb.append("null");
            else sb.append(numberText(v));
            return;
        }
        if (v.isArray()) {
            sb.append('[');
            for (int i = 0; i < v.size(); i++) {
                if (i > 0) sb.append(',');
                write(sb, v.get(i));
            }
            sb.append(']');
            return;
        }
        if (v.isObject()) {
            sb.append('{');
            boolean first = true;
            for (Iterator<Map.Entry<String, JsonNode>> it = v.fields(); it.hasNext(); ) {
                Map.Entry<String, JsonNode> e = it.next();
                if (!first) sb.append(',');
                first = false;
                quote(sb, e.getKey());
                sb.append(':');
                write(sb, e.getValue());
            }
            sb.append('}');
            return;
        }
        sb.append("null");
    }

    private static final char[] HEXD = "0123456789abcdef".toCharArray();

    private static void unicode(StringBuilder sb, char c) {
        sb.append("\\u").append(HEXD[(c >> 12) & 15]).append(HEXD[(c >> 8) & 15])
          .append(HEXD[(c >> 4) & 15]).append(HEXD[c & 15]);
    }

    /** JSON.stringify of a string (ES2019 well-formed: lone surrogates escaped). */
    static void quote(StringBuilder sb, String s) {
        sb.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"': sb.append("\\\""); break;
                case '\\': sb.append("\\\\"); break;
                case '\b': sb.append("\\b"); break;
                case '\f': sb.append("\\f"); break;
                case '\n': sb.append("\\n"); break;
                case '\r': sb.append("\\r"); break;
                case '\t': sb.append("\\t"); break;
                default:
                    if (c < 0x20) {
                        unicode(sb, c);
                    } else if (Character.isHighSurrogate(c)) {
                        if (i + 1 < s.length() && Character.isLowSurrogate(s.charAt(i + 1))) {
                            sb.append(c).append(s.charAt(++i));
                        } else {
                            unicode(sb, c);
                        }
                    } else if (Character.isLowSurrogate(c)) {
                        unicode(sb, c);
                    } else {
                        sb.append(c);
                    }
            }
        }
        sb.append('"');
    }

    // ---- node-pg parameter conversion ------------------------------------

    /**
     * What node-pg sends to PostgreSQL for a JS value (its prepareValue):
     * null for undefined/null, the text for strings, 'true'/'false',
     * String(n) for numbers, JSON text for objects and a '{...}' literal for arrays.
     * Returned as a Java String / Boolean / null for {@link Db} to bind.
     */
    public static Object prepare(JsonNode v) {
        if (nullish(v)) return null;
        if (v.isTextual()) return v.textValue();
        if (v.isBoolean()) return v.booleanValue();
        if (v.isNumber()) return numberText(v);
        if (v.isArray()) return arrayLiteral(v);
        return stringify(v);
    }

    private static String arrayLiteral(JsonNode arr) {
        StringBuilder sb = new StringBuilder("{");
        for (int i = 0; i < arr.size(); i++) {
            if (i > 0) sb.append(',');
            JsonNode e = arr.get(i);
            if (nullish(e)) sb.append("NULL");
            else if (e.isArray()) sb.append(arrayLiteral(e));
            else {
                Object p = prepare(e);
                String s = String.valueOf(p);
                sb.append('"').append(s.replace("\\", "\\\\").replace("\"", "\\\"")).append('"');
            }
        }
        return sb.append('}').toString();
    }
}
