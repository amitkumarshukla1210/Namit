package com.dtc.core.costing;

import com.dtc.core.ApiError;
import com.dtc.core.Js;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static com.dtc.core.costing.JsV.UNDEF;
import static com.dtc.core.costing.JsV.add;
import static com.dtc.core.costing.JsV.get;
import static com.dtc.core.costing.JsV.num;
import static com.dtc.core.costing.JsV.or;
import static com.dtc.core.costing.JsV.str;
import static com.dtc.core.costing.JsV.strictEq;
import static com.dtc.core.costing.JsV.truthy;

/**
 * Stage P (Amit, 2026-10-17): the figures of Project Management (BOM Cost &amp; Capex
 * Movement Tracker) and its Data Management page, worked out on the server from the
 * revision rows kept in the database (list dtc_pm_revisions, one row per cost revision).
 * Each op is the page's own JavaScript, line for line, with JavaScript's rules for
 * "x || 0", "+", comparisons, Math.round and toFixed -- so every KPI card, chart and
 * table shows exactly what the page always showed. The page only draws and formats.
 *
 *   parts(rows)     pmAggregatePartsFromRevisions: one summary row per part
 *   op "view"  { scope: { portfolio, projCode, group, partCode } }
 *                   -> { kpis, scale, trend, bom, capex }  (ccRenderKpis / ccRenderCharts / ccRenderTrendChart)
 *   op "revContext" { partCode } -> { lastId, nextCapexRev }  (dmOpenAddRevisionModal)
 *   op "revPreview" { partCode, designImpact, commodity, negotiation } -> preview figures (dmUpdateRevPreview)
 *   op "exportOverview" { filters } -> { rows }  (pmExportCurrentView, overview level)
 */
public final class PmEngine {
    private PmEngine() {}

    static final JsonNodeFactory F = JsonNodeFactory.instance;
    static final String REV = "dtc_pm_revisions";
    static final String PROJECTS = "dtc_pm_projects";
    static final List<String> MONTHS = List.of("Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec");
    static final String BASELINE_REASON = "Baseline Set (Rev.00 / CR.00)";
    static final List<String> CAUSE_ORDER = List.of("Design Change", "Commodity & Forex Movement", "Negotiation Impact");

    /** One op on the company's rows (revs), its projects and the part summary rows of revs. */
    public static void calc(String op, JsonNode b, ArrayNode revs, ArrayNode projects, ArrayNode parts, ObjectNode out) {
        switch (op) {
            case "view" -> view(revs, parts, b.get("scope"), out);
            case "revContext" -> revContext(revs, get(b, "partCode"), out);
            case "revPreview" -> revPreview(revs, b, out);
            case "exportOverview" -> out.set("rows", exportOverview(projects, b.get("filters")));
            default -> throw new ApiError(400, "op must be data, view, revContext, revPreview or exportOverview.");
        }
    }

    // ------------------------------------------------------------------ JavaScript rules
    /** Math.round(x): the nearest integer, halves upward. */
    static double round(double x) {
        if (Double.isNaN(x) || Double.isInfinite(x)) return x;
        double f = Math.floor(x);
        double r = (x - f >= 0.5) ? f + 1 : f;
        return (r == 0 && (x < 0 || (x == 0 && 1 / x < 0))) ? -0.0 : r;
    }

    /** (x).toFixed(d) */
    static String toFixed(double x, int d) {
        if (Double.isNaN(x)) return "NaN";
        if (Math.abs(x) >= 1e21) return Js.numberToString(x);
        if (x < 0) return "-" + toFixed(-x, d);
        return new BigDecimal(x).setScale(d, RoundingMode.HALF_UP).toPlainString();
    }

    /** a <= b, a > b, a >= b as JavaScript compares (text with text, otherwise numbers). */
    static boolean le(Object a, Object b) {
        if (a instanceof String x && b instanceof String y) return x.compareTo(y) <= 0;
        return num(a) <= num(b);
    }

    static boolean gt(Object a, Object b) {
        if (a instanceof String x && b instanceof String y) return x.compareTo(y) > 0;
        return num(a) > num(b);
    }

    static boolean ge(Object a, Object b) {
        if (a instanceof String x && b instanceof String y) return x.compareTo(y) >= 0;
        return num(a) >= num(b);
    }

