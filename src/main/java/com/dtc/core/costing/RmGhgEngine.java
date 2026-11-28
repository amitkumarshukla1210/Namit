package com.dtc.core.costing;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.List;

import static com.dtc.core.costing.JsV.get;
import static com.dtc.core.costing.JsV.isEmptyStr;
import static com.dtc.core.costing.JsV.nullish;
import static com.dtc.core.costing.JsV.str;
import static com.dtc.core.costing.JsV.strictEq;
import static com.dtc.core.costing.JsV.truthy;

/**
 * V8 (Amit, 2026-11-09): the GHG chain of a raw material, kg CO2e per kg of RM.
 *
 *   "5. Costing of RM"  -- the costing line's GHG (typed on its row, else the reference table: GhgEngine.tab5ForKey)
 *   RM price certificate -- that + Conversion: B. Process (Rs/kg) x electricity share / power tariff x grid factor,
 *                           the rule part costing uses for a direct process cost, values from
 *                           "2. Reference Data > I. GHG Value"
 *                           + Transportation (V9, Amit 2026-11-09): the Rs/kg of every C. Other cost / D. Landed
 *                           line named "...Transport..." or "...Freight..." x the spend factor (kg CO2e per Rs), the
 *                           rule part costing uses for a freight value given in rupees. Frozen with the submission
 *                           (breakdownSnapshot.ghg); a certificate with nothing frozen is worked out now from its
 *                           frozen breakdown with today's values.
 *   "7. RM Base Rate"    -- the GHG of the certificate in its Certificate column (the line's latest approved
 *                           certificate, or the approved provisional that superseded it); none = no GHG.
 *   "8. BOM Cost" and "4. Should / Running Costing" read "7." only.
 */
final class RmGhgEngine {
    private RmGhgEngine() {}

    private static final JsonNodeFactory F = JsonNodeFactory.instance;

    /** One RM's GHG per kg: rm (tab 5) + conv + trans = total; frozen = taken from the certificate as frozen. */
    record Ghg(double rm, double conv, double trans, double total, double convInr, double elecPct, double tariff, double grid,
               double transInr, double spend, boolean frozen) {
        ObjectNode json() {
            ObjectNode o = F.objectNode();
            o.put("rm", rm); o.put("conv", conv); o.put("trans", trans); o.put("total", total); o.put("convInr", convInr);
            o.put("elecPct", elecPct); o.put("tariff", tariff); o.put("grid", grid);
            o.put("transInr", transInr); o.put("spend", spend); o.put("frozen", frozen);
            return o;
        }
    }

    private static double d(JsonNode o, String k) {
        JsonNode v = o == null ? null : o.get(k);
        if (v == null || v.isNull()) return 0;
        double x = v.isNumber() ? v.doubleValue() : JsV.pf(str(JsV.of(v)));
        return Double.isFinite(x) ? x : 0;
    }

    /** B. Process of a costing's breakdown in Rs per kg: the sheet's own lines + each import group's (x its rate x its share). */
    static double convInr(JsonNode b) {
        if (b == null || !b.isObject()) return 0;
        double s = d(b, "totalProcess");
        JsonNode grs = b.get("groupResults");
        if (grs != null && grs.isArray()) {
            for (JsonNode g : grs) {
                if (g == null || !g.isObject()) continue;
                JsonNode p2 = g.get("part2UsageRatio");
                double share = (p2 == null || p2.isNull()) ? 1 : d(g, "part2UsageRatio");
                s += d(g, "totalProcess") * d(g, "fxRate") * share;
            }
        }
        return s;
    }

