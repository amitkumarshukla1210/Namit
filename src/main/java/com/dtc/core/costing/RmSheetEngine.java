package com.dtc.core.costing;

import com.dtc.core.Js;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static com.dtc.core.costing.JsV.UNDEF;
import static com.dtc.core.costing.JsV.get;
import static com.dtc.core.costing.JsV.isEmptyStr;
import static com.dtc.core.costing.JsV.nullish;
import static com.dtc.core.costing.JsV.num;
import static com.dtc.core.costing.JsV.or;
import static com.dtc.core.costing.JsV.str;
import static com.dtc.core.costing.JsV.strictEq;
import static com.dtc.core.costing.JsV.truthy;
import static com.dtc.core.costing.RmImpactEngine.toNum;

/**
 * "5. Costing of RM" -- the RM costing sheet (Milestone 2 switch-over, Stage E), ported from the
 * page: computeSheet (rmtComputeSheetLocalInr / rmtComputeSheetGrouped / rmtComputeImportGroup),
 * rmtComputeSheetMultiCurrency, the Price Master rate pull of a cost revision's and an Import
 * Group's RM lines (refreshMasterRmLineRatesFromPriceMaster / refreshGroupRmLineRatesFromPriceMaster)
 * and the day-weighted average of a rate series over a date window (rmtPmComputeRange).
 *
 * Reads the page's Reference Data (daily RM rates, the material rate history, the forex history),
 * sent with each call by fingerprint. Every sum is taken in the page's order, so each figure is
 * the same double the page had. A number that is not finite is written as {"__n": "NaN"} (and an
 * unset value as {"__u": 1}) so the page can restore it exactly.
 */
final class RmSheetEngine {
    private RmSheetEngine() {}

    static final JsonNodeFactory F = JsonNodeFactory.instance;

    static class Fail extends RuntimeException {
        Fail(String m) { super(m, null, false, false); }
    }

    // ===================================================================
    // The Reference Data a sheet reads
    // ===================================================================

    static final class Ref {
        final JsonNode daily, matRate;
        final RmImpactEngine.Data d;

        Ref(RefData ref) {
            // loadJSON(K_DAILY_RATES, { materials: [], rows: [] }): only a missing key takes the
            // fallback; a stored "null" stays null (and fails where the page would)
            JsonNode dr = ref.raw("rmt_daily_rates");
            this.daily = (dr == null || dr.isMissingNode()) ? defaultDaily() : dr;
            this.matRate = ref.raw("rmt_material_rate_history");
            this.d = new RmImpactEngine.Data(ref);
        }

        private static JsonNode defaultDaily() {
            ObjectNode o = F.objectNode();
            o.putArray("materials");
            o.putArray("rows");
            return o;
        }
    }

    // ===================================================================
    // JavaScript helpers
    // ===================================================================

    private static void noNull(JsonNode x) {
        if (x == null || x.isNull() || x.isMissingNode()) throw new Fail("blank line");
    }

    /** (v || []) used with forEach / map / reduce */
    private static ArrayNode list(JsonNode v) {
        if (v == null || v.isMissingNode() || !truthy(JsV.of(v))) return F.arrayNode();
        if (v instanceof ArrayNode a) return a;
        throw new Fail("not a list");
    }

    /** v.forEach / v.map without a fallback: a missing list is a TypeError */
    private static ArrayNode mustList(JsonNode v) {
        if (v instanceof ArrayNode a) return a;
        throw new Fail("not a list");
    }

    private static JsonNode field(JsonNode o, String k) {
        if (o == null || !o.isObject()) {
            if (o == null || o.isNull() || o.isMissingNode()) throw new Fail("no object");
            return null;
        }
        return o.get(k);
    }

    /** a value's .length is truthy */
    private static boolean hasLength(JsonNode v) {
        if (v == null || !truthy(JsV.of(v))) return false;
        if (v.isArray()) return v.size() > 0;
        if (v.isTextual()) return !v.textValue().isEmpty();
        if (v.isObject()) return truthy(get(v, "length"));
        return false;
    }

    /** a property key: String(v) */
    private static String key(Object v) {
        return str(v);
    }

    /** a raw value back into JSON (unset stays unset) */
    static JsonNode node(Object v) {
        if (v == UNDEF) return F.missingNode();
        if (v == null) return F.nullNode();
        if (v instanceof String s) return F.textNode(s);
        if (v instanceof Double x) return n(x);
        if (v instanceof Boolean b) return F.booleanNode(b);
        return (JsonNode) v;
    }

    /** a number, with NaN / Infinity kept */
    static JsonNode n(double x) {
        if (Double.isFinite(x)) return F.numberNode(x);
        ObjectNode o = F.objectNode();
        o.put("__n", Double.isNaN(x) ? "NaN" : (x > 0 ? "Infinity" : "-Infinity"));
        return o;
    }

    /** a raw value for a writeBack: unset is marked so the page sets the key to undefined */
    static JsonNode raw(Object v) {
        if (v == UNDEF) {
            ObjectNode o = F.objectNode();
            o.put("__u", 1);
            return o;
        }
        return node(v);
    }

    /** a key the page's object always has, even when its value is unset */
    private static void putRaw(ObjectNode o, String k, Object v) {
        o.set(k, raw(v));
    }

    // ===================================================================
    // The Price Master and forex lookups
    // ===================================================================

