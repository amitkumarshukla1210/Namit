package com.dtc.core.costing;

import com.dtc.core.ApiError;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.Iterator;
import java.util.Map;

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
 * Stage I -- the smaller register and certificate figures, worked out on the server:
 *
 *   snapPart     paSnapPart(sn): a submission frozen per kg, read per part (numbers x net weight)
 *   certBop      the part certificate's BOP Total Value = Price x Qty x SOB % / 100
 *   importCalc   bopImportCalc(row): an Import BOP line's landed rupee rate (certificate page 2)
 *   perKg        tab 8 "Part / Material Rate": an approved part rate per kg (final cost / net weight)
 *   bomProduct   tab 8: BOM cost per product = Rate x BOM Qty x Supplier SOB % x Model Mix %
 *   partGhg      pctPartGhg(sheet): a part's GHG per kg of its weighed raw material
 *
 * Each is the page's own formula, in the same order of operations. A row the page itself
 * could not work out (it would raise an error) comes back as { "__err": text }.
 */
final class FiguresEngine {
    private FiguresEngine() {}

    private static final JsonNodeFactory F = JsonNodeFactory.instance;

    private static JsonNode n(double x) {
        return RmSheetEngine.n(x);
    }

    /** Number(x) */
    private static double number(Object v) {
        return num(v);
    }

    /** JS "x || 0" on a number */
    private static double orZero(double d) {
        return (d == 0 || Double.isNaN(d)) ? 0 : d;
    }

    // ===================================================================

    /** paSnapPart(sn), past the page's own checks (sn is an object, not per part, net weight above 0) */
    static JsonNode snapPart(JsonNode sn) {
        if (sn == null || !sn.isObject()) throw new IllegalArgumentException("not a snapshot");
        double wt = number(or(get(sn, "netWt"), 0.0));
        ObjectNode out = F.objectNode();
        out.put("basis", "part");
        out.set("netWt", n(wt));
        Iterator<Map.Entry<String, JsonNode>> it = sn.fields();
        while (it.hasNext()) {
            Map.Entry<String, JsonNode> e = it.next();
            String k = e.getKey();
            if (k.equals("netWt") || k.equals("basis")) continue;
            JsonNode v = e.getValue();
            out.set(k, v.isNumber() ? n(v.doubleValue() * wt) : v);
        }
        return out;
    }

    /** pctCertBopTableHtml: Total Value = Price x Qty x SOB % (blank Qty = 1, blank SOB = 100) */
    static JsonNode certBop(JsonNode l) {
        Object qv = get(l, "qty"), sv = get(l, "sob"), pv = get(l, "price");
        double q = (nullish(qv) || isEmptyStr(qv)) ? 1 : orZero(pf(qv));
        double s = (nullish(sv) || isEmptyStr(sv)) ? 100 : orZero(pf(sv));
        if (nullish(pv)) return F.nullNode();
        return n(num(pv) * q * s / 100);
    }

    /** bopImportCalc(row) on a copy; rmDate = the sheet's RM date the page reads when the line has no forex date */
    static JsonNode importCalc(JsonNode item, RefData ref) {
        JsonNode r = item.get("row");
        if (!(r instanceof ObjectNode row0)) throw new IllegalArgumentException("not a BOP line");
        ObjectNode row = row0.deepCopy();
        ObjectNode pc = F.objectNode();
        if (!truthy(get(row, "fxDate"))) {
            Object d = get(item, "rmDate");
            if (truthy(d)) {
                ObjectNode sp = F.objectNode();
                sp.set("lastApprDate", JsV.toNode(d));
                ObjectNode rr = F.objectNode();
                rr.putArray("suppliers").add(sp);
                pc.putArray("rmRows").add(rr);
            }
        }
        return BopBomEngine.importCalc(row, pc, ref);
    }

    /** plrApprovedRows: Number(finalCost || 0) / netWt */
    static JsonNode perKg(JsonNode item) {
        return n(number(or(get(item, "fc"), 0.0)) / num(get(item, "wt")));
    }

    /** plrLinkedRows: bom_<product> = (Number(rate) || 0) x qty x (sob / 100) x (mix / 100), per product */
    static JsonNode bomProduct(JsonNode item) {
        double rate = orZero(number(get(item, "rate")));
        double sob = num(get(item, "sob")), mix = num(get(item, "mix"));
        JsonNode qty = item.get("qty");
        ObjectNode out = F.objectNode();
        for (JsonNode k : JsV.arr(item, "keys")) {
            String key = k.asText();
            Object q = get(qty, key);
            out.set("bom_" + key, n(rate * num(q) * (sob / 100) * (mix / 100)));
        }
        return out;
    }