    // V9 (Amit, 2026-11-09): the cost lines that are transportation -- by their name.
    private static final java.util.regex.Pattern TRANSPORT = java.util.regex.Pattern.compile("transport|freight", java.util.regex.Pattern.CASE_INSENSITIVE);
    private static boolean isTransport(JsonNode l) {
        return l != null && l.isObject() && TRANSPORT.matcher(nullish(get(l, "name")) ? "" : str(get(l, "name"))).find();
    }
    /** Rs of the transport lines of one level: the resolved amounts when the breakdown has them, else from its lines. */
    private static double transOf(JsonNode resolved, JsonNode lines, double pctBase) {
        double s = 0;
        if (resolved != null && resolved.isArray()) {
            for (JsonNode l : resolved) if (isTransport(l)) s += d(l, "amount");
            return s;
        }
        if (lines != null && lines.isArray()) {
            for (JsonNode l : lines) {
                if (!isTransport(l)) continue;
                s += strictEq(get(l, "mode"), "pct") ? pctBase * d(l, "value") / 100 : d(l, "value");
            }
        }
        return s;
    }
    /**
     * Transportation of a costing's breakdown in Rs per kg: the sheet's own C. Other cost and D. Landed lines named
     * "Transport..." / "Freight..." + each import group's (other lines x its rate, landed lines in Rs; x its share).
     */
    static double transInr(JsonNode b) {
        if (b == null || !b.isObject()) return 0;
        double s = transOf(b.get("otherResolved"), b.get("otherLines"), d(b, "exWorksCost"))
                 + transOf(b.get("landedResolved"), b.get("landedLines"), d(b, "cifInrPerKg"));
        JsonNode grs = b.get("groupResults");
        if (grs != null && grs.isArray()) {
            for (JsonNode g : grs) {
                if (g == null || !g.isObject()) continue;
                JsonNode p2 = g.get("part2UsageRatio");
                double share = (p2 == null || p2.isNull()) ? 1 : d(g, "part2UsageRatio");
                double gs = transOf(g.get("otherResolved"), null, 0) * d(g, "fxRate") + transOf(g.get("landedResolved"), null, 0);
                s += gs * share;
            }
        }
        return s;
    }

    /** The GHG of a costing worked out now: tab 5's value for the RM code + its conversion + transportation with today's values. */
    static Ghg now(Object rmCode, JsonNode breakdown, RefData ref) {
        Double f = GhgEngine.tab5ForKey(nullish(rmCode) ? "" : str(rmCode), ref);
        GhgEngine.Vals vals = GhgEngine.Vals.master(ref);
        GhgEngine.Power pw = new GhgEngine.Power(GhgEngine.lists(ref).power(), vals);
        double ci = convInr(breakdown), pct = pw.elecPct(), tariff = pw.tariff(""), grid = pw.grid();
        double conv = ci * pct / 100 / tariff * grid;
        double rm = f == null ? 0 : f;
        double ti = transInr(breakdown), spend = vals.used("spend", GhgEngine.SPEND);
        double trans = ti * spend;
        return new Ghg(rm, conv, trans, rm + conv + trans, ci, pct, tariff, grid, ti, spend, false);
    }

    /** A certificate's GHG: as frozen with the submission, else worked out now from its frozen breakdown. */
    static Ghg ofApproval(JsonNode a, RefData ref) {
        JsonNode b = a == null ? null : a.get("breakdownSnapshot");
        JsonNode g = (b != null && b.isObject()) ? b.get("ghg") : null;
        if (g != null && g.isObject() && g.get("total") != null && !g.get("total").isNull()) {
            return new Ghg(d(g, "rm"), d(g, "conv"), d(g, "trans"), d(g, "total"), d(g, "convInr"), d(g, "elecPct"), d(g, "tariff"), d(g, "grid"),
                           d(g, "transInr"), d(g, "spend"), true);
        }
        return now(get(a, "rmCode"), b, ref);
    }

    /** The RM code part of a costing key ("CODE~~SUPPLIER" -> "CODE"). */
    static String code(Object key) {
        String s = nullish(key) ? "" : str(key);
        int i = s.indexOf("~~");
        return i == -1 ? s : s.substring(0, i);
    }

    private static ArrayNode approvals(RefData ref) {
        JsonNode raw = ref.raw("rmt_price_approvals");
        return (raw instanceof ArrayNode a) ? a : F.arrayNode();
    }