    /** rmtPmRmSeries(materialName): [date, value] of the daily Market rates of a material, by date */
    static List<Object[]> rmSeries(Object materialName, Ref r) {
        List<Object[]> out = new ArrayList<>();
        JsonNode daily = r.daily;
        if (!truthy(materialName)) return out;
        ArrayNode mats = mustList(field(daily, "materials"));
        int mIdx = -1;
        for (int i = 0; i < mats.size(); i++) {
            Object dm = JsV.of(mats.get(i));
            if (strictEq(dm, materialName)) { mIdx = i; break; }
            if (!(dm instanceof String s)) throw new Fail("material name is not text");
            if (s.startsWith(str(materialName))) { mIdx = i; break; }
        }
        if (mIdx == -1) return out;
        for (JsonNode row : mustList(field(daily, "rows"))) {
            noNull(row);
            if (!strictEq(get(row, "type"), "Market")) continue;
            JsonNode vals = field(row, "values");
            noNull(vals);
            Object v = (vals.isArray() && mIdx < vals.size()) ? JsV.of(vals.get(mIdx)) : (vals.isObject() ? get(vals, String.valueOf(mIdx)) : UNDEF);
            if (nullish(v)) continue;
            out.add(new Object[]{get(row, "date"), v});
        }
        ImpactEngine.jsSort(out, (a, b) -> RmImpactEngine.less(a[0], b[0]) ? -1 : 1);
        return out;
    }

    /** rmtPmMaterialUnit(materialName): the material's unit on the material rate history, or "" */
    static Object materialUnit(Object materialName, Ref r) {
        for (JsonNode row : mustList(field(r.matRate, "rows"))) {
            noNull(row);
            if (strictEq(get(row, "material"), materialName)) {
                Object u = get(row, "unit");
                return truthy(u) ? u : "";
            }
        }
        return "";
    }

    private static final String[] MONTHS = {"Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec"};
    private static final Pattern MONTH_LABEL = Pattern.compile("^([A-Za-z]+)-(\\d+)$");

    /** toShortMonth(label): "Jan-2025" -> "Jan-25"; anything else as it was */
    static Object toShortMonth(Object label) {
        String s = Js.trim(str(or(label, "")));
        Matcher m = MONTH_LABEL.matcher(s);
        if (!m.matches()) return label;
        String w = m.group(1), p = w.length() > 3 ? w.substring(0, 3) : w;
        int idx = -1;
        for (int i = 0; i < MONTHS.length; i++) if (MONTHS[i].toLowerCase().equals(p.toLowerCase())) { idx = i; break; }
        if (idx == -1) return label;
        String yy = m.group(2).length() > 2 ? m.group(2).substring(m.group(2).length() - 2) : m.group(2);
        return MONTHS[idx] + "-" + yy;
    }

    private static JsonNode fxRow(Object pair, Ref r) {
        JsonNode fx = r.d.fx;
        for (JsonNode row : mustList(field(fx, "rows"))) {
            noNull(row);
            if (strictEq(get(row, "pair"), pair)) return row;
        }
        return null;
    }

    /** findForex(pair).rate: the latest month with a value, 0 when none, null when the pair is not there */
    static Double findForex(Object pair, Ref r) {
        JsonNode row = fxRow(pair, r);
        if (row == null) return null;
        ArrayNode vals = mustList(field(row, "values"));
        for (int i = vals.size() - 1; i >= 0; i--) {
            Object v = JsV.of(vals.get(i));
            if (!nullish(v) && !isEmptyStr(v)) return toNum(v);
        }
        return 0.0;
    }

    /** findForexForMonth(pair, monthShort).rate */
    static Double findForexForMonth(Object pair, Object monthShort, Ref r) {
        JsonNode row = fxRow(pair, r);
        if (row == null || !truthy(monthShort)) return findForex(pair, r);
        ArrayNode labels = mustList(field(r.d.fx, "monthLabels"));
        int idx = -1;
        for (int i = 0; i < labels.size(); i++) if (strictEq(toShortMonth(JsV.of(labels.get(i))), monthShort)) { idx = i; break; }
        JsonNode vals = field(row, "values");
        noNull(vals);
        Object v = idx == -1 ? UNDEF : ((vals.isArray() && idx < vals.size()) ? JsV.of(vals.get(idx)) : UNDEF);
        if (idx == -1 || nullish(v) || isEmptyStr(v)) return findForex(pair, r);
        return toNum(v);
    }

    /** rmtLineFxRate(sheet, lineCcy, fxDateSrc) */
    static double lineFxRate(JsonNode sheet, Object lineCcy, JsonNode fxDateSrc, Ref r) {
        if (strictEq(lineCcy, "INR")) return 1;
        Double byRange = null;
        if (fxDateSrc != null && truthy(JsV.of(fxDateSrc))) {
            byRange = RmImpactEngine.computeRange(RmImpactEngine.fxSeries(lineCcy, r.d), get(fxDateSrc, "startDate"), get(fxDateSrc, "endDate"));
        }
        if (byRange != null) return toNum(byRange);
        Object cm = get(sheet, "costingMonth");
        Double fb = truthy(cm) ? findForexForMonth(lineCcy, cm, r) : findForex(lineCcy, r);
        return fb != null ? toNum(fb) : 1;
    }