    /** The property name obj[v] uses. */
    static String key(Object v) {
        return str(v);
    }

    /** A JS value for the answer (NaN / Infinity kept as {"__n": text}, undefined as {"__u": 1}). */
    static JsonNode out(Object v) {
        if (v == UNDEF) { ObjectNode u = F.objectNode(); u.put("__u", 1); return u; }
        if (v instanceof Double d) return RmSheetEngine.n(d);
        return JsV.toNode(v);
    }

    static void put(ObjectNode o, String k, Object v) {
        if (v == UNDEF) return; // JSON.stringify leaves undefined out
        o.set(k, out(v));
    }

    static boolean isArrayIndex(String k) {
        if (k.isEmpty() || k.length() > 10) return false;
        if (k.length() > 1 && k.charAt(0) == '0') return false;
        for (int i = 0; i < k.length(); i++) if (k.charAt(i) < '0' || k.charAt(i) > '9') return false;
        return Long.parseLong(k) < 4294967295L;
    }

    /** Object.keys order: array-index names first (ascending), then the rest as added. */
    static List<String> objectKeys(Map<String, ?> m) {
        List<String> idx = new ArrayList<>(), rest = new ArrayList<>();
        for (String k : m.keySet()) (isArrayIndex(k) ? idx : rest).add(k);
        idx.sort((a, b) -> Long.compare(Long.parseLong(a), Long.parseLong(b)));
        idx.addAll(rest);
        return idx;
    }

    /** parseInt(s, 10) */
    static double parseInt10(String s) {
        int i = 0, n = s.length();
        while (i < n && Js.trim(String.valueOf(s.charAt(i))).isEmpty()) i++;
        boolean neg = false;
        if (i < n && (s.charAt(i) == '+' || s.charAt(i) == '-')) { neg = s.charAt(i) == '-'; i++; }
        int st = i;
        while (i < n && s.charAt(i) >= '0' && s.charAt(i) <= '9') i++;
        if (i == st) return Double.NaN;
        double v = Double.parseDouble(s.substring(st, i));
        return neg ? -v : v;
    }

    static boolean jsSpace(char c) {
        return Js.trim(String.valueOf(c)).isEmpty();
    }

    // ------------------------------------------------------------------ pmAggregatePartsFromRevisions
    public static ArrayNode parts(ArrayNode revisions) {
        List<String> order = new ArrayList<>();
        Map<String, List<JsonNode>> byPart = new LinkedHashMap<>();
        for (JsonNode r : revisions) {
            String k = key(get(r, "partCode"));
            if (!byPart.containsKey(k)) { byPart.put(k, new ArrayList<>()); order.add(k); }
            byPart.get(k).add(r);
        }
        ArrayNode outArr = F.arrayNode();
        for (String pc : order) {
            List<JsonNode> rows = byPart.get(pc);
            JsonNode first = rows.get(0), last = rows.get(rows.size() - 1);
            Object designImpact = 0.0, commodity = 0.0, negotiation = 0.0, netChange = 0.0;
            double toolingDesignChg = 0, toolingOtherChg = 0;
            Set<String> causesSeen = new LinkedHashSet<>();
            for (int idx = 0; idx < rows.size(); idx++) {
                JsonNode r = rows.get(idx);
                designImpact = add(designImpact, or(get(r, "designImpact"), 0.0));
                commodity = add(commodity, or(get(r, "commodity"), 0.0));
                negotiation = add(negotiation, or(get(r, "negotiation"), 0.0));
                netChange = add(netChange, or(get(r, "netChange"), 0.0));
                if (idx > 0) {
                    double incr = round(num(or(get(r, "toolingIncrement"), 0.0)) * 100000);
                    String reasonStr = str(or(get(r, "reason"), ""));
                    if (reasonStr.contains("Design Change")) toolingDesignChg += incr;
                    else toolingOtherChg += incr;
                }
                for (String part : str(or(get(r, "reason"), "")).split(";", -1)) {
                    String c = Js.trim(part);
                    if (!c.isEmpty() && !c.equals(BASELINE_REASON)) causesSeen.add(c);
                }
            }
            StringBuilder reason = new StringBuilder();
            for (String c : CAUSE_ORDER) if (causesSeen.contains(c)) { if (reason.length() > 0) reason.append("; "); reason.append(c); }
            if (reason.length() > 0) reason.append(';');
            double toolingBaseline = round(num(or(get(first, "toolingCost"), 0.0)) * 100000);
            double tooling = round(num(or(get(last, "toolingCost"), 0.0)) * 100000);
            ObjectNode p = F.objectNode();
            put(p, "portfolio", get(first, "portfolio"));
            put(p, "projCode", get(first, "projCode"));
            put(p, "projName", get(first, "projName"));
            put(p, "projStatus", get(first, "projStatus"));
            put(p, "group", get(first, "group"));
            put(p, "partCode", get(first, "partCode"));
            put(p, "partName", get(first, "partName"));
            put(p, "designRev", get(last, "designRev"));
            put(p, "capexRev", get(last, "capexRev"));
            put(p, "designImpact", designImpact);
            put(p, "commodity", commodity);
            put(p, "negotiation", negotiation);
            put(p, "netChange", netChange);
            put(p, "baseline", get(first, "baseline"));
            put(p, "running", get(last, "running"));
            put(p, "bmValue", get(first, "bmValue"));
            put(p, "toolingBaseline", toolingBaseline);
            put(p, "toolingDesignChg", toolingDesignChg);
            put(p, "toolingOtherChg", toolingOtherChg);
            put(p, "tooling", tooling);
            put(p, "reason", reason.length() > 0 ? reason.toString() : BASELINE_REASON);
            put(p, "status", "Approved");
            put(p, "bm1Name", ""); put(p, "bm2Name", ""); put(p, "bm3Name", "");
            put(p, "bm1Cost", 0.0); put(p, "bm2Cost", 0.0); put(p, "bm3Cost", 0.0);
            put(p, "entryDate", get(last, "entryDate"));
            put(p, "entryMonth", get(last, "entryMonth"));
            outArr.add(p);
        }
        return outArr;
    }

