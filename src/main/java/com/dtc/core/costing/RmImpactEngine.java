package com.dtc.core.costing;

import com.dtc.core.Js;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static com.dtc.core.costing.JsV.UNDEF;
import static com.dtc.core.costing.JsV.get;
import static com.dtc.core.costing.JsV.isEmptyStr;
import static com.dtc.core.costing.JsV.nullish;
import static com.dtc.core.costing.JsV.num;
import static com.dtc.core.costing.JsV.or;
import static com.dtc.core.costing.JsV.pf;
import static com.dtc.core.costing.JsV.str;
import static com.dtc.core.costing.JsV.strictEq;
import static com.dtc.core.costing.JsV.truthy;

/**
 * STAGE 8 -- the raw-material price move split, the same rules as "7. RM Base
 * Rate (Live / Current)", the RM price approval certificate and "8. Product
 * Report" (rmtWaterfallStep, rmtGroupedWaterfallStep, rmtRmTimeline,
 * rmtProductBridgeBetween ...):
 *
 *   Each RM code's approved price revisions form a timeline. Between two
 *   revisions the move of the landed price is split, one change at a time:
 *     Commodity = the new RM rate on the old sheet (Direct / negotiated lines:
 *                 the typed delta, forex included)
 *     Forex     = the new exchange rate
 *     Sourcing  = the new taxes / duties / landed costs / discount-premium
 *     Design    = the rest (material, process ...), so the four add up to
 *                 the real old -> new move.
 *   Import Group sheets are walked group by group the same way.
 *   The Product Report adds these up over a product's BOM (SOB x model mix x
 *   quantity) between two months.
 */
final class RmImpactEngine {
    private RmImpactEngine() {}

    private static final JsonNodeFactory F = JsonNodeFactory.instance;

    static class Fail extends RuntimeException {
        Fail(String m) { super(m, null, false, false); }
    }

    // ===================================================================
    // JavaScript helpers
    // ===================================================================

    /** toNum(v): parseFloat, NaN -> 0 */
    static double toNum(Object v) {
        double d = pf(v);
        return Double.isNaN(d) ? 0 : d;
    }

    /** (v || []) used with forEach / reduce / map */
    private static ArrayNode list(JsonNode v) {
        if (v == null || !truthy(JsV.of(v))) return F.arrayNode();
        if (v instanceof ArrayNode a) return a;
        throw new Fail("not a list");
    }

    private static JsonNode field(JsonNode o, String k) {
        return (o != null && o.isObject()) ? o.get(k) : null;
    }

    private static void noNull(JsonNode x) {
        if (x == null || x.isNull()) throw new Fail("blank line");
    }

    /** a value's .length is truthy */
    private static boolean hasLength(JsonNode v) {
        if (v == null || !truthy(JsV.of(v))) return false;
        if (v.isArray()) return v.size() > 0;
        if (v.isTextual()) return !v.textValue().isEmpty();
        if (v.isObject()) return truthy(get(v, "length"));
        return false;
    }

    /** a < b, JavaScript's relational comparison */
    static boolean less(Object a, Object b) {
        if (a instanceof String x && b instanceof String y) return x.compareTo(y) < 0;
        double p = num(a), q = num(b);
        return p < q;
    }

    /** a >= b, JavaScript's relational comparison (NaN never) */
    static boolean ge(Object a, Object b) {
        if (a instanceof String x && b instanceof String y) return x.compareTo(y) >= 0;
        double p = num(a), q = num(b);
        return p >= q;
    }

    /** a > b */
    static boolean gt(Object a, Object b) {
        return less(b, a);
    }

    /** the comparator result as Array.prototype.sort sees it (NaN counts as 0) */
    private static int sign(double d) {
        return Double.isNaN(d) || d == 0 ? 0 : (d < 0 ? -1 : 1);
    }

    /** String(x) as an object key */
    private static String key(Object v) {
        return str(v);
    }

    // ===================================================================
    // Reference data views
    // ===================================================================

    /** One costing day's data: costings, price revisions, approvals, forex history, materials. */
    static final class Data {
        final ArrayNode costings, revisions, approvals;
        final JsonNode fx;
        final RefData ref;
        List<JsonNode> materials;

        Data(RefData ref) {
            this.ref = ref;
            this.costings = loadList(ref.raw("rmt_master_costings"));
            this.revisions = loadList(ref.raw("rmt_price_revisions"));
            this.approvals = loadList(ref.raw("rmt_price_approvals"));
            this.fx = ref.raw("rmt_forex_history");
        }

        /** loadJSON(key, null) || [] */
        private static ArrayNode loadList(JsonNode v) {
            if (v == null || !truthy(JsV.of(v))) return F.arrayNode();
            if (v instanceof ArrayNode a) return a;
            throw new Fail("not a list");
        }
    }

    // ===================================================================
    // Sheet arithmetic -- rmtWaterfallCompute, rmtGroupedWaterfallCompute
    // ===================================================================

    private static final Pattern PER_KG = Pattern.compile("(^|/)[\\s\\u00a0\\ufeff]*kgs?[\\s\\u00a0\\ufeff]*$", Pattern.CASE_INSENSITIVE);
    private static final Pattern INR_START = Pattern.compile("^inr(?![A-Za-z0-9_])", Pattern.CASE_INSENSITIVE);

    /** rmtEffectiveLineRate(l) */
    static double lineRate(JsonNode l) {
        double base = toNum(l == null ? UNDEF : get(l, "rate"));
        if (l == null || l.isNull() || !strictEq(get(l, "pricingMode"), "direct")) return base;
        return base + toNum(get(l, "directDelta"));
    }

    /** rmtNormalizeRateToPerKg(rate, unit, unitFactor) */
    static double perKg(Object rate, Object unit, Object unitFactor) {
        String u = str(or(unit, "")).toLowerCase(Locale.ROOT);
        if (u.contains("kg")) return toNum(rate);
        double f = toNum(unitFactor);
        return toNum(rate) / ((f == 0) ? 1 : f);
    }

    /** rmtIsPerKgUnit(unit) */
    static boolean perKgUnit(Object unit) {
        return PER_KG.matcher(Js.trim(str(or(unit, "")))).find();
    }

    /** rmtIsInrUnit(unit) */
    static boolean inrUnit(Object unit) {
        String u = str(or(unit, ""));
        return u.contains("₹") || INR_START.matcher(Js.trim(u)).find();
    }

    /** rmtEffectiveLineUnitFactor(l, sheet) -- a raw value (the sheet's own factor is not converted) */
    static Object lineUnitFactor(JsonNode l, JsonNode sheet) {
        if (l != null && truthy(JsV.of(l)) && PER_KG.matcher(Js.trim(str(or(get(l, "unit"), "")))).find()) return 1.0;
        Object uf = get(l, "unitFactor");
        return (!nullish(uf) && !isEmptyStr(uf)) ? (Object) toNum(uf) : get(sheet, "unitFactor");
    }

    /** rmtDiscPremAmount(container) */
    static double discPrem(JsonNode c) {
        double val = toNum(get(c, "discPremValue"));
        if (val == 0 || c == null || !truthy(JsV.of(c)) || !truthy(get(c, "discPremKind"))) return 0;
        return strictEq(get(c, "discPremKind"), "discount") ? -val : val;
    }

    private static double lineValue(JsonNode l) {
        return toNum(get(l, "value"));
    }

    /** rmtWaterfallCompute(sheet, trackedLineNo, rmPriceOverride, fxOverride): the landed INR/kg of a flat sheet */
    static double compute(JsonNode sheet, Object tracked, Object rmPriceOverride, Object fxOverride) {
        Object fxRate = (!nullish(fxOverride) && !Double.isNaN(num(fxOverride))) ? fxOverride : (Object) 1.0;
        double totalRM = 0;
        for (JsonNode l : list(field(sheet, "rmLines"))) {
            noNull(l);
            boolean isTracked = !nullish(tracked) && toNum(get(l, "lineNo")) == toNum(tracked);
            Object rawRate = (isTracked && !nullish(rmPriceOverride)) ? rmPriceOverride : (Object) lineRate(l);
            double pk = perKg(rawRate, get(l, "unit"), lineUnitFactor(l, sheet));
            if (inrUnit(get(l, "unit")) && truthy(fxRate)) pk = pk / num(fxRate);
            totalRM = totalRM + toNum(get(l, "usageRatio")) * pk;
        }
        double totalProcess = 0;
        for (JsonNode l : list(field(sheet, "processLines"))) { noNull(l); totalProcess = totalProcess + lineValue(l); }
        double exWorks = totalRM + totalProcess;
        double totalOther = 0;
        for (JsonNode l : list(field(sheet, "otherLines"))) {
            noNull(l);
            totalOther += strictEq(get(l, "mode"), "pct") ? exWorks * (lineValue(l) / 100) : lineValue(l);
        }
        double cifSource = exWorks + totalOther;
        double cif = cifSource * num(fxRate);
        double landed = 0;
        for (JsonNode l : list(field(sheet, "landedLines"))) {
            noNull(l);
            landed += strictEq(get(l, "mode"), "pct") ? cif * (lineValue(l) / 100) : lineValue(l);
        }
        return cif + landed + discPrem(sheet);
    }