    // ===================================================================
    // The Price Master rate pull
    // ===================================================================

    /**
     * refreshMasterRmLineRatesFromPriceMaster(rev) / refreshGroupRmLineRatesFromPriceMaster(g): each
     * Price-Master-priced RM line takes its paired Price Master line's material, that material's
     * unit and the day-weighted average of its daily rates over the line's window. Changes the
     * copy in place and lists what changed: [{ li, materialCode, unit, rate? }].
     */
    static ArrayNode refreshRates(JsonNode container, boolean group, Ref r) {
        ArrayNode changes = F.arrayNode();
        JsonNode rmLinesN = field(container, "rmLines");
        ArrayNode rmLines = group ? list(rmLinesN) : mustList(rmLinesN);
        for (int li = 0; li < rmLines.size(); li++) {
            JsonNode l = rmLines.get(li);
            noNull(l);
            Object lineNo = get(l, "lineNo");
            if (isEmptyStr(lineNo) || nullish(lineNo)) continue;
            if (strictEq(get(l, "pricingMode"), "direct")) continue;
            JsonNode pmLinesN = field(container, "pmLines");
            ArrayNode pmLines = group ? list(pmLinesN) : mustList(pmLinesN);
            JsonNode pm = null;
            for (JsonNode p : pmLines) { noNull(p); if (toNum(get(p, "lineNo")) == toNum(lineNo)) { pm = p; break; } }
            if (pm == null) continue;
            if (!(l instanceof ObjectNode lo)) throw new Fail("RM line is not an object");
            Object material = get(pm, "material");
            Object unit = materialUnit(material, r);
            Double price = RmImpactEngine.computeRange(rmSeries(material, r), get(pm, "startDate"), get(pm, "endDate"));
            ObjectNode c = changes.addObject();
            c.put("li", li);
            c.set("materialCode", raw(material));
            c.set("unit", raw(unit));
            if (material == UNDEF) lo.remove("materialCode"); else lo.set("materialCode", node(material));
            lo.set("unit", node(unit));
            if (price != null) { lo.put("rate", (double) price); c.set("rate", n(price)); }
            else if (!truthy(material)) { lo.put("rate", 0); c.put("rate", 0); }
        }
        return changes;
    }

    // ===================================================================
    // The costing sheet
    // ===================================================================

    /** rmtCostLineBase(l, appliesToMap, wholeBase) */
    private static double costLineBase(JsonNode l, Map<String, Double> byMaterial, double whole) {
        Object at = get(l, "appliesTo");
        if (!truthy(at)) return whole;
        Double hit = byMaterial.get(key(at));
        return hit != null ? hit : whole;
    }

    /** { name, mode, value, appliesTo, amount } */
    private static ObjectNode resolved(JsonNode l, double amt) {
        ObjectNode o = F.objectNode();
        putRaw(o, "name", get(l, "name"));
        putRaw(o, "mode", get(l, "mode"));
        putRaw(o, "value", get(l, "value"));
        putRaw(o, "appliesTo", get(l, "appliesTo"));
        o.set("amount", n(amt));
        return o;
    }

    private static double lineValue(JsonNode l) {
        return toNum(get(l, "value"));
    }

    /** computeSheet(sheet): the Import Group sheet or the local INR one */
    static ObjectNode computeSheet(JsonNode sheet, Ref r, ArrayNode groupChanges) {
        noNull(sheet);
        if (hasLength(field(sheet, "importGroups"))) return computeGrouped(sheet, r, groupChanges);
        return computeLocalInr(sheet);
    }

    /** rmtComputeSheetLocalInr(sheet) */
    static ObjectNode computeLocalInr(JsonNode sheet) {
        Map<String, Double> byMaterial = new HashMap<>();
        ArrayNode rmLineValues = F.arrayNode();
        double totalRM = 0;
        List<Double> values = new ArrayList<>();
        for (JsonNode l : list(field(sheet, "rmLines"))) {
            noNull(l);
            double perKg = RmImpactEngine.perKg(RmImpactEngine.lineRate(l), get(l, "unit"), RmImpactEngine.lineUnitFactor(l, sheet));
            double valueInr = toNum(get(l, "usageRatio")) * perKg;
            Object mc = get(l, "materialCode");
            if (truthy(mc)) byMaterial.put(key(mc), orZero(byMaterial.get(key(mc))) + valueInr);
            ObjectNode o = rmLineValues.addObject();
            putRaw(o, "materialCode", mc);
            o.put("currency", "INR");
            o.put("fxRate", 1);
            o.set("perKg", n(perKg));
            o.set("valueInr", n(valueInr));
            values.add(valueInr);
        }
        for (double v : values) totalRM = totalRM + v;
        double totalProcess = 0;
        for (JsonNode l : list(field(sheet, "processLines"))) { noNull(l); totalProcess = totalProcess + lineValue(l); }
        double exWorks = totalRM + totalProcess;
        double totalOther = 0;
        ArrayNode otherResolved = F.arrayNode();
        for (JsonNode l : list(field(sheet, "otherLines"))) {
            noNull(l);
            double base = costLineBase(l, byMaterial, exWorks);
            double amt = strictEq(get(l, "mode"), "pct") ? base * (lineValue(l) / 100) : lineValue(l);
            totalOther += amt;
            otherResolved.add(resolved(l, amt));
        }
        double cif = exWorks + totalOther;
        double landedTotal = 0;
        ArrayNode landedResolved = F.arrayNode();
        for (JsonNode l : list(field(sheet, "landedLines"))) {
            noNull(l);
            double amt = strictEq(get(l, "mode"), "pct") ? cif * (lineValue(l) / 100) : lineValue(l);
            landedTotal += amt;
            landedResolved.add(resolved(l, amt));
        }
        double disc = RmImpactEngine.discPrem(sheet);
        double finalCost = cif + landedTotal + disc;
        ObjectNode o = F.objectNode();
        o.set("totalRM", n(totalRM)); o.set("totalProcess", n(totalProcess)); o.set("exWorksCost", n(exWorks));
        o.set("totalOther", n(totalOther)); o.set("otherResolved", otherResolved); o.set("cifSource", n(cif));
        o.put("fxRate", 1); o.set("cifInrPerUnit", n(cif)); o.set("cifInrPerKg", n(cif));
        o.set("landedResolved", landedResolved); o.set("landedTotal", n(landedTotal));
        o.set("discPremAmount", n(disc)); o.set("finalCost", n(finalCost));
        o.put("currency", "INR");
        o.put("localInrOnly", true); o.set("rmLineValues", rmLineValues);
        return o;
    }