    // ------------------------------------------------------------------ the tree selection
    /** ccFilteredParts() */
    static List<JsonNode> scoped(ArrayNode parts, JsonNode scope) {
        List<JsonNode> out = new ArrayList<>();
        for (JsonNode p : parts) {
            boolean ok = true;
            for (String k : List.of("portfolio", "projCode", "group", "partCode")) {
                Object s = get(scope, k);
                if (truthy(s) && !strictEq(get(p, k), s)) { ok = false; break; }
            }
            if (ok) out.add(p);
        }
        return out;
    }

    /** ccSum(parts, key) */
    static Object sum(List<JsonNode> parts, String k) {
        Object s = 0.0;
        for (JsonNode p : parts) s = add(s, or(get(p, k), 0.0));
        return s;
    }

    static void view(ArrayNode revisions, ArrayNode all, JsonNode scope, ObjectNode out) {
        List<JsonNode> parts = scoped(all, scope);
        out.set("kpis", kpis(parts));
        boolean isPart = truthy(get(scope, "partCode"));
        // ccSetLevelScale([ccSum(baseline), ccSum(running)])
        double scale = 1;
        if (!isPart) {
            double maxAbs = 0;
            for (Object v : List.of(sum(parts, "baseline"), sum(parts, "running"))) maxAbs = Math.max(maxAbs, Math.abs(num(or(v, 0.0))));
            if (maxAbs >= 10000) scale = 1000;
        }
        out.put("scale", (int) scale);
        out.set("trend", trend(revisions, parts, isPart, get(scope, "partCode")));
        // BOM Cost Change waterfall
        Object baseline = sum(parts, "baseline");
        Object[][] steps = {{"Design Impact", sum(parts, "designImpact")}, {"Commodity & Forex", sum(parts, "commodity")},
                {"Negotiation Impact", sum(parts, "negotiation")}};
        ObjectNode bom = waterfall("Baseline Cost", baseline, steps, "Running Cost");
        out.set("bom", bom);
        Object[][] tsteps = {{"Change due to Design", sum(parts, "toolingDesignChg")}, {"Other Cause", sum(parts, "toolingOtherChg")}};
        out.set("capex", waterfall("Baseline", sum(parts, "toolingBaseline"), tsteps, "Current Status"));
    }