    /** rmtGroupedWaterfallGroupKey(g, gi) -- the raw value (an id) or "idx" + gi */
    static Object groupKey(JsonNode g, int gi) {
        Object id = get(g, "id");
        return (g != null && truthy(JsV.of(g)) && !nullish(id) && !isEmptyStr(id)) ? id : "idx" + gi;
    }

    /** rmtGroupedWaterfallCompute(sheet, fxFrozen, rateOverrides, fxOverrides): the landed INR/kg of an Import Group sheet */
    static double computeGrouped(JsonNode sheet, Map<String, Double> fxFrozen, Map<String, Double> rateOv, Map<String, Object> fxOv) {
        double totalImportLanded = 0;
        ArrayNode groups = list(field(sheet, "importGroups"));
        for (int gi = 0; gi < groups.size(); gi++) {
            JsonNode g = groups.get(gi);
            String gKey = key(groupKey(g, gi));
            noNull(g);
            Object guf = get(g, "unitFactor");
            Object groupUnitFactor = (!nullish(guf) && !isEmptyStr(guf)) ? (Object) toNum(guf) : or(get(sheet, "unitFactor"), 1000.0);
            Map<String, Double> byMaterial = new HashMap<>();
            double totalRM = 0;
            for (JsonNode l : list(field(g, "rmLines"))) {
                noNull(l);
                String lKey = "group:" + gKey + ":" + key(get(l, "lineNo"));
                double rate = rateOv.containsKey(lKey) ? rateOv.get(lKey) : lineRate(l);
                double pk = perKg(rate, get(l, "unit"), groupUnitFactor);
                double val = toNum(get(l, "usageRatio")) * pk;
                Object mc = get(l, "materialCode");
                if (truthy(mc)) {
                    Double prev = byMaterial.get(key(mc));
                    byMaterial.put(key(mc), ((prev == null || prev == 0 || prev.isNaN()) ? 0 : prev) + val);
                }
                totalRM = totalRM + val;
            }
            double totalProcess = 0;
            for (JsonNode l : list(field(g, "processLines"))) { noNull(l); totalProcess = totalProcess + lineValue(l); }
            double exWorks = totalRM + totalProcess;
            double totalOther = 0;
            for (JsonNode l : list(field(g, "otherLines"))) {
                noNull(l);
                // rmtCostLineBase(l, rmByMaterial, exWorksCost)
                Object at = get(l, "appliesTo");
                double base = exWorks;
                if (truthy(at)) {
                    Double hit = byMaterial.get(key(at));
                    if (hit != null) base = hit;
                }
                totalOther += strictEq(get(l, "mode"), "pct") ? base * (lineValue(l) / 100) : lineValue(l);
            }
            double preDuty = exWorks + totalOther;
            Object ccy = or(get(g, "currency"), "INR");
            double fxRate = strictEq(ccy, "INR") ? 1
                    : (fxOv.containsKey(gKey) ? num(fxOv.get(gKey)) : (fxFrozen.containsKey(gKey) ? fxFrozen.get(gKey) : 1));
            double cifInr = preDuty * fxRate;
            double landed = 0;
            for (JsonNode l : list(field(g, "landedLines"))) {
                noNull(l);
                landed += strictEq(get(l, "mode"), "pct") ? cifInr * (lineValue(l) / 100) : lineValue(l);
            }
            double landedInr = cifInr + landed + discPrem(g);
            Object ur = get(g, "usageRatio");
            double usage = (!nullish(ur) && !isEmptyStr(ur)) ? toNum(ur) : 1;
            totalImportLanded += usage * landedInr;
        }
        double totalLocal = 0;
        for (JsonNode l : list(field(sheet, "rmLines"))) {
            noNull(l);
            String lKey = "local:" + key(get(l, "lineNo"));
            double rate = rateOv.containsKey(lKey) ? rateOv.get(lKey) : lineRate(l);
            double pk = perKg(rate, get(l, "unit"), lineUnitFactor(l, sheet));
            totalLocal = totalLocal + toNum(get(l, "usageRatio")) * pk;
        }
        double totalRM = totalImportLanded + totalLocal;
        double totalProcess = 0;
        for (JsonNode l : list(field(sheet, "processLines"))) { noNull(l); totalProcess = totalProcess + lineValue(l); }
        double exWorks = totalRM + totalProcess;
        double totalOther = 0;
        for (JsonNode l : list(field(sheet, "otherLines"))) {
            noNull(l);
            totalOther += strictEq(get(l, "mode"), "pct") ? exWorks * (lineValue(l) / 100) : lineValue(l);
        }
        double cif = exWorks + totalOther;
        double landed = 0;
        for (JsonNode l : list(field(sheet, "landedLines"))) {
            noNull(l);
            landed += strictEq(get(l, "mode"), "pct") ? cif * (lineValue(l) / 100) : lineValue(l);
        }
        return cif + landed + discPrem(sheet);
    }

    /** rmtGroupedWaterfallFxFrozenMap(sheet): each group's FX rate as locked in at approval */
    static Map<String, Double> fxFrozen(JsonNode sheet) {
        Map<String, Double> map = new HashMap<>();
        ArrayNode groups = list(field(sheet, "importGroups"));
        JsonNode results = field(sheet, "groupResults");
        for (int gi = 0; gi < groups.size(); gi++) {
            String gKey = key(groupKey(groups.get(gi), gi));
            JsonNode gr = at(results, gi);
            if (gr != null && truthy(JsV.of(gr)) && !nullish(get(gr, "fxRate"))) map.put(gKey, toNum(get(gr, "fxRate")));
        }
        return map;
    }

    /** (v || [])[i] */
    private static JsonNode at(JsonNode v, int i) {
        if (v == null || !truthy(JsV.of(v))) return null;
        if (v.isArray()) return i < v.size() ? v.get(i) : null;
        if (v.isObject()) return v.get(String.valueOf(i));
        if (v.isTextual()) return i < v.textValue().length() ? F.textNode(String.valueOf(v.textValue().charAt(i))) : null;
        return null;
    }

    /** (oldLines || []).some(ol => String(ol.lineNo) === String(l.lineNo)) -- l is read only when there is an old line */
    private static boolean sameLineNo(JsonNode lines, JsonNode l) {
        for (JsonNode ol : list(lines)) {
            noNull(ol);
            noNull(l);
            if (str(get(ol, "lineNo")).equals(str(get(l, "lineNo")))) return true;
        }
        return false;
    }