    // ===================================================================
    // The per-line figures the cost revision editor shows (Stage G)
    // ===================================================================

    /** (x || 0) for a number */
    private static double z(double x) { return (x == 0 || Double.isNaN(x)) ? 0 : x; }

    /** rev.rmLines.findIndex(l => toNum(l.lineNo) === toNum(p.lineNo)) */
    private static int rmIndex(ArrayNode rmLines, JsonNode p) {
        double want = toNum(get(p, "lineNo"));
        for (int i = 0; i < rmLines.size(); i++) {
            JsonNode l = rmLines.get(i);
            noNull(l);
            if (toNum(get(l, "lineNo")) == want) return i;
        }
        return -1;
    }

    /**
     * The per-line figures of the cost revision editor: for each Price Master line the material's
     * unit and day-weighted rate, the line's matching RM line, the unit factor shown, the effective
     * rate and the line's value; for each Import Group the same at the group's own forex and
     * the line's value at that group's forex.
     */
    static ObjectNode lines(JsonNode sheet, Ref r) {
        ObjectNode out = F.objectNode();
        boolean grouped = hasLength(field(sheet, "importGroups"));
        ArrayNode rmLines = mustList(field(sheet, "rmLines"));
        ArrayNode rows = out.putArray("rows");
        ArrayNode pmLines = mustList(field(sheet, "pmLines"));
        for (JsonNode p : pmLines) {
            noNull(p);
            Object mat = get(p, "material");
            Double pRm = RmImpactEngine.computeRange(rmSeries(mat, r), get(p, "startDate"), get(p, "endDate"));
            Object pUnit = materialUnit(mat, r);
            int rmIdx = rmIndex(rmLines, p);
            JsonNode rl;
            if (rmIdx != -1) rl = rmLines.get(rmIdx);
            else {
                ObjectNode d = F.objectNode();
                d.put("usageRatio", 1);
                d.set("rate", n(pRm == null ? 0 : z(pRm)));
                if (!grouped) putRaw(d, "unit", pUnit);
                rl = d;
            }
            ObjectNode o = rows.addObject();
            o.set("pRmPrice", pRm == null ? F.nullNode() : n(pRm));
            putRaw(o, "pUnit", pUnit);
            o.put("rmIdx", rmIdx);
            Object unit = or(get(rl, "unit"), pUnit);
            double eff = RmImpactEngine.lineRate(rl);
            double ur = toNum(get(rl, "usageRatio"));
            o.set("effRate", n(eff));
            o.set("netVal", n(ur * eff));
            if (grouped) {
                putRaw(o, "uf", RmImpactEngine.perKgUnit(unit) ? (Object) 1.0 : RmImpactEngine.lineUnitFactor(rl, sheet));
            } else {
                Object uf = RmImpactEngine.lineUnitFactor(rl, sheet);
                putRaw(o, "uf", uf);
                o.set("valueInr", n(ur * RmImpactEngine.perKg(eff, unit, uf)));
            }
        }
        ArrayNode groups = out.putArray("groups");
        if (grouped) {
            ArrayNode gl = mustList(field(sheet, "importGroups"));
            for (int gi = 0; gi < gl.size(); gi++) {
                JsonNode g = gl.get(gi);
                noNull(g);
                ObjectNode go = groups.addObject();
                go.put("gi", gi);
                ArrayNode grows = go.putArray("rows");
                ArrayNode gpm = list(field(g, "pmLines"));
                ArrayNode grm = list(field(g, "rmLines"));
                for (JsonNode p : gpm) {
                    noNull(p);
                    Object mat = get(p, "material");
                    Double pRm = RmImpactEngine.computeRange(rmSeries(mat, r), get(p, "startDate"), get(p, "endDate"));
                    Object pUnit = materialUnit(mat, r);
                    int rmIdx = rmIndex(grm, p);
                    JsonNode rl;
                    if (rmIdx != -1) rl = grm.get(rmIdx);
                    else {
                        ObjectNode d = F.objectNode();
                        d.put("usageRatio", 1);
                        d.set("rate", n(pRm == null ? 0 : z(pRm)));
                        rl = d;
                    }
                    Object unit = or(get(rl, "unit"), pUnit);
                    Object guf = get(g, "unitFactor");
                    Object uf = RmImpactEngine.perKgUnit(unit) ? (Object) 1.0
                            : ((!nullish(guf) && !isEmptyStr(guf)) ? (Object) toNum(guf) : or(get(sheet, "unitFactor"), 1000.0));
                    double eff = RmImpactEngine.lineRate(rl);
                    double perKg = RmImpactEngine.perKg(eff, unit, uf);
                    double netVal = toNum(get(rl, "usageRatio")) * perKg;
                    Object ccy = or(get(g, "currency"), "");
                    double fx = strictEq(ccy, "INR") ? 1 : lineFxRate(sheet, ccy, at(gpm, 0), r);
                    ObjectNode o = grows.addObject();
                    o.set("pRmPrice", pRm == null ? F.nullNode() : n(pRm));
                    putRaw(o, "pUnit", pUnit);
                    o.put("rmIdx", rmIdx);
                    putRaw(o, "uf", uf);
                    o.set("effRate", n(eff));
                    o.set("netVal", n(netVal));
                    o.set("fx", n(fx));
                    o.set("netValFx", n(z(netVal) * z(fx)));
                }
            }
        }
        return out;
    }