    /** pctPartGhg(sheet): GHG per kg over the sheet's weighed RM lines, or null */
    static JsonNode partGhg(JsonNode sheet, RefData ref) {
        if (!truthy(JsV.of(sheet))) return F.nullNode();
        JsonNode rr = sheet.isObject() ? sheet.get("rmRows") : null;
        ArrayNode rows;
        if (rr == null || rr.isNull() || !truthy(JsV.of(rr))) rows = F.arrayNode();
        else if (rr instanceof ArrayNode a) rows = a;
        else throw new IllegalArgumentException("rmRows is not a list");
        double num = 0, den = 0;
        int lines = 0;
        for (JsonNode row : rows) {
            if (!truthy(JsV.of(row))) continue;
            double wt = orZero(number(get(row, "netWt")));
            if (!(wt > 0)) continue;
            java.util.List<JsonNode> mixes = new java.util.ArrayList<>();
            JsonNode mx = row.isObject() ? row.get("mixes") : null;
            if (mx != null && !mx.isNull() && truthy(JsV.of(mx))) {
                if (!(mx instanceof ArrayNode ma)) throw new IllegalArgumentException("mixes is not a list");
                for (JsonNode m : ma) {
                    if (truthy(JsV.of(m)) && !com.dtc.core.Js.trim(str(or(get(m, "rmCodeSel"), ""))).isEmpty()) mixes.add(m);
                }
            }
            Double f = null;   // V8 (Amit, 2026-11-09): "7. RM Base Rate" only -- a factor typed on the RM line is no longer used
            if (!mixes.isEmpty()) {
                double s = 0, t = 0;
                for (JsonNode m : mixes) {
                    Double g = GhgEngine.rmFactor(get(m, "rmCodeSel"), ref);
                    double r = number(get(m, "ratio"));
                    if (!Double.isFinite(r) || r <= 0) r = 100.0 / mixes.size();
                    if (g == null) continue;
                    s += g * r;
                    t += r;
                }
                if (t > 0) f = s / t;
            } else if (!com.dtc.core.Js.trim(str(or(get(row, "rmCodeSel"), ""))).isEmpty()) {
                f = GhgEngine.rmFactor(get(row, "rmCodeSel"), ref);
            }
            if (f == null || !Double.isFinite(f)) continue;
            num += f * wt;
            den += wt;
            lines++;
        }
        if (!(den > 0)) return F.nullNode();
        ObjectNode o = F.objectNode();
        o.set("value", n(num / den));
        o.put("lines", lines);
        o.set("wt", n(den));
        return o;
    }

    // ===================================================================
    // Stage J
    // ===================================================================

    /** scFreezeShouldCostTotal / scFreezeRevTotal: RM rate frozen with a revision = net RM cost / net weight */
    static JsonNode freezeRate(JsonNode item) {
        double c = number(or(get(item, "c"), 0.0)), w = number(or(get(item, "w"), 0.0));
        return w > 0 ? n(c / w) : F.nullNode();
    }

    /** the legacy reader's headMaterial(): RM cost, or what is left of the part cost once the other heads are off */
    static JsonNode headMaterial(JsonNode sn) {
        double rm = number(or(get(sn, "totalRM"), 0.0));
        if (rm != 0 && !Double.isNaN(rm)) return n(rm);
        double rest = number(or(get(sn, "bop"), 0.0)) + number(or(get(sn, "totalProcess"), 0.0)) + number(or(get(sn, "totalOther"), 0.0))
                + number(or(get(sn, "landed"), 0.0)) + number(or(get(sn, "profit"), 0.0));
        double left = number(or(get(sn, "finalCost"), 0.0)) - rest;
        return n(left > 0.005 ? left : rm);
    }

    /** RFQ analysis: a cost element's share of the total, in % (0 when there is no total) */
    static JsonNode share(JsonNode item) {
        double val = num(get(item, "val")), total = num(get(item, "total"));
        return n(total > 0 ? (val / total * 100) : 0);
    }

    /** Machine form: installation cost shown = (parseFloat(investment) || 0) x (parseFloat(standard %) || 0) / 100 */
    static JsonNode installCost(JsonNode item) {
        return n(orZero(pf(get(item, "inv"))) * orZero(pf(get(item, "std"))) / 100);
    }

    // ---- 9. Gap Analysis (Should vs Running): the line weights and the figures built on them

    /** gaLines: a line's share = (SOB / 100) x (MIX / 100) */
    static JsonNode gapShare(JsonNode item) {
        return n((num(get(item, "sob")) / 100) * (num(get(item, "mix")) / 100));
    }