    /** rmtGroupedWaterfallStep(sheetOld, sheetNew) */
    static double[] groupedStep(JsonNode sheetOld, JsonNode sheetNew) {
        Map<String, Double> fxOld = fxFrozen(sheetOld), fxNew = fxFrozen(sheetNew);
        Map<String, Double> rateOv = new HashMap<>();
        Map<String, Object> fxOv = new HashMap<>();
        for (JsonNode l : list(field(sheetNew, "rmLines"))) {
            if (sameLineNo(field(sheetOld, "rmLines"), l)) rateOv.put("local:" + key(get(l, "lineNo")), lineRate(l));
        }
        ArrayNode oldGroups = list(field(sheetOld, "importGroups"));
        List<Object> oldKeys = new ArrayList<>();
        for (int i = 0; i < oldGroups.size(); i++) oldKeys.add(groupKey(oldGroups.get(i), i));
        ArrayNode newGroups = list(field(sheetNew, "importGroups"));
        for (int gi = 0; gi < newGroups.size(); gi++) {
            JsonNode g = newGroups.get(gi);
            Object gk = groupKey(g, gi);
            int oldIdx = indexOf(oldKeys, gk);
            if (oldIdx == -1) continue;                       // group added in NEW -> Design only
            noNull(g);
            JsonNode og = oldGroups.get(oldIdx);
            for (JsonNode l : list(field(g, "rmLines"))) {
                noNull(og);
                if (sameLineNo(field(og, "rmLines"), l)) rateOv.put("group:" + key(gk) + ":" + key(get(l, "lineNo")), lineRate(l));
            }
            if (!strictEq(or(get(g, "currency"), "INR"), "INR") && fxNew.containsKey(key(gk))) fxOv.put(key(gk), fxNew.get(key(gk)));
        }
        double v0 = computeGrouped(sheetOld, fxOld, Map.of(), Map.of());
        double vCommodity = computeGrouped(sheetOld, fxOld, rateOv, Map.of());
        double commodity = vCommodity - v0;
        double afterPrice = computeGrouped(sheetOld, fxOld, rateOv, fxOv);
        double forex = afterPrice - vCommodity;
        ArrayNode hybridGroups = F.arrayNode();
        for (int ogi = 0; ogi < oldGroups.size(); ogi++) {
            JsonNode og = oldGroups.get(ogi);
            Object gk = groupKey(og, ogi);
            int ngi = -1;
            for (int k = 0; k < newGroups.size(); k++) if (strictEq(groupKey(newGroups.get(k), k), gk)) { ngi = k; break; }
            if (ngi == -1) { hybridGroups.add(og == null ? F.nullNode() : og); continue; }
            noNull(og);
            JsonNode ng = newGroups.get(ngi);
            noNull(ng);
            ObjectNode h = F.objectNode();
            copy(h, "id", og); copy(h, "currency", og); copy(h, "unitFactor", og); copy(h, "usageRatio", og);
            copy(h, "rmLines", og); copy(h, "processLines", og);
            copy(h, "otherLines", ng); copy(h, "landedLines", ng);
            copy(h, "discPremKind", ng); copy(h, "discPremValue", ng);
            hybridGroups.add(h);
        }
        ObjectNode hybrid = F.objectNode();
        copy(hybrid, "rmLines", sheetOld); copy(hybrid, "processLines", sheetOld);
        copy(hybrid, "otherLines", sheetNew); copy(hybrid, "landedLines", sheetNew);
        copy(hybrid, "discPremKind", sheetNew); copy(hybrid, "discPremValue", sheetNew);
        copy(hybrid, "unitFactor", sheetOld);
        hybrid.set("importGroups", hybridGroups);
        double afterSourcing = computeGrouped(hybrid, fxOld, rateOv, fxOv);
        double sourcing = afterSourcing - afterPrice;
        double vFinal = computeGrouped(sheetNew, fxNew, Map.of(), Map.of());
        double design = vFinal - afterSourcing;
        return new double[]{commodity, forex, sourcing, design};
    }

    private static int indexOf(List<Object> keys, Object k) {
        for (int i = 0; i < keys.size(); i++) if (strictEq(keys.get(i), k)) return i;
        return -1;
    }

    /** to[k] = from[k] (left out when from has no such field) */
    private static void copy(ObjectNode to, String k, JsonNode from) {
        JsonNode v = field(from, k);
        if (v != null) to.set(k, v);
    }

    // ===================================================================
    // The timeline of approved price revisions
    // ===================================================================

    /** One approved price revision on an RM code's timeline. */
    record Entry(String month, Object date, Object costRevId, JsonNode costRevSheet, Object lineNo, Object pricingMode,
                 Double rmPrice, double fxRate, Object priceRevId) {}

    /** rmtBuildTimelineIndexes() -- or the plain lookups (strict = without the indexes, comparing values as they are) */
    static final class Index {
        final Data d;
        final boolean strict;
        final Map<String, List<JsonNode>> costingsByRmCode = new HashMap<>();
        final Map<String, List<JsonNode>> revisionsByMasterRevId = new HashMap<>();
        final Map<String, Set<String>> approvedIdsByRmCode = new HashMap<>();
        final Map<String, JsonNode> approvalsByPriceRevId = new HashMap<>();

        Index(Data d, boolean strict) {
            this.d = d;
            this.strict = strict;
            if (strict) return;
            for (JsonNode m : d.costings) {
                noNull(m);
                costingsByRmCode.computeIfAbsent(key(get(m, "rmCode")), k -> new ArrayList<>()).add(m);
            }
            costingsByRmCode.values().forEach(l -> ImpactEngine.jsSort(l, (a, b) -> sign(num(get(a, "revisionNumber")) - num(get(b, "revisionNumber")))));
            for (JsonNode p : d.revisions) {
                noNull(p);
                revisionsByMasterRevId.computeIfAbsent(key(get(p, "masterRevId")), k -> new ArrayList<>()).add(p);
            }
            revisionsByMasterRevId.values().forEach(l -> ImpactEngine.jsSort(l, (a, b) -> sign(num(get(a, "priceRevisionNumber")) - num(get(b, "priceRevisionNumber")))));
            for (JsonNode a : d.approvals) {
                noNull(a);
                if (strictEq(get(a, "status"), "Approved") && truthy(get(a, "priceRevisionId"))) {
                    approvedIdsByRmCode.computeIfAbsent(key(get(a, "rmCode")), k -> new HashSet<>()).add(key(get(a, "priceRevisionId")));
                }
            }
            for (JsonNode a : d.approvals) {
                Object pid = get(a, "priceRevisionId");
                if (truthy(pid) && !approvalsByPriceRevId.containsKey(key(pid)) && strictEq(get(a, "status"), "Approved") && snapHasLines(a)) {
                    approvalsByPriceRevId.put(key(pid), a);
                }
            }
        }

        private static boolean snapHasLines(JsonNode a) {
            JsonNode s = field(a, "breakdownSnapshot");
            return s != null && truthy(JsV.of(s)) && truthy(get(s, "rmLines"));
        }

        List<JsonNode> costings(Object rmCode) {
            if (!strict) return costingsByRmCode.getOrDefault(key(rmCode), List.of());
            List<JsonNode> out = new ArrayList<>();
            for (JsonNode m : d.costings) { noNull(m); if (strictEq(get(m, "rmCode"), rmCode)) out.add(m); }
            ImpactEngine.jsSort(out, (a, b) -> sign(num(get(a, "revisionNumber")) - num(get(b, "revisionNumber"))));
            return out;
        }

        Set<String> approvedIds(Object rmCode) {
            if (!strict) return approvedIdsByRmCode.getOrDefault(key(rmCode), Set.of());
            Set<String> out = new HashSet<>();
            for (JsonNode a : d.approvals) {
                noNull(a);
                if (strictEq(get(a, "rmCode"), rmCode) && strictEq(get(a, "status"), "Approved") && truthy(get(a, "priceRevisionId"))) {
                    out.add(key(get(a, "priceRevisionId")));
                }
            }
            return out;
        }

        List<JsonNode> revisions(JsonNode rev) {
            if (!strict) return revisionsByMasterRevId.getOrDefault(key(get(rev, "id")), List.of());
            List<JsonNode> out = new ArrayList<>();
            for (JsonNode p : d.revisions) { noNull(p); if (strictEq(get(p, "masterRevId"), get(rev, "id"))) out.add(p); }
            ImpactEngine.jsSort(out, (a, b) -> sign(num(get(a, "priceRevisionNumber")) - num(get(b, "priceRevisionNumber"))));
            return out;
        }

        /** the approval a frozen sheet is read from (rmtFrozenSheetForEntry) */
        JsonNode approvalFor(Object priceRevId) {
            if (!strict) return approvalsByPriceRevId.get(key(priceRevId));
            for (JsonNode a : d.approvals) {
                noNull(a);
                if (strictEq(get(a, "priceRevisionId"), priceRevId) && strictEq(get(a, "status"), "Approved") && snapHasLines(a)) return a;
            }
            return null;
        }
    }