    // ===================================================================
    // Stage I -- the figures of a frozen (or live) cost breakdown, as the
    // certificate, its Excel export and the full breakdown view show them
    // ===================================================================

    /** (x || []) that must be a list -- the page's .map / .forEach on anything else fails */
    private static ArrayNode orList(JsonNode v) {
        if (v == null || v.isNull() || !truthy(JsV.of(v))) return F.arrayNode();
        if (v instanceof ArrayNode a) return a;
        throw new IllegalArgumentException("not a list");
    }

    /** a line the page reads a field of (null fails there) */
    private static JsonNode line(JsonNode l) {
        if (l == null || l.isNull()) throw new IllegalArgumentException("blank line");
        return l;
    }

    /**
     * rmtBuildFullBreakdownHtml / certificate Excel / live breakdown Excel:
     * rm[i] = { eff: base + Delta, net: usage ratio x eff }, other[i] / landed[i] = the line's amount
     * (a % line is that % of Ex-Works / CIF).
     */
    static ObjectNode breakdown(JsonNode b) {
        ObjectNode out = F.objectNode();
        ArrayNode rm = out.putArray("rm"), other = out.putArray("other"), landed = out.putArray("landed");
        Object ex = get(b, "exWorksCost"), cif = get(b, "cifInrPerKg");
        for (JsonNode l : orList(b.get("rmLines"))) {
            line(l);
            double eff = RmImpactEngine.lineRate(l);
            ObjectNode o = rm.addObject();
            o.set("eff", n(eff));
            o.set("net", n(toNum(get(l, "usageRatio")) * eff));
        }
        for (JsonNode l : orList(b.get("otherLines"))) {
            line(l);
            other.add(n(strictEq(get(l, "mode"), "pct") ? (num(ex) * (toNum(get(l, "value")) / 100)) : toNum(get(l, "value"))));
        }
        for (JsonNode l : orList(b.get("landedLines"))) {
            line(l);
            landed.add(n(strictEq(get(l, "mode"), "pct") ? (num(cif) * (toNum(get(l, "value")) / 100)) : toNum(get(l, "value"))));
        }
        return out;
    }

    // ===================================================================
    // Stage J -- the rest of the RM side's figures
    // ===================================================================

    /** rmtDiscPremAmount(container): the Discount (-) / Premium (+) in rupees */
    static double discPremAmount(JsonNode c) {
        double val = toNum((c == null || !truthy(JsV.of(c))) ? JsV.of(c) : get(c, "discPremValue"));
        if (val == 0 || c == null || !truthy(JsV.of(c)) || !truthy(get(c, "discPremKind"))) return 0;
        return strictEq(get(c, "discPremKind"), "discount") ? -val : val;
    }

    /**
     * rmtRollDirectRates(rev): every Direct line's Delta folded into its base rate, then the
     * Discount / Premium folded into the Direct lines (split by what each contributes).
     * Done on a copy; the answer says what the page writes back: per container (the sheet,
     * then each Import Group) the Direct lines' new rates, and whether the Discount / Premium
     * was cleared.
     */
    static ObjectNode rollRates(JsonNode rev0) {
        if (!(rev0 instanceof ObjectNode)) throw new IllegalArgumentException("not a revision");
        ObjectNode rev = rev0.deepCopy();
        java.util.List<ObjectNode> containers = new java.util.ArrayList<>();
        containers.add(rev);
        for (JsonNode g : orList(rev.get("importGroups"))) containers.add(g instanceof ObjectNode go ? go : null);
        // rollLines: the sheet's lines, then each group's
        for (ObjectNode c : containers) {
            if (c == null) throw new IllegalArgumentException("blank group");
            for (JsonNode l : orList(c.get("rmLines"))) {
                line(l);
                if (!strictEq(get(l, "pricingMode"), "direct")) continue;
                double eff = RmImpactEngine.lineRate(l);
                ((ObjectNode) l).set("rate", n(eff));
                ((ObjectNode) l).put("directDelta", "");
            }
        }
        ObjectNode out = F.objectNode();
        ArrayNode res = out.putArray("containers");
        for (ObjectNode c : containers) {
            ObjectNode o = res.addObject();
            o.put("cleared", rollDiscPrem(c));
            ArrayNode rates = o.putArray("rates");
            for (JsonNode l : orList(c.get("rmLines"))) rates.add(strictEq(get(l, "pricingMode"), "direct") ? l.get("rate") : F.nullNode());
        }
        return out;
    }