    /** gaQty(L, prod): the BOM qty of one product, or of all products */
    static double gaQty(JsonNode L, Object prod, JsonNode prods) {
        JsonNode q = L.get("qty");
        if (!strictEqStr(prod, "all")) {
            double v = num(get(q, str(prod)));
            return (v == 0 || Double.isNaN(v)) ? 0 : v;
        }
        double s = 0;
        for (JsonNode k : prods) {
            double v = num(get(q, k.asText()));
            s = s + ((v == 0 || Double.isNaN(v)) ? 0 : v);
        }
        return s;
    }

    private static boolean strictEqStr(Object a, String b) {
        return a instanceof String s && s.equals(b);
    }

    /** gaW(L, prod) = gaQty x share */
    private static double gaW(JsonNode L, Object prod, JsonNode prods) {
        return gaQty(L, prod, prods) * num(get(L, "share"));
    }

    /** gaPct(run, sh) */
    private static Double gaPct(double run, double sh) {
        return sh > 0 ? (Double) ((run - sh) / sh * 100) : null;
    }

    /** gaAt(L, d): index of the revision in force on date d (newest effective on or before it), or -1 */
    private static int gaAt(JsonNode L, String d) {
        int hit = -1;
        ArrayNode revs = JsV.arr(L, "revs");
        for (int k = 0; k < revs.size(); k++) {
            if (str(get(revs.get(k), "eff")).compareTo(d) <= 0) hit = k; else break;
        }
        return hit;
    }

    private static JsonNode nOrNull(Double v) {
        return v == null ? F.nullNode() : n(v);
    }

    /** gaBom(lines, prod, d) */
    static JsonNode gapBom(JsonNode item) {
        Object prod = get(item, "prod");
        String d = str(get(item, "d"));
        JsonNode prods = item.get("prods");
        double run = 0, sh = 0, runAll = 0;
        int nCov = 0, nAll = 0;
        for (JsonNode L : JsV.arr(item, "lines")) {
            double w = gaW(L, prod, prods);
            if (!(w > 0)) continue;
            int ai = gaAt(L, d);
            if (ai < 0) continue;
            JsonNode at = L.get("revs").get(ai);
            double rate = num(get(at, "rate"));
            nAll++;
            runAll += w * rate;
            Object should = get(at, "should");
            if (nullish(should)) continue;
            nCov++;
            run += w * rate;
            sh += w * num(should);
        }
        ObjectNode o = F.objectNode();
        o.set("run", n(run)); o.set("sh", n(sh)); o.set("runAll", n(runAll));
        o.put("nCov", nCov); o.put("nAll", nAll);
        o.set("gap", n(run - sh));
        o.set("pct", nOrNull(gaPct(run, sh)));
        return o;
    }

    /** gaTop(lines, prod, d, rank): the parts in order of gap, with the lines that have no should cost */
    static JsonNode gapTop(JsonNode item) {
        Object prod = get(item, "prod");
        String d = str(get(item, "d"));
        Object rank = get(item, "rank");
        JsonNode prods = item.get("prods");
        ArrayNode lines = JsV.arr(item, "lines");
        java.util.List<double[]> items = new java.util.ArrayList<>();   // [li, ai, rate, should, gapAmt, gapPct|NaN, hasPct, qty, w, bomGap, L.i]
        ArrayNode noSh = F.arrayNode();
        for (int li = 0; li < lines.size(); li++) {
            JsonNode L = lines.get(li);
            if (!strictEqStr(prod, "all")) {
                double q = num(get(L.get("qty"), str(prod)));
                if (!(q > 0)) continue;
            }
            int ai = gaAt(L, d);
            if (ai < 0) continue;
            JsonNode at = L.get("revs").get(ai);
            Object should = get(at, "should");
            if (nullish(should) || !(num(should) > 0)) { noSh.add(li); continue; }
            double rate = num(get(at, "rate")), shv = num(should);
            double w = gaW(L, prod, prods), gapAmt = rate - shv;
            Double gp = gaPct(rate, shv);
            items.add(new double[]{li, ai, rate, shv, gapAmt, gp == null ? Double.NaN : gp, gp == null ? 0 : 1,
                    gaQty(L, prod, prods), w, gapAmt * w, num(get(L, "i"))});
        }
        int key = strictEq(rank, "amt") ? 4 : (strictEq(rank, "bom") ? 9 : 5);
        ImpactEngine.jsSort(items, (a, b) -> {
            double r = b[key] - a[key];
            if (r != 0 && !Double.isNaN(r)) return r < 0 ? -1 : 1;
            double t = a[10] - b[10];
            return (t != 0 && !Double.isNaN(t)) ? (t < 0 ? -1 : 1) : 0;
        });
        ObjectNode o = F.objectNode();
        ArrayNode arr = o.putArray("items");
        for (double[] it : items) {
            ObjectNode x = arr.addObject();
            x.put("li", (int) it[0]); x.put("ai", (int) it[1]);
            x.set("rate", n(it[2])); x.set("should", n(it[3])); x.set("gapAmt", n(it[4]));
            x.set("gapPct", it[6] == 1 ? n(it[5]) : F.nullNode());
            x.set("qty", n(it[7])); x.set("w", n(it[8])); x.set("bomGap", n(it[9]));
        }
        o.set("noSh", noSh);
        return o;
    }