    /** rmtPmFxSeries(pair) -> [date, value] by month, from the forex history */
    static List<Object[]> fxSeries(Object pair, Data d) {
        List<Object[]> out = new ArrayList<>();
        if (strictEq(pair, "INR")) { out.add(new Object[]{"2000-01-01", 1.0}); return out; }
        JsonNode fx = d.fx;
        if (fx == null || fx.isNull()) throw new Fail("no forex history");
        JsonNode row = null;
        JsonNode rowsN = field(fx, "rows");
        if (!(rowsN instanceof ArrayNode)) throw new Fail("forex history has no rows list");
        for (JsonNode r : rowsN) {
            noNull(r);
            if (strictEq(get(r, "pair"), pair)) { row = r; break; }
        }
        if (row == null) return out;
        JsonNode labelsN = field(fx, "monthLabels");
        if (!(labelsN instanceof ArrayNode labels)) throw new Fail("forex history has no month list");
        JsonNode values = field(row, "values");
        if (labels.size() > 0 && (values == null || values.isNull())) throw new Fail("forex row has no values");
        for (int i = 0; i < labels.size(); i++) {
            JsonNode v = at(values, i);
            if (v == null || v.isNull()) continue;
            Object ml = JsV.of(labels.get(i));
            if (!(ml instanceof String s)) throw new Fail("month label is not text");
            String[] parts = s.split("-", -1);
            int mi = List.of("Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec").indexOf(parts[0]);
            String y = parts.length > 1 ? parts[1] : "undefined";
            String mm = String.valueOf(mi + 1);
            if (mm.length() < 2) mm = "0" + mm;
            out.add(new Object[]{y + "-" + mm + "-01", JsV.of(v)});
        }
        ImpactEngine.jsSort(out, (a, b) -> less(a[0], b[0]) ? -1 : 1);
        return out;
    }

    private static final Pattern ISO_DAY = Pattern.compile("(\\d{4})-(\\d{2})-(\\d{2})");

    /** new Date(s + "T00:00:00"), or null when the browser reads it as no date */
    static LocalDate day(Object s) {
        Matcher m = ISO_DAY.matcher(str(s));
        if (!m.matches()) return null;
        int y = Integer.parseInt(m.group(1)), mo = Integer.parseInt(m.group(2)), dd = Integer.parseInt(m.group(3));
        if (mo < 1 || mo > 12 || dd < 1 || dd > 31) return null;
        return LocalDate.of(y, mo, 1).plusDays(dd - 1);
    }

    /** rmtPmDstr(d) */
    private static String dstr(LocalDate d) {
        if (d == null) return "NaN-NaN-NaN";
        return d.getYear() + "-" + String.format(Locale.ROOT, "%02d", d.getMonthValue()) + "-" + String.format(Locale.ROOT, "%02d", d.getDayOfMonth());
    }

    /** rmtPmComputeRange(series, start, end): the day-weighted average over the window */
    static Double computeRange(List<Object[]> series, Object start, Object end) {
        if (series.isEmpty() || !truthy(start) || !truthy(end) || less(end, start)) return null;
        double acc = 0, covered = 0;
        for (int i = 0; i < series.size(); i++) {
            Object segStart = series.get(i)[0];
            Object segEnd = i + 1 < series.size() ? dstr(minusDay(day(series.get(i + 1)[0]))) : "2099-12-31";
            Object ovStart = gt(segStart, start) ? segStart : start;
            Object ovEnd = less(segEnd, end) ? segEnd : end;
            if (ge(ovEnd, ovStart)) {
                LocalDate a = day(ovStart), b = day(ovEnd);
                double days = (a == null || b == null) ? Double.NaN : (double) (b.toEpochDay() - a.toEpochDay()) + 1;
                acc += days * num(series.get(i)[1]);
                covered += days;
            }
        }
        if (covered == 0) return null;
        return acc / covered;
    }

    private static LocalDate minusDay(LocalDate d) {
        return d == null ? null : d.minusDays(1);
    }

    /** rmtBuildTimelineEntry(rev, p), or null */
    static Entry entry(JsonNode rev, JsonNode p, Data d) {
        JsonNode pmLines = field(rev, "pmLines");
        JsonNode pm = truthyNode(pmLines) ? at(pmLines, 0) : null;
        Object lineNo;
        if (truthyNode(pm)) lineNo = get(pm, "lineNo");
        else {
            JsonNode rl = field(rev, "rmLines");
            JsonNode r0 = truthyNode(rl) ? at(rl, 0) : null;
            lineNo = truthyNode(r0) ? get(r0, "lineNo") : null;
        }
        JsonNode rl0 = null;
        if (!nullish(lineNo)) {
            for (JsonNode l : list(field(rev, "rmLines"))) {
                noNull(l);
                if (toNum(get(l, "lineNo")) == toNum(lineNo)) { rl0 = l; break; }
            }
        }
        boolean grouped = hasLength(field(rev, "importGroups"));
        Object rmPrice = get(p, "rmPrice");
        if (nullish(rmPrice) && !grouped) return null;
        Object dateV = or(get(p, "effectiveDate"), get(p, "startDate"));
        String all = str(or(dateV, ""));
        String month = all.length() > 7 ? jsSlice7(all) : all;
        if (month.isEmpty()) return null;
        double fxRate;
        Object ccy = get(rev, "currency");
        if (strictEq(ccy, "INR") || !truthy(ccy)) fxRate = 1;
        else if (!nullish(get(p, "forexRate"))) fxRate = toNum(get(p, "forexRate"));
        else {
            Double byRange = computeRange(fxSeries(ccy, d), get(p, "startDate"), get(p, "endDate"));
            fxRate = byRange != null ? byRange : 1;
        }
        return new Entry(month, dateV, get(rev, "id"), rev, lineNo,
                rl0 != null ? get(rl0, "pricingMode") : "priceMaster",
                nullish(rmPrice) ? null : toNum(rmPrice), fxRate, get(p, "id"));
    }

    /** String.prototype.slice(0, 7) on UTF-16 text */
    private static String jsSlice7(String s) {
        return s.substring(0, 7);
    }

    private static boolean truthyNode(JsonNode n) {
        return n != null && truthy(JsV.of(n));
    }

    /** rmtRmTimeline(rmCode, idx): the RM code's approved price revisions, oldest first */
    static List<Entry> timeline(Object rmCode, Index idx) {
        List<JsonNode> revs = idx.costings(rmCode);
        List<Entry> entries = new ArrayList<>();
        if (revs.isEmpty()) return entries;
        Set<String> approved = idx.approvedIds(rmCode);
        for (JsonNode rev : revs) {
            for (JsonNode p : idx.revisions(rev)) {
                if (!approved.contains(key(get(p, "id")))) continue;
                Entry e = entry(rev, p, idx.d);
                if (e != null) entries.add(e);
            }
        }
        ImpactEngine.jsSort(entries, (a, b) -> less(a.date(), b.date()) ? -1 : (less(b.date(), a.date()) ? 1 : 0));
        return entries;
    }

    /** rmtFrozenSheetForEntry(e, idx): the sheet as frozen on the approval, or the cost revision itself */
    static JsonNode frozen(Entry e, Index idx) {
        JsonNode appr = idx.approvalFor(e.priceRevId());
        if (appr == null) return e.costRevSheet();
        JsonNode snap = field(appr, "breakdownSnapshot");
        ObjectNode s = F.objectNode();
        for (String k : new String[]{"rmLines", "processLines", "otherLines", "landedLines", "pmLines", "importGroups",
                "groupResults", "unitFactor", "currency"}) copy(s, k, snap);
        for (String k : new String[]{"discPremKind", "discPremValue"}) {
            JsonNode v = field(snap, k);
            if (v != null) s.set(k, v); else copy(s, k, appr);
        }
        JsonNode fx = field(snap, "fxRate");
        if (fx != null && !fx.isNull()) s.put("fxRate", toNum(JsV.of(fx)));
        return s;
    }

    /** rmtWaterfallStep(a, b, idx): commodity, forex, sourcing, design */
    static double[] step(Entry a, Entry b, Index idx) {
        JsonNode sheetOld = frozen(a, idx), sheetNew = frozen(b, idx);
        if (hasLength(field(sheetOld, "importGroups")) || hasLength(field(sheetNew, "importGroups"))) return groupedStep(sheetOld, sheetNew);
        JsonNode lineOld = null;
        for (JsonNode l : list(field(sheetOld, "rmLines"))) {
            noNull(l);
            if (toNum(get(l, "lineNo")) == toNum(a.lineNo())) { lineOld = l; break; }
        }
        Object pricingMode = lineOld != null ? get(lineOld, "pricingMode") : a.pricingMode();
        Object fo = get(sheetOld, "fxRate"), fn = get(sheetNew, "fxRate");
        Object fxOld = !nullish(fo) ? fo : (Object) a.fxRate();
        Object fxNew = !nullish(fn) ? fn : (Object) b.fxRate();
        Object bPrice = b.rmPrice() == null ? null : (Object) b.rmPrice();
        double v0 = compute(sheetOld, a.lineNo(), a.rmPrice() == null ? null : (Object) a.rmPrice(), fxOld);
        double commodity = 0, forex = 0, sourcing = 0, design = 0;
        double afterPrice;
        if (strictEq(pricingMode, "direct")) {
            afterPrice = compute(sheetOld, a.lineNo(), bPrice, fxNew);
            commodity += afterPrice - v0;
        } else {
            double vCommodity = compute(sheetOld, a.lineNo(), bPrice, fxOld);
            commodity += vCommodity - v0;
            afterPrice = compute(sheetOld, a.lineNo(), bPrice, fxNew);
            forex += afterPrice - vCommodity;
        }
        ObjectNode hybrid = F.objectNode();
        copy(hybrid, "rmLines", sheetOld); copy(hybrid, "processLines", sheetOld);
        copy(hybrid, "otherLines", sheetNew); copy(hybrid, "landedLines", sheetNew);
        copy(hybrid, "discPremKind", sheetNew); copy(hybrid, "discPremValue", sheetNew);
        copy(hybrid, "unitFactor", sheetOld);
        double afterSourcing = compute(hybrid, a.lineNo(), bPrice, fxNew);
        sourcing += afterSourcing - afterPrice;
        double vFinal = compute(sheetNew, b.lineNo(), bPrice, fxNew);
        design += vFinal - afterSourcing;
        return new double[]{commodity, forex, sourcing, design};
    }