    /** rmtRollDiscPremIntoBase(container) -- true when the Discount / Premium was folded (and is to be cleared) */
    private static boolean rollDiscPrem(ObjectNode c) {
        double amt = discPremAmount(c);
        if (amt == 0) return false;            // nothing to fold (the page clears nothing either)
        java.util.List<ObjectNode> direct = new java.util.ArrayList<>();
        for (JsonNode l : orList(c.get("rmLines"))) {
            line(l);
            if (strictEq(get(l, "pricingMode"), "direct") && toNum(get(l, "usageRatio")) != 0) direct.add((ObjectNode) l);
        }
        if (direct.isEmpty()) return false;
        double[] contrib = new double[direct.size()];
        for (int i = 0; i < contrib.length; i++) contrib[i] = Math.abs(toNum(get(direct.get(i), "usageRatio")) * RmImpactEngine.lineRate(direct.get(i)));
        double total = 0;
        for (double x : contrib) total = total + x;
        for (int i = 0; i < contrib.length; i++) {
            ObjectNode l = direct.get(i);
            double share = (total != 0 && !Double.isNaN(total)) ? (amt * (contrib[i] / total)) : (amt / direct.size());
            l.set("rate", n(toNum(get(l, "rate")) + (share / toNum(get(l, "usageRatio")))));
        }
        return true;
    }

    /** renderMatRateTable: a month's rate = the plain average of the days that have one ("+=" as the page adds) */
    static JsonNode monthAvg(JsonNode vals) {
        Object sum = 0.0;
        int cnt = 0;
        for (JsonNode v : orList(vals)) { sum = JsV.add(sum, JsV.of(v)); cnt++; }
        return cnt == 0 ? F.nullNode() : n(num(sum) / cnt);
    }

    /** the older costing sheet: Net Value = usage ratio x rate, per line */
    static ArrayNode usageTimesRate(JsonNode pairs) {
        ArrayNode out = F.arrayNode();
        for (JsonNode p : orList(pairs)) out.add(n(toNum(JsV.of(p.get(0))) * toNum(JsV.of(p.get(1)))));
        return out;
    }

    /** the review popup's price change: { diff, pct } (needNew: both prices must be there) */
    static ObjectNode change(JsonNode b) {
        Object oldV = get(b, "old"), newV = get(b, "new");
        boolean ok = !nullish(oldV) && (!truthy(get(b, "needNew")) || !nullish(newV));
        ObjectNode o = F.objectNode();
        if (!ok) { o.putNull("diff"); o.putNull("pct"); return o; }
        double diff = num(newV) - num(oldV);
        o.set("diff", n(diff));
        o.set("pct", truthy(oldV) ? n(diff / num(oldV) * 100) : F.nullNode());
        return o;
    }

    /** (x || 0) for a sum kept by material */
    private static double orZero(Double x) {
        return (x == null || x == 0 || x.isNaN()) ? 0 : x;
    }