    static ObjectNode waterfall(String firstLabel, Object start, Object[][] steps, String lastLabel) {
        ArrayNode bars = F.arrayNode();
        List<Double> ends = new ArrayList<>();
        bars.add(bar(firstLabel, 0.0, start, "#375D8C", start, false));
        ends.add(0.0); ends.add(num(start));
        Object cum = start;
        for (Object[] s : steps) {
            Object next = add(cum, s[1]);
            double a = num(cum), c = num(next);
            double from = Math.min(a, c), to = Math.max(a, c);
            bars.add(bar((String) s[0], from, to, ge(s[1], 0.0) ? "#b3382c" : "#2f7d46", s[1], true));
            ends.add(from); ends.add(to);
            cum = next;
        }
        bars.add(bar(lastLabel, 0.0, cum, "#375D8C", cum, false));
        ends.add(0.0); ends.add(num(cum));
        // the y axis (BOM chart): 15% room around the bar ends
        double min = Double.POSITIVE_INFINITY, max = Double.NEGATIVE_INFINITY;
        for (double v : ends) { min = Math.min(min, v); max = Math.max(max, v); }
        ObjectNode o = F.objectNode();
        o.set("bars", bars);
        axis(min, max, o);
        return o;
    }

    static ObjectNode bar(String label, Object from, Object to, String color, Object value, boolean signed) {
        ObjectNode b = F.objectNode();
        b.put("label", label);
        b.set("from", out(from));
        b.set("to", out(to));
        b.put("color", color);
        b.set("value", out(value));
        b.put("signed", signed);
        return b;
    }

    /** pad = 15% of the range (or 10% of the top, at least 1); floor / ceil; never below 0 */
    static void axis(double minVal, double maxVal, ObjectNode o) {
        double range = maxVal - minVal;
        double pad = range > 0 ? range * 0.15 : Math.max(1, maxVal * 0.1);
        o.set("axisMin", out(Math.max(0, Math.floor(minVal - pad))));
        o.set("axisMax", out(Math.ceil(maxVal + pad)));
    }

    /** ccRenderTrendChart(parts) -- labels, baseline line, running line, y axis */
    static ObjectNode trend(ArrayNode revisions, List<JsonNode> parts, boolean isPart, Object partCode) {
        List<Object> labels = new ArrayList<>(), baselineData = new ArrayList<>(), runningData = new ArrayList<>();
        if (isPart) {
            List<JsonNode> revs = new ArrayList<>();
            for (JsonNode r : revisions) if (strictEq(get(r, "partCode"), partCode)) revs.add(r);
            Object baselineVal = revs.isEmpty() ? 0.0 : get(revs.get(0), "baseline");
            for (JsonNode r : revs) {
                labels.add(get(r, "capexRev"));
                baselineData.add(baselineVal);
                runningData.add(get(r, "running"));
            }
        } else {
            Set<String> inScope = new LinkedHashSet<>();
            for (JsonNode p : parts) inScope.add(key(get(p, "partCode")));
            Map<String, Object> netByMonth = new LinkedHashMap<>();
            for (JsonNode r : revisions) {
                if (!inScope.contains(key(get(r, "partCode")))) continue;
                String m = key(or(get(r, "entryMonth"), "Unknown"));
                Object prev = netByMonth.containsKey(m) ? netByMonth.get(m) : UNDEF;
                netByMonth.put(m, add(or(prev, 0.0), or(get(r, "netChange"), 0.0)));
            }
            List<String> ks = objectKeys(netByMonth);
            ks.sort((a, b) -> Double.compare(monthSortKey(a), monthSortKey(b)));
            Object baselineTotal = sum(parts, "baseline");
            Object cum = baselineTotal;
            for (String m : ks) {
                labels.add(m);
                baselineData.add(baselineTotal);
                cum = add(cum, netByMonth.get(m));
                runningData.add(cum);
            }
        }
        double min = Double.POSITIVE_INFINITY, max = Double.NEGATIVE_INFINITY;
        for (List<Object> l : List.of(baselineData, runningData)) for (Object v : l) { double d = num(v); min = Math.min(min, d); max = Math.max(max, d); }
        ObjectNode o = F.objectNode();
        ArrayNode la = o.putArray("labels"), ba = o.putArray("baseline"), ra = o.putArray("running");
        for (Object v : labels) la.add(v == UNDEF ? F.nullNode() : out(v));
        for (Object v : baselineData) ba.add(out(v));
        for (Object v : runningData) ra.add(out(v));
        axis(min, max, o);
        return o;
    }