    static ObjectNode heads(double[] s) {
        ObjectNode o = F.objectNode();
        o.put("commodity", s[0]); o.put("forex", s[1]); o.put("sourcing", s[2]); o.put("design", s[3]);
        return o;
    }

    // ===================================================================
    // "7. RM Base Rate (Live / Current)" and the approval certificate
    // ===================================================================

    /** rmtLatestWaterfall(rmCode): the split of the latest approved move, or null */
    static JsonNode latest(Object rmCode, Data d) {
        Index plain = new Index(d, true);
        List<Entry> tl = timeline(rmCode, plain);
        if (tl.size() < 2) return F.nullNode();
        return heads(step(tl.get(tl.size() - 2), tl.get(tl.size() - 1), plain));
    }

    /** rmtWaterfallForPriceRevId(rmCode, id) for every approved price revision after the first: id -> split */
    static ObjectNode history(Object rmCode, Data d) {
        Index plain = new Index(d, true);
        List<Entry> tl = timeline(rmCode, plain);
        ObjectNode out = F.objectNode();
        for (int i = 1; i < tl.size(); i++) {
            String id = str(tl.get(i).priceRevId());
            boolean first = true;   // findIndex: the first entry carrying this id
            for (int j = 0; j < i; j++) if (strictEq(tl.get(j).priceRevId(), tl.get(i).priceRevId())) { first = false; break; }
            if (first && !out.has(id)) out.set(id, heads(step(tl.get(i - 1), tl.get(i), plain)));
        }
        return out;
    }

    /** rmtWaterfallForApproval(a) for approval records the page sends */
    static ArrayNode forRecords(RefData ref, ArrayNode records) {
        Data d = new Data(ref);
        ArrayNode out = F.arrayNode();
        for (JsonNode a : records) {
            ObjectNode r = out.addObject();
            try {
                r.set("result", forApproval(a, d));
            } catch (RuntimeException e) {
                r.putNull("result");
                r.put("error", "the price move cannot be split for this approval");
            }
        }
        return out;
    }

    /** rmtWaterfallForApproval(a) */
    static ObjectNode forApproval(JsonNode a, Data d) {
        ObjectNode out = F.objectNode();
        if (!truthyNode(a) || !truthy(get(a, "rmCode")) || !truthy(get(a, "priceRevisionId"))) {
            out.put("supported", false); out.put("reason", "no-price-revision"); return out;
        }
        Index plain = new Index(d, true);
        List<Entry> tl = timeline(get(a, "rmCode"), plain);
        if (tl.isEmpty()) {
            out.put("supported", false);
            out.put("reason", plain.costings(get(a, "rmCode")).isEmpty() ? "no-cost-revision" : "no-approved-price-revision");
            return out;
        }
        Object pid = get(a, "priceRevisionId");
        int idx = -1;
        for (int i = 0; i < tl.size(); i++) if (strictEq(tl.get(i).priceRevId(), pid)) { idx = i; break; }
        Entry newEntry;
        if (idx > -1) newEntry = tl.get(idx);
        else {
            JsonNode pr = null, costRev = null;
            for (JsonNode p : d.revisions) { noNull(p); if (strictEq(get(p, "id"), pid)) { pr = p; break; } }
            if (pr != null) for (JsonNode m : d.costings) { noNull(m); if (strictEq(get(m, "id"), get(pr, "masterRevId"))) { costRev = m; break; } }
            if (pr == null || costRev == null) { out.put("supported", false); out.put("reason", "no-price-revision"); return out; }
            newEntry = entry(costRev, pr, d);
            if (newEntry == null) { out.put("supported", false); out.put("reason", "no-price-revision"); return out; }
        }
        Entry oldEntry = null;
        if (idx > 0) oldEntry = tl.get(idx - 1);
        else if (idx == -1) {
            for (int i = tl.size() - 1; i >= 0; i--) if (less(tl.get(i).date(), newEntry.date())) { oldEntry = tl.get(i); break; }
        }
        if (oldEntry == null) { out.put("supported", false); out.put("reason", "no-prior-price"); return out; }
        out.put("supported", true);
        out.set("step", heads(step(oldEntry, newEntry, plain)));
        return out;
    }

    // ===================================================================
    // "8. Product Report"
    // ===================================================================

    /** rmtCostingSourceMaterials(): Material Master rows (approved, enabled), then SAP rows as materials */
    static List<JsonNode> materials(Data d) {
        if (d.materials != null) return d.materials;
        List<JsonNode> out = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        JsonNode mm = d.ref.raw("rmt_material_master");
        ArrayNode master = (mm == null || mm.isNull()) ? F.arrayNode() : list(mm);
        for (JsonNode m : master) noNull(m);
        for (JsonNode m0 : master) {
            if (!strictEq(or(get(m0, "status"), "Approved"), "Approved")) continue;
            if (truthyNode(m0) && strictEq(get(m0, "enabled"), false)) continue;
            JsonNode m = m0;
            if (m0.isObject() && Js.trim(str(or(get(m0, "supplierCode"), ""))).equals("10008280")
                    && !strictEq(get(m0, "supplier"), "CADM TOOLS & COMPONENTS PRIVATE LIM")) {
                ObjectNode c = (ObjectNode) m0.deepCopy();
                c.put("supplier", "CADM TOOLS & COMPONENTS PRIVATE LIM");
                m = c;
            }
            if (truthy(get(m, "rmCode"))) seen.add(keyMake(get(m, "rmCode"), display(get(m, "supplier"), get(m, "supplierCode"))));
            out.add(m);
        }
        JsonNode sr = d.ref.raw("rmt_sap_approved_rm");
        ArrayNode sap;
        if (sr == null || sr.isNull()) sap = F.arrayNode();
        else if (sr instanceof ArrayNode a) sap = a;
        else throw new Fail("SAP list is not a list");
        for (JsonNode r : sap) {
            if (!truthyNode(r) || !truthy(get(r, "rmCode"))) continue;
            if (!strictEq(or(get(r, "status"), "Waiting for Approval"), "Approved") || strictEq(get(r, "enabled"), false)) continue;
            Object supplierName = Js.trim(str(or(get(r, "supplierCode"), ""))).equals("10008280")
                    ? "CADM TOOLS & COMPONENTS PRIVATE LIM" : get(r, "supplierName");
            ObjectNode m = F.objectNode();
            m.set("id", node(get(r, "id")));
            m.put("rmCode", keyMake(get(r, "rmCode"), or(or(get(r, "supplierCode"), supplierName), "")));
            m.set("__rmCodeDisp", node(get(r, "rmCode")));
            m.set("rmNameDesign", node(or(get(r, "rmNameDesign"), get(r, "rmCode"))));
            m.set("description", node(or(get(r, "rmNameDesign"), "")));
            m.set("supplier", node(or(supplierName, "")));
            m.set("supplierCode", node(or(get(r, "supplierCode"), "")));
            Object ur = get(r, "usageRatio");
            m.set("usageRatio", (!nullish(ur) && !isEmptyStr(ur)) ? node(ur) : F.numberNode(1));
            Object mix = get(r, "modelMix");
            if (mix != UNDEF) m.set("modelMix", node(mix));
            for (String q : new String[]{"qtyFrontLoader", "qtyTopLoader", "qtyAirConditioner", "qtyRefrigerator"}) m.set(q, node(or(get(r, q), "")));
            String k = keyMake(rmCodeOf(m), display(get(m, "supplier"), get(m, "supplierCode")));
            if (seen.contains(k)) continue;
            seen.add(k);
            out.add(m);
        }
        d.materials = out;
        return out;
    }