    /** rmtComputeSheetGrouped(sheet) */
    static ObjectNode computeGrouped(JsonNode sheet, Ref r, ArrayNode groupChanges) {
        JsonNode pmLines = field(sheet, "pmLines");
        JsonNode fxDateSrc = (pmLines != null && truthy(JsV.of(pmLines))) ? at(pmLines, 0) : null;
        ArrayNode groups = list(field(sheet, "importGroups"));
        ArrayNode groupResults = F.arrayNode();
        List<ObjectNode> grs = new ArrayList<>();
        for (int gi = 0; gi < groups.size(); gi++) {
            JsonNode g = groups.get(gi);
            noNull(g);
            ObjectNode gc = groupChanges.addObject();
            gc.put("gi", gi);
            gc.set("lines", refreshRates(g, true, r));
            ObjectNode gr = computeImportGroup(g, sheet, fxDateSrc, r);
            grs.add(gr);
            groupResults.add(gr);
        }
        double totalImportLanded = 0;
        for (int gi = 0; gi < grs.size(); gi++) {
            JsonNode g = gi < groups.size() ? groups.get(gi) : null;
            Object ur = (g != null && truthy(JsV.of(g))) ? get(g, "usageRatio") : UNDEF;
            double part2 = (!nullish(ur) && !isEmptyStr(ur)) ? toNum(ur) : 1;
            ObjectNode gr = grs.get(gi);
            double landedInr = gr.get("__landedInr").doubleValue();
            gr.remove("__landedInr");
            gr.set("part2UsageRatio", n(part2));
            double net = part2 * landedInr;
            gr.set("part2NetValue", n(net));
            totalImportLanded = totalImportLanded + net;
        }
        double totalLocal = 0;
        for (JsonNode l : list(field(sheet, "rmLines"))) {
            noNull(l);
            double perKg = RmImpactEngine.perKg(RmImpactEngine.lineRate(l), get(l, "unit"), RmImpactEngine.lineUnitFactor(l, sheet));
            totalLocal = totalLocal + toNum(get(l, "usageRatio")) * perKg;
        }
        double totalRM = totalImportLanded + totalLocal;
        double totalProcess = 0;
        for (JsonNode l : list(field(sheet, "processLines"))) { noNull(l); totalProcess = totalProcess + lineValue(l); }
        double exWorks = totalRM + totalProcess;
        double totalOther = 0;
        ArrayNode otherResolved = F.arrayNode();
        for (JsonNode l : list(field(sheet, "otherLines"))) {
            noNull(l);
            double amt = strictEq(get(l, "mode"), "pct") ? exWorks * (lineValue(l) / 100) : lineValue(l);
            totalOther += amt;
            otherResolved.add(resolved(l, amt));
        }
        double cif = exWorks + totalOther;
        double landedTotal = 0;
        ArrayNode landedResolved = F.arrayNode();
        for (JsonNode l : list(field(sheet, "landedLines"))) {
            noNull(l);
            double amt = strictEq(get(l, "mode"), "pct") ? cif * (lineValue(l) / 100) : lineValue(l);
            landedTotal += amt;
            landedResolved.add(resolved(l, amt));
        }
        double disc = RmImpactEngine.discPrem(sheet);
        double finalCost = cif + landedTotal + disc;
        ObjectNode o = F.objectNode();
        o.set("totalRM", n(totalRM)); o.set("totalProcess", n(totalProcess)); o.set("exWorksCost", n(exWorks));
        o.set("totalOther", n(totalOther)); o.set("otherResolved", otherResolved); o.set("cifSource", n(exWorks + totalOther));
        o.putNull("fxRate"); o.set("cifInrPerUnit", n(cif)); o.set("cifInrPerKg", n(cif));
        o.set("landedResolved", landedResolved); o.set("landedTotal", n(landedTotal));
        o.set("discPremAmount", n(disc)); o.set("finalCost", n(finalCost));
        o.put("grouped", true); o.set("groupResults", groupResults);
        o.set("totalImportLanded", n(totalImportLanded)); o.set("totalLocalRM", n(totalLocal));
        return o;
    }

    /** (v || [])[i] */
    private static JsonNode at(JsonNode v, int i) {
        if (v == null || !truthy(JsV.of(v))) return null;
        if (v.isArray()) return i < v.size() ? v.get(i) : null;
        if (v.isObject()) return v.get(String.valueOf(i));
        return null;
    }

    /** rmtComputeImportGroup(g, sheet, fxDateSrc), after the group's rate pull */
    static ObjectNode computeImportGroup(JsonNode g, JsonNode sheet, JsonNode fxDateSrc, Ref r) {
        Object guf = get(g, "unitFactor");
        Object groupUnitFactor = (!nullish(guf) && !isEmptyStr(guf)) ? (Object) toNum(guf) : or(get(sheet, "unitFactor"), 1000.0);
        Map<String, Double> byMaterial = new HashMap<>();
        double totalRM = 0;
        for (JsonNode l : list(field(g, "rmLines"))) {
            noNull(l);
            double perKg = RmImpactEngine.perKg(RmImpactEngine.lineRate(l), get(l, "unit"), groupUnitFactor);
            double val = toNum(get(l, "usageRatio")) * perKg;
            Object mc = get(l, "materialCode");
            if (truthy(mc)) byMaterial.put(key(mc), orZero(byMaterial.get(key(mc))) + val);
            totalRM = totalRM + val;
        }
        double totalProcess = 0;
        for (JsonNode l : list(field(g, "processLines"))) { noNull(l); totalProcess = totalProcess + lineValue(l); }
        double exWorks = totalRM + totalProcess;
        double totalOther = 0;
        ArrayNode otherResolved = F.arrayNode();
        for (JsonNode l : list(field(g, "otherLines"))) {
            noNull(l);
            double base = costLineBase(l, byMaterial, exWorks);
            double amt = strictEq(get(l, "mode"), "pct") ? base * (lineValue(l) / 100) : lineValue(l);
            totalOther += amt;
            otherResolved.add(resolved(l, amt));
        }
        double preDuty = exWorks + totalOther;
        Object ccy = or(get(g, "currency"), "INR");
        JsonNode gpm = field(g, "pmLines");
        JsonNode gpm0 = (gpm != null && truthy(JsV.of(gpm))) ? at(gpm, 0) : null;
        JsonNode groupFxDateSrc = (gpm0 != null && truthy(JsV.of(gpm0))) ? gpm0 : fxDateSrc;
        double fxRate = strictEq(ccy, "INR") ? 1 : lineFxRate(sheet, ccy, groupFxDateSrc, r);
        double cifInr = preDuty * fxRate;
        double landedTotal = 0;
        ArrayNode landedResolved = F.arrayNode();
        for (JsonNode l : list(field(g, "landedLines"))) {
            noNull(l);
            double amt = strictEq(get(l, "mode"), "pct") ? cifInr * (lineValue(l) / 100) : lineValue(l);
            landedTotal += amt;
            landedResolved.add(resolved(l, amt));
        }
        double disc = RmImpactEngine.discPrem(g);
        double landedInr = cifInr + landedTotal + disc;
        ObjectNode o = F.objectNode();
        putRaw(o, "id", get(g, "id"));
        putRaw(o, "label", get(g, "label"));
        o.set("currency", node(ccy));
        o.set("totalRM", n(totalRM)); o.set("totalProcess", n(totalProcess)); o.set("exWorksCost", n(exWorks));
        o.set("totalOther", n(totalOther)); o.set("otherResolved", otherResolved); o.set("preDutyTotal", n(preDuty));
        o.set("fxRate", n(fxRate)); o.set("cifInr", n(cifInr)); o.set("landedResolved", landedResolved);
        o.set("landedTotal", n(landedTotal)); o.set("discPremAmount", n(disc)); o.set("landedInr", n(landedInr));
        o.put("__landedInr", landedInr);
        return o;
    }