    /** gaPct(run, sh) on its own */
    static JsonNode gapPct(JsonNode item) {
        return nOrNull(gaPct(num(get(item, "run")), num(get(item, "sh"))));
    }

    /** ghgElecShare: kWh = (Number(rate) || 0) x electricity % / 100 / tariff; GHG / hr = kWh x grid factor */
    static JsonNode ghgElec(JsonNode item) {
        double kwh = orZero(number(get(item, "rate"))) * num(get(item, "pct")) / 100 / num(get(item, "tariff"));
        ObjectNode o = F.objectNode();
        o.set("perHr", n(kwh * num(get(item, "grid"))));
        o.set("kwh", n(kwh));
        return o;
    }

    /** ghgMachineOf (a machine with kW): kWh = kW x duty % / 100; GHG / hr = kWh x grid + gas x gas factor */
    static JsonNode ghgKw(JsonNode item) {
        double kwh = num(get(item, "kw")) * num(get(item, "d")) / 100;
        ObjectNode o = F.objectNode();
        o.set("perHr", n(kwh * num(get(item, "grid")) + num(get(item, "gas")) * num(get(item, "gasF"))));
        o.set("kwh", n(kwh));
        return o;
    }

    /** a difference shown on the gap screens (running - should, end - start) */
    static JsonNode diff(JsonNode item) {
        return n(num(get(item, "a")) - num(get(item, "b")));
    }

    /** gaQty on its own */
    static JsonNode gapQty(JsonNode item) {
        return n(gaQty(item.get("L"), get(item, "prod"), item.get("prods")));
    }

    // ===================================================================

    static final java.util.Set<String> OPS = java.util.Set.of("snapPart", "certBop", "importCalc", "perKg", "bomProduct", "partGhg",
            "freezeRate", "headMaterial", "share", "installCost", "modelMix", "mbModelMix", "ghgLib",
            "gapShare", "gapBom", "gapTop", "gapPct", "gapQty", "diff", "ghgElec", "ghgKw");

    static ArrayNode calc(String op, JsonNode rows, RefData ref) {
        if (!(rows instanceof ArrayNode list)) throw new ApiError(400, "rows must be an array.");
        if (!OPS.contains(op)) throw new ApiError(400, "op must be one of " + OPS + ".");
        ArrayNode out = F.arrayNode();
        for (JsonNode r : list) {
            try {
                out.add(switch (op) {
                    case "snapPart" -> snapPart(r);
                    case "certBop" -> certBop(r);
                    case "importCalc" -> importCalc(r, ref);
                    case "perKg" -> perKg(r);
                    case "bomProduct" -> bomProduct(r);
                    case "partGhg" -> partGhg(r, ref);
                    case "freezeRate" -> freezeRate(r);
                    case "headMaterial" -> headMaterial(r);
                    case "share" -> share(r);
                    case "installCost" -> installCost(r);
                    case "modelMix" -> JsV.toNode(ImpactEngine.scModelMix(r, ref));
                    case "mbModelMix" -> JsV.toNode(ImpactEngine.mbModelMix(r, ref));
                    case "ghgLib" -> GhgEngine.libColumn(str(get(r, "kind")), r.get("row"), ref);
                    case "gapShare" -> gapShare(r);
                    case "gapBom" -> gapBom(r);
                    case "gapTop" -> gapTop(r);
                    case "gapPct" -> gapPct(r);
                    case "gapQty" -> gapQty(r);
                    case "ghgElec" -> ghgElec(r);
                    case "ghgKw" -> ghgKw(r);
                    default -> diff(r);
                });
            } catch (RuntimeException e) {
                ObjectNode err = F.objectNode();
                err.put("__err", "this figure cannot be worked out from this data");
                out.add(err);
            }
        }
        return out;
    }
}