    private static JsonNode node(Object v) {
        if (v == UNDEF) return F.missingNode();
        if (v == null) return F.nullNode();
        if (v instanceof String s) return F.textNode(s);
        if (v instanceof Double x) return F.numberNode(x);
        if (v instanceof Boolean b) return F.booleanNode(b);
        return (JsonNode) v;
    }

    private static Object display(Object supplier, Object supplierCode) {
        Object name = or(supplier, "Market");
        if (strictEq(name, "Market")) return "100000";
        return or(supplierCode, "");
    }

    private static String keyMake(Object rmCode, Object supplierCode) {
        return (nullish(rmCode) ? "" : str(rmCode)) + "~~" + (nullish(supplierCode) ? "" : str(supplierCode));
    }

    /** rmtRmCodeOf(m): the RM code without the supplier part */
    static String rmCodeOf(JsonNode m) {
        Object s = (m != null && m.isContainerNode()) ? or(or(get(m, "__rmCodeDisp"), get(m, "rmCode")), "") : str(JsV.of(m));
        if (!(s instanceof String t)) throw new Fail("RM code is not text");
        int i = t.indexOf("~~");
        return i == -1 ? t : t.substring(0, i);
    }

    /** Product Report filters: RM Name-Design and Supplier choices (none = all) */
    record Filters(Set<String> rmNames, Set<String> suppliers) {}

    record Line(String rmCode, double weight, JsonNode mat) {}

    /** rmtProductRmEntries(productKey, filters, mode) */
    static List<Line> lines(String productKey, Filters f, String mode, Data d) {
        List<Object[]> raw = new ArrayList<>();
        for (JsonNode m : materials(d)) {
            if (f != null) {
                if (f.rmNames() != null && !f.rmNames().isEmpty() && !f.rmNames().contains(str(or(get(m, "rmNameDesign"), "")))) continue;
                if (f.suppliers() != null && !f.suppliers().isEmpty() && !f.suppliers().contains(str(or(get(m, "supplier"), "Market")))) continue;
            }
            double qty;
            if (productKey != null && !productKey.isEmpty()) {
                qty = toNum(get(m, productKey));
                if (qty == 0) continue;
            } else qty = 1;
            raw.add(new Object[]{rmCodeOf(m), qty, m});
        }
        List<Line> out = new ArrayList<>();
        if ("price".equals(mode)) {
            int n = raw.isEmpty() ? 1 : raw.size();
            for (Object[] x : raw) out.add(new Line((String) x[0], 1.0 / n, (JsonNode) x[2]));
        } else {
            for (Object[] x : raw) out.add(new Line((String) x[0], bomShare((JsonNode) x[2]) * (Double) x[1], (JsonNode) x[2]));
        }
        return out;
    }

    /** rmtBomShare(mat): usage ratio x model mix (blank = 1) */
    private static double bomShare(JsonNode m) {
        return share(get(m, "usageRatio")) * share(get(m, "modelMix"));
    }

    private static double share(Object v) {
        if (isEmptyStr(v) || nullish(v)) return 1;
        return toNum(v);
    }

    /** rmtLiveFinalCostForEntry(entry, idx): the Final Cost/INR/KG approved for the entry, or null */
    private static Double finalCost(Entry e, Index idx) {
        JsonNode appr = idx.approvalFor(e.priceRevId());
        JsonNode snap = appr == null ? null : field(appr, "breakdownSnapshot");
        if (snap == null || !truthyNode(snap) || nullish(get(snap, "finalCost"))) return null;
        return toNum(get(snap, "finalCost"));
    }

    /** rmtProductBridgeBetween(productKey, monthStart, monthEnd, filters, mode) */
    static ObjectNode bridge(String productKey, String monthStart, String monthEnd, Filters f, String mode, Data d, Index idx) {
        double commodity = 0, forex = 0, sourcing = 0, design = 0, base = 0, finalVal = 0, covered = 0, total = 0, newLines = 0;
        ArrayNode missing = F.arrayNode(), linesOut = F.arrayNode();
        for (Line ln : lines(productKey, f, mode, d)) {
            total += ln.weight();
            List<Entry> tl = timeline(get(ln.mat(), "rmCode"), idx);
            if (tl.isEmpty()) { missing.add(ln.rmCode()); continue; }
            Entry entryEnd = null;
            for (int i = tl.size() - 1; i >= 0; i--) if (!less(monthEnd, tl.get(i).month())) { entryEnd = tl.get(i); break; }
            if (entryEnd == null) { missing.add(ln.rmCode()); continue; }
            Entry startReal = null;
            for (int j = tl.size() - 1; j >= 0; j--) if (!less(monthStart, tl.get(j).month())) { startReal = tl.get(j); break; }
            Entry entryStart = startReal != null ? startReal : tl.get(0);
            int startIdx = identityIndex(tl, entryStart), endIdx = identityIndex(tl, entryEnd);
            if (startIdx > endIdx) { missing.add(ln.rmCode()); continue; }
            covered += ln.weight();
            Double startPrice = finalCost(entryStart, idx);
            double baseContribution = startReal != null ? ln.weight() * nz(startPrice) : 0;
            base += baseContribution;
            // A line with no approved price by the start month is not in Base; it enters the
            // bridge as a "New RM line" at its first approved price (x its weight), and its later
            // moves are in the four heads -- so Base + New RM lines + heads = Final.
            double newContribution = startReal == null ? ln.weight() * nz(startPrice) : 0;
            newLines += newContribution;
            double lc = 0, lf = 0, ls = 0, ld = 0;
            for (int k = startIdx + 1; k <= endIdx; k++) {
                double[] s = step(tl.get(k - 1), tl.get(k), idx);
                lc += ln.weight() * s[0]; lf += ln.weight() * s[1]; ls += ln.weight() * s[2]; ld += ln.weight() * s[3];
            }
            commodity += lc; forex += lf; sourcing += ls; design += ld;
            Double endPrice = finalCost(entryEnd, idx);
            double finalContribution = ln.weight() * nz(endPrice);
            finalVal += finalContribution;
            ObjectNode o = linesOut.addObject();
            o.put("rmCode", ln.rmCode());
            o.put("rmNameDesign", str(or(get(ln.mat(), "rmNameDesign"), "")));
            o.put("supplier", str(or(get(ln.mat(), "supplier"), "Market")));
            o.put("weight", ln.weight());
            o.put("hasStartCoverage", startReal != null);
            o.put("startMonth", entryStart.month());
            if (startPrice == null) o.putNull("startPrice"); else o.put("startPrice", startPrice);
            o.put("baseContribution", baseContribution);
            o.put("endMonth", entryEnd.month());
            if (endPrice == null) o.putNull("endPrice"); else o.put("endPrice", endPrice);
            o.put("finalContribution", finalContribution);
            o.put("newContribution", newContribution);
            o.put("commodity", lc); o.put("forex", lf); o.put("sourcing", ls); o.put("design", ld);
        }
        ObjectNode out = F.objectNode();
        out.put("commodity", commodity); out.put("forex", forex); out.put("sourcing", sourcing); out.put("design", design);
        out.put("base", base); out.put("finalVal", finalVal); out.put("coveredWeight", covered); out.put("totalWeight", total);
        out.put("newLines", newLines);
        // Whatever Base + New RM lines + the four heads do not explain of Final (the split is
        // worked on the frozen sheets, Final is the certificates' own Final Cost): zero on
        // consistent data, shown as its own "Other" bar when it is not.
        out.put("other", finalVal - base - newLines - commodity - forex - sourcing - design);
        out.set("missing", missing);
        out.set("lines", linesOut);
        return out;
    }

    private static int identityIndex(List<Entry> l, Entry e) {
        for (int i = 0; i < l.size(); i++) if (l.get(i) == e) return i;
        return -1;
    }

    /** weight * null is 0 in JavaScript */
    private static double nz(Double v) {
        return v == null ? 0 : v;
    }

    /** pr8AllMonths(productKey, filters): every month an approved revision starts in */
    static List<String> allMonths(String productKey, Filters f, Data d, Index idx) {
        Set<String> set = new HashSet<>();
        for (Line ln : lines(productKey, f, null, d)) for (Entry e : timeline(get(ln.mat(), "rmCode"), idx)) set.add(e.month());
        List<String> out = new ArrayList<>(set);
        out.sort(null);
        return out;
    }