    /** rmtComputeSheetMultiCurrency(sheet): the full-breakdown view, every line in its own currency */
    static ObjectNode computeMulti(JsonNode sheet, Ref r) {
        noNull(sheet);
        JsonNode pmLines = field(sheet, "pmLines");
        JsonNode fxDateSrc = (pmLines != null && truthy(JsV.of(pmLines))) ? at(pmLines, 0) : null;
        ArrayNode rmLineValues = F.arrayNode();
        List<Double> values = new ArrayList<>();
        List<Object> codes = new ArrayList<>();
        for (JsonNode l : mustList(field(sheet, "rmLines"))) {
            noNull(l);
            Object luf = RmImpactEngine.lineUnitFactor(l, sheet);
            double perKg = RmImpactEngine.perKg(get(l, "rate"), get(l, "unit"), luf);
            Object c = get(l, "currency");
            Object lineCcy = (!nullish(c) && !isEmptyStr(c)) ? c : (RmImpactEngine.inrUnit(get(l, "unit")) ? "INR" : get(sheet, "currency"));
            double fx = lineFxRate(sheet, lineCcy, fxDateSrc, r);
            double valueInr = toNum(get(l, "usageRatio")) * perKg * fx;
            ObjectNode o = rmLineValues.addObject();
            putRaw(o, "materialCode", get(l, "materialCode"));
            putRaw(o, "currency", lineCcy);
            o.set("fxRate", n(fx)); o.set("perKg", n(perKg)); o.set("valueInr", n(valueInr));
            values.add(valueInr);
            codes.add(get(l, "materialCode"));
        }
        double totalRM = 0;
        for (double v : values) totalRM = totalRM + v;
        Map<String, Double> byMaterial = new HashMap<>();
        for (int i = 0; i < values.size(); i++) if (truthy(codes.get(i))) byMaterial.put(key(codes.get(i)), values.get(i));
        double totalProcess = 0;
        for (JsonNode l : mustList(field(sheet, "processLines"))) {
            noNull(l);
            Object pc = get(l, "currency");
            Object pCcy = (!nullish(pc) && !isEmptyStr(pc)) ? pc : "INR";
            double pFx = strictEq(pCcy, "INR") ? 1 : lineFxRate(sheet, pCcy, fxDateSrc, r);
            totalProcess = totalProcess + lineValue(l) * pFx;
        }
        double exWorks = totalRM + totalProcess;
        double totalOther = 0;
        ArrayNode otherResolved = F.arrayNode();
        for (JsonNode l : mustList(field(sheet, "otherLines"))) {
            noNull(l);
            double base = costLineBase(l, byMaterial, exWorks);
            double amt = strictEq(get(l, "mode"), "pct") ? base * (lineValue(l) / 100) : lineValue(l);
            totalOther += amt;
            otherResolved.add(resolved(l, amt));
        }
        double cifSource = exWorks + totalOther;
        double cif = cifSource;
        double landedTotal = 0;
        ArrayNode landedResolved = F.arrayNode();
        for (JsonNode l : mustList(field(sheet, "landedLines"))) {
            noNull(l);
            double amt = strictEq(get(l, "mode"), "pct") ? cif * (lineValue(l) / 100) : lineValue(l);
            landedTotal += amt;
            landedResolved.add(resolved(l, amt));
        }
        double disc = RmImpactEngine.discPrem(sheet);
        double finalCost = cif + landedTotal + disc;
        ObjectNode o = F.objectNode();
        o.set("totalRM", n(totalRM)); o.set("totalProcess", n(totalProcess)); o.set("exWorksCost", n(exWorks));
        o.set("totalOther", n(totalOther)); o.set("otherResolved", otherResolved); o.set("cifSource", n(cifSource));
        o.putNull("fxRate"); o.set("cifInrPerUnit", n(cif)); o.set("cifInrPerKg", n(cif));
        o.set("landedResolved", landedResolved); o.set("landedTotal", n(landedTotal));
        o.set("discPremAmount", n(disc)); o.set("finalCost", n(finalCost));
        o.put("multiCurrency", true); o.set("rmLineValues", rmLineValues);
        return o;
    }

    /** rmtPmComputeRange(series, start, end) for a series the page sends: [{date, value}] */
    static JsonNode range(JsonNode series, JsonNode start, JsonNode end) {
        List<Object[]> s = new ArrayList<>();
        for (JsonNode p : mustList(series)) {
            noNull(p);
            s.add(new Object[]{get(p, "date"), get(p, "value")});
        }
        Double v = RmImpactEngine.computeRange(s, start == null ? UNDEF : JsV.of(start), end == null ? UNDEF : JsV.of(end));
        return v == null ? F.nullNode() : n(v);
    }
}