    /** ccMonthSortKey("Jan-24") = 24 * 12 + 0 */
    static double monthSortKey(String label) {
        String[] parts = label.split("-", -1);
        int idx = MONTHS.indexOf(parts[0]);
        double yy = parseInt10(parts.length > 1 ? parts[1] : "undefined");
        if (Double.isNaN(yy)) yy = 0;
        return yy * 12 + (idx >= 0 ? idx : 0);
    }

    // ------------------------------------------------------------------ the four KPI cards
    static ObjectNode kpis(List<JsonNode> parts) {
        Set<String> projects = new LinkedHashSet<>();
        Map<String, Object> statusOf = new LinkedHashMap<>();
        for (JsonNode p : parts) {
            String k = key(get(p, "projCode"));
            projects.add(k);
            if (!statusOf.containsKey(k)) statusOf.put(k, or(get(p, "projStatus"), "Active"));
        }
        int active = 0, closed = 0, hold = 0;
        for (Object s : statusOf.values()) {
            if (strictEq(s, "Active")) active++;
            if (strictEq(s, "Closed")) closed++;
            if (strictEq(s, "Hold")) hold++;
        }
        int bomGreen = 0, capexGreen = 0;
        double overrun = 0;
        for (JsonNode p : parts) {
            if (le(get(p, "running"), get(p, "baseline"))) bomGreen++;
            if (le(get(p, "tooling"), get(p, "toolingBaseline"))) capexGreen++;
            overrun = overrun + Math.max(0, num(get(p, "tooling")) - num(get(p, "toolingBaseline")));
        }
        Object bomBase = sum(parts, "baseline"), bomRun = sum(parts, "running"), bmBase = sum(parts, "bmValue");
        Object capBase = sum(parts, "toolingBaseline"), capAct = sum(parts, "tooling");
        ObjectNode k = F.objectNode();
        k.put("totalParts", parts.size());
        k.put("totalProjects", projects.size());
        k.put("activeCount", active);
        k.put("closedCount", closed);
        k.put("holdCount", hold);
        k.put("bomGreenCount", bomGreen);
        k.put("capexGreenCount", capexGreen);
        k.set("bomBaselineSum", out(bomBase));
        k.set("bomRunningSum", out(bomRun));
        k.set("bomBmBaselineSum", out(bmBase));
        k.set("capexBaselineSum", out(capBase));
        k.set("capexActualSum", out(capAct));
        k.set("totalOverrun", out(overrun));
        k.put("bomRag", truthy(bomBase) ? (gt(bomRun, bomBase) ? "rag-red" : "rag-green") : "rag-green");
        k.put("bomPct", truthy(bomBase) ? toFixed(num(bomRun) / num(bomBase) * 100, 1) : "0.0");
        k.put("capexRag", truthy(capBase) ? (gt(capAct, capBase) ? "rag-red" : "rag-green") : "rag-green");
        k.put("capexPct", truthy(capBase) ? toFixed(num(capAct) / num(capBase) * 100, 1) : "0.0");
        k.put("overrunRag", overrun > 0 ? "rag-red" : "rag-green");
        return k;
    }

    // ------------------------------------------------------------------ a new cost revision
    /** dmCapexRevNum("CR.07") = 7 */
    static double capexRevNum(Object v) {
        String s = str(or(v, ""));
        int e = s.length();
        while (e > 0 && jsSpace(s.charAt(e - 1))) e--;
        int st = e;
        while (st > 0 && s.charAt(st - 1) >= '0' && s.charAt(st - 1) <= '9') st--;
        return st == e ? 0 : parseInt10(s.substring(st, e));
    }

    /** dmNextRevNumber("CR.07") = "CR.08", keeping the prefix and the zero padding. */
    static String nextRevNumber(Object v) {
        String s = str(or(v, ""));
        int e = s.length();
        while (e > 0 && jsSpace(s.charAt(e - 1))) e--;
        int st = e;
        while (st > 0 && s.charAt(st - 1) >= '0' && s.charAt(st - 1) <= '9') st--;
        String prefix = s.substring(0, Math.max(0, st));
        boolean lineBreak = false;
        for (int i = 0; i < prefix.length(); i++) {
            char c = prefix.charAt(i);
            if (c == '\n' || c == '\r' || c == ' ' || c == ' ') { lineBreak = true; break; }
        }
        if (st == e || lineBreak) return str(add(v, ".01"));
        String digits = s.substring(st, e);
        String n = Js.numberToString(parseInt10(digits) + 1);
        StringBuilder sb = new StringBuilder(n);
        while (sb.length() < digits.length()) sb.insert(0, '0');
        return prefix + sb;
    }