    /** pr8FullMonthRange(months): every calendar month from the first to the last */
    static List<String> fullRange(List<String> months) {
        List<String> out = new ArrayList<>();
        if (months.isEmpty()) return out;
        String start = months.get(0), end = months.get(months.size() - 1);
        double y = toNum(part(start, 0)), m = toNum(part(start, 1)), ey = toNum(part(end, 0)), em = toNum(part(end, 1));
        int guard = 0;
        while (y < ey || (y == ey && m <= em)) {
            if (++guard > 200000) throw new Fail("month range too long");
            out.add(Js.numberToString(y) + "-" + (m < 10 ? "0" : "") + Js.numberToString(m));
            m++;
            if (m > 12) { m = 1; y++; }
        }
        return out;
    }

    private static Object part(String s, int i) {
        String[] p = s.split("-", -1);
        return i < p.length ? p[i] : UNDEF;
    }

    /** pr8RowSeries(row): the bridge over the chosen months and the trend line under it */
    static ObjectNode productReport(String productKey, String from, String to, Filters f, String mode, Data d) {
        Index idx = new Index(d, false);
        List<String> all = allMonths(productKey, f, d, idx);
        List<String> full = fullRange(all);
        List<String> months = new ArrayList<>();
        for (String m : full) if ((from == null || from.isEmpty() || m.compareTo(from) >= 0) && (to == null || to.isEmpty() || m.compareTo(to) <= 0)) months.add(m);
        ObjectNode out = F.objectNode();
        ArrayNode am = out.putArray("allMonths");
        all.forEach(am::add);
        if (all.isEmpty()) { out.put("state", "empty"); return out; }
        if (months.isEmpty() || from == null || from.isEmpty() || to == null || to.isEmpty() || from.compareTo(to) > 0) {
            out.put("state", "no-range"); return out;
        }
        String ms = months.get(0), me = months.get(months.size() - 1);
        ObjectNode fullBridge = bridge(productKey, ms, me, f, mode, d, idx);
        boolean tw = fullBridge.get("totalWeight").doubleValue() != 0 && !Double.isNaN(fullBridge.get("totalWeight").doubleValue());
        ArrayNode lineValues = F.arrayNode();
        for (int i = 0; i < months.size(); i++) {
            if (i == 0) { if (tw) lineValues.add(fullBridge.get("base").doubleValue()); else lineValues.addNull(); continue; }
            if (i == months.size() - 1) { if (tw) lineValues.add(fullBridge.get("finalVal").doubleValue()); else lineValues.addNull(); continue; }
            ObjectNode mid = bridge(productKey, ms, months.get(i), f, mode, d, idx);
            double mt = mid.get("totalWeight").doubleValue();
            if (mt != 0 && !Double.isNaN(mt)) lineValues.add(mid.get("finalVal").doubleValue()); else lineValues.addNull();
        }
        out.put("state", "ok");
        ArrayNode mo = out.putArray("months");
        months.forEach(mo::add);
        out.put("monthStart", ms);
        out.put("monthEnd", me);
        out.set("full", fullBridge);
        out.set("lineValues", lineValues);
        return out;
    }

    // ===================================================================
    // "8. BOM Cost" (Switch-over Stage D)
    // ===================================================================

    private static final String[] PRODUCT_QTY = {"qtyFrontLoader", "qtyTopLoader", "qtyAirConditioner", "qtyRefrigerator"};

    /** String.prototype.slice(a, b) for a plain month text */
    private static String slice(String s, int a, int b) {
        int n = s.length();
        int x = Math.min(a, n), y = Math.min(b, n);
        return x >= y ? "" : s.substring(x, y);
    }

    /** String(n).padStart(2, "0") */
    private static String pad2(double n) {
        String s = Js.numberToString(n);
        return s.length() < 2 ? "0" + s : s;
    }

    /**
     * rmtBomCostMonthRange(idx): every calendar month from the earliest approved price on any
     * costing line to the latest -- never ending before today's month (the page's own clock).
     */
    static List<String> bomCostMonths(Data d, Index idx, String today) {
        String min = null, max = null;
        for (JsonNode m : materials(d)) {
            for (Entry e : timeline(get(m, "rmCode"), idx)) {
                if (min == null || less(e.month(), min)) min = e.month();
                if (max == null || less(max, e.month())) max = e.month();
            }
        }
        List<String> out = new ArrayList<>();
        if (min == null || min.isEmpty() || max == null || max.isEmpty()) return out;
        if (today != null && less(max, today)) max = today;
        double y = toNum(slice(min, 0, 4)), mo = toNum(slice(min, 5, 7));
        double yEnd = toNum(slice(max, 0, 4)), moEnd = toNum(slice(max, 5, 7));
        int guard = 0;
        while (y < yEnd || (y == yEnd && mo <= moEnd)) {
            if (++guard > 200000) throw new Fail("month range too long");
            out.add(Js.numberToString(y) + "-" + pad2(mo));
            mo++;
            if (mo > 12) { mo = 1; y++; }
        }
        return out;
    }

    /**
     * rmtBomCostRows() / rmtBomCostBuildRow(): for every costing line (in the page's own order) and
     * every month -- the approved price in force (carried forward), its effective date, the
     * Commodity / Forex / Sourcing / Design split when a new approval takes effect that month, and
     * per product the BOM cost (price x Supplier SOB x Model Mix x BOM Qty) and the GHG
     * (GHG factor x the same weighting). The GHG factor of each line is the one the page shows
     * ("5. Costing of RM"'s own lookup), sent with the call in the same order as the lines.
     *
     * cells per month: [effectiveDate, price, commodity, forex, sourcing, design,
     *                   bomCost x 4 products, ghg x 4 products]
     */
    static ObjectNode bomCost(Data d, String today, JsonNode ghg) {
        Index idx = new Index(d, false);
        List<JsonNode> mats = materials(d);
        ObjectNode out = F.objectNode();
        List<String> months = bomCostMonths(d, idx, today);
        ArrayNode mo = out.putArray("months");
        months.forEach(mo::add);
        ArrayNode linesOut = out.putArray("lines");
        if (months.isEmpty()) return out;
        if (!(ghg instanceof ArrayNode g) || g.size() != mats.size())
            throw new Fail("the page's RM list and the server's differ");
        for (int i = 0; i < mats.size(); i++) {
            JsonNode m = mats.get(i);
            JsonNode gv = g.get(i);
            Double ghgVal = (gv == null || gv.isNull()) ? null : (gv.isNumber() ? gv.doubleValue() : toNum(JsV.of(gv)));
            double share = bomShare(m);
            double[] qty = new double[PRODUCT_QTY.length];
            for (int p = 0; p < qty.length; p++) qty[p] = toNum(get(m, PRODUCT_QTY[p]));
            List<Entry> tl = timeline(get(m, "rmCode"), idx);
            ObjectNode line = linesOut.addObject();
            line.set("rmCode", node(get(m, "rmCode")));
            ArrayNode cells = line.putArray("cells");
            for (String month : months) {
                Entry asOf = null;
                int aIdx = -1;
                for (int k = tl.size() - 1; k >= 0; k--) if (!less(month, tl.get(k).month())) { asOf = tl.get(k); aIdx = k; break; }
                Entry prev = (asOf != null && asOf.month().equals(month) && aIdx > 0) ? tl.get(aIdx - 1) : null;
                Double price = asOf != null ? finalCost(asOf, idx) : null;
                double[] s = (asOf != null && prev != null) ? step(prev, asOf, idx) : null;
                ArrayNode c = cells.addArray();
                c.add(asOf == null ? F.nullNode() : node(asOf.date()));
                if (price == null) c.addNull(); else c.add(price);
                for (int h = 0; h < 4; h++) c.add(s == null ? 0 : s[h]);
                for (int p = 0; p < qty.length; p++) { if (price == null) c.addNull(); else c.add(price * share * qty[p]); }
                for (int p = 0; p < qty.length; p++) { if (ghgVal == null) c.addNull(); else c.add(ghgVal * share * qty[p]); }
            }
        }
        return out;
    }

    static ObjectNode bomCost(RefData ref, String today, JsonNode ghg) {
        return bomCost(new Data(ref), today, ghg);
    }

    // ===================================================================
    // The RM price approval certificate's product impact (Stage F)
    // ===================================================================

