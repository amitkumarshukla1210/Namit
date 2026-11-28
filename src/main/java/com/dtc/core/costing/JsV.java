package com.dtc.core.costing;

import com.dtc.core.Js;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * JavaScript values and operators, for porting the costing formulas exactly.
 *
 * The browser's formulas run on values exactly as saved in the costing sheet:
 * a rate may be the number 66.06, the text "66.06" or empty "", and JavaScript
 * quietly converts between them ("x || 0", "parseFloat(x)", "a * b",
 * "a + b" joining text). To get the SAME Total Part Cost, the Java engine
 * applies the very same rules, written once here:
 *
 *   value types: Double (JS number), String, Boolean, null, UNDEF (undefined),
 *                or a JsonNode for an object / array.
 */
public final class JsV {
    private JsV() {}

    /** JavaScript undefined. */
    public static final Object UNDEF = new Object() {
        @Override public String toString() { return "undefined"; }
    };

    /** A JSON value as JavaScript sees it after JSON.parse. */
    public static Object of(JsonNode n) {
        if (n == null || n.isMissingNode()) return UNDEF;
        if (n.isNull()) return null;
        if (n.isTextual()) return n.textValue();
        if (n.isNumber()) return n.doubleValue();
        if (n.isBoolean()) return n.booleanValue();
        return n; // object or array
    }

    /** obj.field (undefined when obj is not an object or has no such field). */
    public static Object get(JsonNode obj, String field) {
        if (obj == null || !obj.isObject()) return UNDEF;
        return of(obj.get(field));
    }

    /** The JSON node for obj.field, or null. */
    public static JsonNode node(JsonNode obj, String field) {
        if (obj == null || !obj.isObject()) return null;
        JsonNode v = obj.get(field);
        return v == null || v.isMissingNode() ? null : v;
    }

    /** Array elements of obj.field (empty when it is not an array). */
    public static ArrayNode arr(JsonNode obj, String field) {
        JsonNode v = node(obj, field);
        return v instanceof ArrayNode a ? a : JsonNodeFactory.instance.arrayNode();
    }

    public static boolean isObj(Object v) {
        return v instanceof ObjectNode;
    }

    /** x == null (undefined or null). */
    public static boolean nullish(Object v) {
        return v == UNDEF || v == null;
    }

    public static boolean truthy(Object v) {
        if (v == UNDEF || v == null) return false;
        if (v instanceof Boolean b) return b;
        if (v instanceof Double d) return d != 0 && !d.isNaN();
        if (v instanceof String s) return !s.isEmpty();
        return true; // object / array
    }

    /** a || b */
    public static Object or(Object a, Object b) {
        return truthy(a) ? a : b;
    }

    /** a === b */
    public static boolean strictEq(Object a, Object b) {
        if (a == UNDEF || b == UNDEF) return a == b;
        if (a == null || b == null) return a == b;
        if (a instanceof Double x && b instanceof Double y) return x.doubleValue() == y.doubleValue();
        if (a instanceof String x && b instanceof String y) return x.equals(y);
        if (a instanceof Boolean x && b instanceof Boolean y) return x.booleanValue() == y.booleanValue();
        return a == b; // objects: same object only
    }

    /** a === '' */
    public static boolean isEmptyStr(Object v) {
        return v instanceof String s && s.isEmpty();
    }

    /** String(v) */
    public static String str(Object v) {
        if (v == UNDEF) return "undefined";
        if (v == null) return "null";
        if (v instanceof String s) return s;
        if (v instanceof Boolean b) return b ? "true" : "false";
        if (v instanceof Double d) return Js.numberToString(d);
        return Js.string((JsonNode) v);
    }

    /** Number(v), also what "a * b", "a - b", "a / b" do to each side. */
    public static double num(Object v) {
        if (v == UNDEF) return Double.NaN;
        if (v == null) return 0;
        if (v instanceof Double d) return d;
        if (v instanceof Boolean b) return b ? 1 : 0;
        if (v instanceof String s) return Js.stringToNumber(s);
        JsonNode n = (JsonNode) v;
        return n.isArray() ? Js.stringToNumber(Js.string(n)) : Double.NaN;
    }

    private static final Pattern FLOAT_PREFIX =
            Pattern.compile("[+-]?(?:Infinity|(?:\\d+\\.?\\d*|\\.\\d+)(?:[eE][+-]?\\d+)?)");

    /** parseFloat(v) */
    public static double pf(Object v) {
        if (v instanceof Double d) return d == 0 ? 0.0 : d; // parseFloat(-0) is 0: it reads String(-0), "0"
        String s = str(v);
        int i = 0;
        while (i < s.length() && isJsSpace(s.charAt(i))) i++;
        Matcher m = FLOAT_PREFIX.matcher(s);
        m.region(i, s.length());
        if (!m.lookingAt()) return Double.NaN;
        String t = m.group();
        if (t.endsWith("Infinity")) return t.startsWith("-") ? Double.NEGATIVE_INFINITY : Double.POSITIVE_INFINITY;
        return Double.parseDouble(t);
    }

    private static boolean isJsSpace(char c) {
        return Js.trim(String.valueOf(c)).isEmpty();
    }

    /** parseFloat(v) || 0 */
    public static double pf0(Object v) {
        double d = pf(v);
        return (d != 0 && !Double.isNaN(d)) ? d : 0;
    }

    /** a + b (numbers add; if either side is text, the two are joined as text). */
    public static Object add(Object a, Object b) {
        Object pa = (a instanceof JsonNode) ? str(a) : a;
        Object pb = (b instanceof JsonNode) ? str(b) : b;
        if (pa instanceof String || pb instanceof String) return str(pa) + str(pb);
        return num(pa) + num(pb);
    }

    /** +x.toFixed(digits) -- rounds as JavaScript does (exact decimal value, halves away from zero). */
    public static double toFixedNum(double x, int digits) {
        if (Double.isNaN(x) || Double.isInfinite(x) || Math.abs(x) >= 1e21) return x;
        return new BigDecimal(x).setScale(digits, RoundingMode.HALF_UP).doubleValue();
    }

    /** A JS value back into JSON, for values the engine writes into the sheet. */
    public static JsonNode toNode(Object v) {
        JsonNodeFactory f = JsonNodeFactory.instance;
        if (v == UNDEF || v == null) return f.nullNode();
        if (v instanceof Double d) return f.numberNode(d);
        if (v instanceof String s) return f.textNode(s);
        if (v instanceof Boolean b) return f.booleanNode(b);
        return (JsonNode) v;
    }
}