    /** The part's last revision (highest cost revision number; the later row on a tie). */
    static int lastIndex(ArrayNode revs, Object partCode) {
        List<Integer> idx = new ArrayList<>();
        for (int i = 0; i < revs.size(); i++) if (strictEq(get(revs.get(i), "partCode"), partCode)) idx.add(i);
        if (idx.isEmpty()) return -1;
        idx.sort((a, b) -> Double.compare(capexRevNum(get(revs.get(a), "capexRev")), capexRevNum(get(revs.get(b), "capexRev"))));
        return idx.get(idx.size() - 1);
    }

    static void revContext(ArrayNode revs, Object partCode, ObjectNode out) {
        int i = lastIndex(revs, partCode);
        if (i < 0) return;
        out.set("lastId", revs.get(i).get("id"));
        out.put("nextCapexRev", nextRevNumber(get(revs.get(i), "capexRev")));
    }

    static double inputNum(JsonNode b, String k) {
        double d = JsV.pf(get(b, k));
        return Double.isNaN(d) ? 0 : d;
    }

    static void revPreview(ArrayNode revs, JsonNode b, ObjectNode out) {
        int i = lastIndex(revs, get(b, "partCode"));
        if (i < 0) return;
        JsonNode last = revs.get(i);
        double designImpact = inputNum(b, "designImpact"), commodity = inputNum(b, "commodity"), negotiation = inputNum(b, "negotiation");
        double netChange = designImpact + commodity + negotiation;
        boolean designChanged = designImpact != 0;
        out.set("lastId", last.get("id"));
        out.set("netChange", out(netChange));
        out.set("newRunning", out(add(get(last, "running"), netChange)));
        out.put("designChanged", designChanged);
        out.put("designRevText", designChanged ? nextRevNumber(get(last, "designRev")) + " (changed)" : str(add(get(last, "designRev"), " (unchanged)")));
        out.put("nextCapexRev", nextRevNumber(get(last, "capexRev")));
    }

    // ------------------------------------------------------------------ Export (overview)
    /** pctChange(curr, base) */
    static double pctChange(Object curr, Object base) {
        return strictEq(base, 0.0) ? 0 : ((num(curr) - num(base)) / num(base) * 100);
    }

    static ArrayNode exportOverview(ArrayNode projects, JsonNode filters) {
        Object product = filters == null ? "All" : or(get(filters, "product"), "All");
        Object status = filters == null ? "All" : or(get(filters, "status"), "All");
        ArrayNode rows = F.arrayNode();
        for (JsonNode p : projects) {
            if (!strictEq(product, "All") && !strictEq(get(p, "product"), product)) continue;
            if (!strictEq(status, "All") && !strictEq(get(p, "status"), status)) continue;
            JsonNode monthly = p.get("monthly");
            if (monthly == null || !monthly.isArray() || monthly.size() == 0) continue;
            JsonNode last = monthly.get(monthly.size() - 1);
            ObjectNode r = F.objectNode();
            put(r, "Project No", get(p, "projNo"));
            put(r, "Name", get(p, "name"));
            put(r, "Product", get(p, "product"));
            put(r, "Status", get(p, "status"));
            put(r, "Kickoff", get(monthly.get(0), "month"));
            put(r, "Current Month", get(last, "month"));
            put(r, "BOM Budget", get(p, "bomBudget"));
            put(r, "BOM Current", get(last, "bomCost"));
            put(r, "BOM Variance %", round(pctChange(get(last, "bomCost"), get(p, "bomBudget")) * 10) / 10);
            put(r, "Capex Budget", get(p, "capexBudget"));
            put(r, "Capex Actual", get(last, "capexActual"));
            put(r, "Capex Variance %", round(pctChange(get(last, "capexActual"), get(p, "capexBudget")) * 10) / 10);
            rows.add(r);
        }
        return rows;
    }
}