    /** getPriceRevisionsForRmCode(rmCode): the code's price revisions by revision number */
    private static List<JsonNode> revisionsForRmCode(Object rmCode, Data d) {
        List<JsonNode> out = new ArrayList<>();
        for (JsonNode p : d.revisions) { noNull(p); if (strictEq(get(p, "rmCode"), rmCode)) out.add(p); }
        ImpactEngine.jsSort(out, (a, b) -> sign(num(get(a, "priceRevisionNumber")) - num(get(b, "priceRevisionNumber"))));
        return out;
    }

    /** rmtPrevApprovedPrice(rmCode, priceRevId).value: the price approved on the revision before it */
    private static Object prevApprovedPrice(Object rmCode, Object priceRevId, Data d) {
        List<JsonNode> revs = revisionsForRmCode(rmCode, d);
        int i = -1;
        for (int k = 0; k < revs.size(); k++) if (strictEq(get(revs.get(k), "id"), priceRevId)) { i = k; break; }
        if (i <= 0) return null;
        for (int k = i - 1; k >= 0; k--) {
            Object prevId = get(revs.get(k), "id");
            JsonNode last = null;
            for (JsonNode a : d.approvals) {
                noNull(a);
                if (strictEq(get(a, "priceRevisionId"), prevId) && strictEq(get(a, "status"), "Approved") && !truthy(get(a, "provisionalFor"))) last = a;
            }
            if (last != null) return get(last, "proposedRate");
        }
        return null;
    }

    /** rmtGetLastPriceInfo(rmCode).value: the latest approved price of the code */
    private static Object lastApprovedPrice(Object rmCode, Data d) {
        JsonNode last = null;
        for (JsonNode a : d.approvals) {
            noNull(a);
            if (strictEq(get(a, "rmCode"), rmCode) && strictEq(get(a, "status"), "Approved")) last = a;
        }
        return last == null ? UNDEF : get(last, "proposedRate");
    }

    /** rmtBomMaterialFor(rmCode): the costing line, else the Material Master row of the plain RM code, else {} */
    private static JsonNode bomMaterialFor(Object rmCode, Data d) {
        for (JsonNode m : materials(d)) if (strictEq(get(m, "rmCode"), rmCode)) return m;
        JsonNode mm = d.ref.raw("rmt_material_master");
        if (mm != null && !mm.isNull()) {
            String plain = nullish(rmCode) ? "" : rmCodeOf(node(rmCode));
            for (JsonNode m : list(mm)) { noNull(m); if (strictEq(get(m, "rmCode"), plain)) return m; }
        }
        return F.objectNode();
    }

    /**
     * rmtApprovalPaperHtml / rmtBomBarChartHtml: Old and New BOM cost per product for the lines of
     * one RM price approval (its whole batch when it has one) -- Supplier SOB x Model Mix x BOM Qty
     * x Price, summed over the lines that use the product. The paper's table reads the proposed
     * price as it is stored ("newBom"), the bar chart through parseFloat ("chartNew"), as before.
     */
    static ArrayNode approvalBom(JsonNode a, Data d) {
        List<JsonNode> members = new ArrayList<>();
        if (truthy(get(a, "batchId"))) {
            for (JsonNode x : d.approvals) { noNull(x); if (strictEq(get(x, "batchId"), get(a, "batchId"))) members.add(x); }
        } else members.add(a);
        int n = members.size();
        double[] share = new double[n];
        double[][] qty = new double[n][PRODUCT_QTY.length];
        Object[] oldP = new Object[n], newP = new Object[n];
        for (int i = 0; i < n; i++) {
            JsonNode m = members.get(i);
            JsonNode mat = bomMaterialFor(get(m, "rmCode"), d);
            Object pid = get(m, "priceRevisionId");
            // a provisional (revised landed cost) is set against the price it revises, as originally approved
            oldP[i] = truthy(get(m, "provisionalFor")) ? get(m, "priorApprovedRate")
                    : truthy(pid) ? prevApprovedPrice(get(m, "rmCode"), pid, d) : lastApprovedPrice(get(m, "rmCode"), d);
            newP[i] = get(m, "proposedRate");
            share[i] = bomShare(mat);
            for (int p = 0; p < PRODUCT_QTY.length; p++) qty[i][p] = toNum(get(mat, PRODUCT_QTY[p]));
        }
        ArrayNode out = F.arrayNode();
        for (int p = 0; p < PRODUCT_QTY.length; p++) {
            double oldBom = 0, newBom = 0, chartNew = 0;
            boolean used = false;
            for (int i = 0; i < n; i++) {
                double uses = qty[i][p];
                if (uses == 0) continue;
                used = true;
                if (!nullish(oldP[i])) oldBom += share[i] * uses * num(oldP[i]);
                if (!nullish(newP[i])) { newBom += share[i] * uses * num(newP[i]); chartNew += share[i] * uses * toNum(newP[i]); }
            }
            ObjectNode r = out.addObject();
            r.put("key", PRODUCT_QTY[p]);
            r.put("used", used);
            r.put("oldBom", oldBom);
            r.put("newBom", newBom);
            r.put("chartNew", chartNew);
        }
        return out;
    }

    /** approvalBom for approval records the page sends */
    static ArrayNode approvalBomAll(RefData ref, ArrayNode records) {
        Data d = new Data(ref);
        ArrayNode out = F.arrayNode();
        for (JsonNode a : records) {
            ObjectNode r = out.addObject();
            try {
                if (a == null || a.isNull() || !a.isObject()) throw new Fail("no approval");
                r.set("products", approvalBom(a, d));
            } catch (RuntimeException e) {
                r.putNull("products");
                r.put("error", "the product impact cannot be worked out for this approval");
            }
        }
        return out;
    }

    // ===================================================================
    // Whole-register answers for the API
    // ===================================================================

    /** For every costing key on "7." (or the ones asked for): the latest move's split. */
    static ArrayNode latestAll(RefData ref, List<String> rmCodes) {
        return latestAll(ref, rmCodes, false);
    }

    /**
     * history: also every earlier approved move of the code (rmtWaterfallForPriceRevId) --
     * "history": { priceRevId: split } for each approved price revision after the first.
     */
    static ArrayNode latestAll(RefData ref, List<String> rmCodes, boolean history) {
        Data d = new Data(ref);
        List<String> keys = rmCodes;
        if (keys == null) {
            keys = new ArrayList<>();
            for (JsonNode m : materials(d)) keys.add(str(get(m, "rmCode")));
        }
        ArrayNode out = F.arrayNode();
        for (String k : keys) {
            ObjectNode r = out.addObject();
            r.put("rmCode", k);
            try {
                r.set("split", latest(k, d));
            } catch (RuntimeException e) {
                r.putNull("split");
                r.put("error", "the price move cannot be split for this RM code");
            }
            if (history) {
                try {
                    r.set("history", history(k, d));
                } catch (RuntimeException e) {
                    r.putNull("history");
                    r.put("historyError", "the earlier price moves cannot be split for this RM code");
                }
            }
        }
        return out;
    }

    /** For every RM price approval (or the ids asked for): the split behind its certificate. */
    static ArrayNode approvalsAll(RefData ref, List<Object> ids) {
        Data d = new Data(ref);
        ArrayNode out = F.arrayNode();
        List<JsonNode> recs = new ArrayList<>();
        if (ids == null) for (JsonNode a : d.approvals) { if (truthyNode(a)) recs.add(a); }
        else for (Object id : ids) {
            JsonNode hit = null;
            for (JsonNode a : d.approvals) if (truthyNode(a) && strictEq(get(a, "id"), id)) { hit = a; break; }
            recs.add(hit);
        }
        for (JsonNode a : recs) {
            ObjectNode r = out.addObject();
            r.set("id", a == null ? F.nullNode() : node(get(a, "id")));
            try {
                r.set("result", a == null ? F.nullNode() : forApproval(a, d));
            } catch (RuntimeException e) {
                r.putNull("result");
                r.put("error", "the price move cannot be split for this approval");
            }
        }
        return out;
    }

    static ObjectNode productReport(RefData ref, String productKey, String from, String to, Filters f, String mode) {
        return productReport(productKey, from, to, f, mode, new Data(ref));
    }

    static Filters filters(JsonNode f) {
        if (f == null || !f.isObject()) return null;
        return new Filters(set(f.get("rmNames")), set(f.get("suppliers")));
    }

    private static Set<String> set(JsonNode a) {
        if (!(a instanceof ArrayNode arr)) return null;
        Set<String> s = new TreeSet<>();
        for (JsonNode x : arr) s.add(x.isTextual() ? x.textValue() : str(JsV.of(x)));
        return s;
    }
}