    /**
     * The certificate "7. RM Base Rate" shows for a costing line: its latest approved approval (provisionals
     * excluded -- rmtLiveLastApprovalFor), or the newest approved provisional raised on it (rmtLiveCertFor: the
     * last, not struck, certificate). Null when the line has no approved certificate.
     */
    static JsonNode certificateOf(String costKey, RefData ref) {
        JsonNode last = null;
        ArrayNode all = approvals(ref);
        for (JsonNode a : all) {
            if (a == null || !a.isObject()) continue;
            if (strictEq(get(a, "rmCode"), costKey) && strictEq(get(a, "status"), "Approved") && !truthy(get(a, "provisionalFor"))) last = a;
        }
        if (last == null) return null;
        JsonNode best = last;
        double bestSeq = -1;
        for (JsonNode p : all) {
            JsonNode pf = (p != null && p.isObject()) ? p.get("provisionalFor") : null;
            if (pf == null || !pf.isObject() || !strictEq(get(pf, "approvalId"), get(last, "id"))) continue;
            if (!strictEq(get(p, "status"), "Approved")) continue;
            double seq = d(pf, "seq");
            if (seq > bestSeq) { bestSeq = seq; best = p; }
        }
        return best;
    }

    /** "7. RM Base Rate" GHG of a costing line, or null when it has no approved certificate. */
    static Ghg baseRate(String costKey, RefData ref) {
        JsonNode c = certificateOf(costKey, ref);
        return c == null ? null : ofApproval(c, ref);
    }

    /**
     * The "7." GHG for an RM code used on a part sheet: the costing line of that code (plain, or CODE~~SUPPLIER),
     * the first one in the approvals list when the code has several lines; null when none is approved.
     */
    static Double forCode(Object rmCode, RefData ref) {
        String c = code(rmCode).trim();
        if (c.isEmpty()) return null;
        {
            List<String> keys = new ArrayList<>();
            for (JsonNode a : approvals(ref)) {
                if (a == null || !a.isObject()) continue;
                Object k = get(a, "rmCode");
                if (nullish(k) || isEmptyStr(k)) continue;
                String ks = str(k);
                if (!code(ks).equals(c) || keys.contains(ks)) continue;
                keys.add(ks);
            }
            for (String k : keys) {
                Ghg g = baseRate(k, ref);
                if (g != null) return g.total();
            }
            return null;
        }
    }

    /**
     * POST /api/rm/ghg { approvals:[id], keys:[costKey], sheets:[{rmCode, breakdown}] } ->
     *   { approvals:[ghg|null], keys:[{ghg, certId}|null], sheets:[ghg] }.
     */
    static ObjectNode api(JsonNode body, RefData ref) {
        ObjectNode out = F.objectNode();
        ArrayNode all = approvals(ref);
        ArrayNode ao = out.putArray("approvals");
        for (JsonNode id : list(body.get("approvals"))) {
            JsonNode hit = null;
            for (JsonNode a : all) if (a != null && a.isObject() && strictEq(get(a, "id"), JsV.of(id))) { hit = a; break; }
            if (hit == null) ao.addNull(); else ao.add(ofApproval(hit, ref).json());
        }
        ArrayNode ko = out.putArray("keys");
        for (JsonNode k : list(body.get("keys"))) {
            JsonNode c = certificateOf(str(JsV.of(k)), ref);
            if (c == null) { ko.addNull(); continue; }
            ObjectNode o = ko.addObject();
            o.set("ghg", ofApproval(c, ref).json());
            o.set("certId", c.get("id"));
        }
        ArrayNode so = out.putArray("sheets");
        for (JsonNode s : list(body.get("sheets"))) {
            so.add(now(get(s, "rmCode"), s.get("breakdown"), ref).json());
        }
        return out;
    }

    private static ArrayNode list(JsonNode v) {
        return (v instanceof ArrayNode a) ? a : F.arrayNode();
    }
}
