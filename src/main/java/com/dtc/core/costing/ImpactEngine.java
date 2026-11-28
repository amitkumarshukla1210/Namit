package com.dtc.core.costing;

import com.dtc.core.Js;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.text.Collator;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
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
 * STAGE 7 -- impact of an approved price revision, the same rules as the app:
 *
 *   Price move split (plrImpactFor): the move from the line's previous
 *   approved revision A to revision B (Rate B - Rate A), split into Commodity /
 *   Forex / Sourcing / Design -- since V6 head by head, see below.
 *
 *   Product BOM impact (pctBomImpactHtml): old vs new cost per product =
 *   supplier SOB x model mix x BOM quantity x part price, summed over every
 *   line of a grouped request.
 *
 * V6 (Amit, 2026-11-01): the price move split is worked out HEAD BY HEAD
 * (Raw Material, BOP, Process, Packing & Freight, Rejection, Tool, Finance /
 * Overhead / Profit) for the part price certificate, and tab 8's four columns
 * are the column totals of that same table (headSplit) -- the split above is
 * replaced. A's sheet is walked towards B's one change at a time; every step
 * is costed by the Part Cost engine and each head's move in that step goes to
 * the column of its CAUSE (a raw material rise also lifts rejection and
 * profit: those follow the RM):
 *   RM rate          the RM's own split from 7. RM Base Rate between the two
 *                    rates (commodity / forex / sourcing / design of every
 *                    approved RM price revision in between); none -> Commodity
 *   scrap rate, child-part (BOM) cost              -> Commodity
 *   exchange rate of an Import BOP line            -> Forex
 *   Import BOP base price (e.g. 1 USD -> 1.1 USD) and Local BOP price, both
 *                    read from 3. BOP Cost (see the masters below) -> Commodity
 *   Approved BOP price (from 8. Part / Material Rate): the BOP part's own
 *                    tab 8 split between the two dates; none -> Commodity
 *   rates and % : finance / overhead / profit, rejection, tooling cost and
 *                    interest, RM and BOP supplier split (SOB), process rates
 *                    (manual machine / setup / outsource / operator rates,
 *                    inspection and other-operation values), packing manual
 *                    costs and manpower rates               -> Sourcing
 *   everything else: weights, materials, operations, cycle time, operators,
 *                    machines, packing set-up and quantities, BOP / BOM lines
 *                    and quantities, tool life             -> Design
 *   Prices that come from today's masters (Local BOP, MHR, labour, packing
 *   library) are not on the sheet; any move they made between the two
 *   approvals is what remains between the frozen heads and the walk: on the
 *   BOP row -> Commodity (a BOP price), on every other row -> Sourcing (a rate).
 * Each row adds up to (new head - old head) and the columns to Rate B - Rate A.
 */
final class ImpactEngine {
    private ImpactEngine() {}

    private static final JsonNodeFactory F = JsonNodeFactory.instance;

    static class Fail extends RuntimeException {
        Fail(String m) { super(m, null, false, false); }
    }

    private static final Map<String, String> REG_ROWS = Map.of(
            "shouldcost", "pct_should_cost", "rfq", "pct_rfq_cost", "project", "pct_project_cost");

    /** PCT_PRODUCT_COLS */
    static final String[][] PRODUCTS = {
            {"qtyFrontLoader", "Front Loader"}, {"qtyTopLoader", "Top Loader"},
            {"qtyAirConditioner", "Air Conditioner"}, {"qtyRefrigerator", "Refrigerator"},
            {"qtyClothDryer", "Cloth Dryer"}};

    // ===================================================================
    // JavaScript helpers for the plain-object steps
    // ===================================================================

    /** (v || []).forEach: a falsy value is no lines; a value without forEach fails. */
    private static ArrayNode list(JsonNode v) {
        if (v == null || !truthy(JsV.of(v))) return F.arrayNode();
        if (v instanceof ArrayNode a) return a;
        throw new Fail("not a list");
    }

    private static JsonNode field(JsonNode o, String k) {
        return (o != null && o.isObject()) ? o.get(k) : null;
    }

    /** x[key] for any JSON value, as a node (null = undefined) */
    private static JsonNode at(JsonNode x, String key) {
        if (x == null) return null;
        if (x.isObject()) return x.get(key);
        Integer i = index(key);
        if (i != null) {
            if (x.isArray()) return i < x.size() ? x.get(i) : null;
            if (x.isTextual()) return i < x.textValue().length() ? F.textNode(String.valueOf(x.textValue().charAt(i))) : null;
        }
        return null;
    }

    private static Integer index(String key) {
        if (key.isEmpty() || key.length() > 9) return null;
        for (char c : key.toCharArray()) if (c < '0' || c > '9') return null;
        if (key.length() > 1 && key.charAt(0) == '0') return null;
        return Integer.parseInt(key);
    }

    /** (x || [])[i] */
    private static JsonNode at(JsonNode x, int i) {
        if (x == null || !truthy(JsV.of(x))) return null;
        return at(x, String.valueOf(i));
    }

    /** list[value] where value is a JS value (a record's rowIndex) */
    private static JsonNode atValue(ArrayNode list, Object v) {
        String key;
        if (v instanceof Double d) key = Js.numberToString(d);
        else key = str(v);
        return at(list, key);
    }

    private static boolean truthyNode(JsonNode n) {
        return n != null && truthy(JsV.of(n));
    }

    /** k in o: a plain value cannot be asked. */
    private static boolean has(JsonNode o, String k) {
        if (o == null || !o.isContainerNode()) throw new Fail("'in' on a plain value");
        if (o.isObject()) return o.has(k);
        Integer i = index(k);
        return (i != null && i < o.size()) || k.equals("length");
    }

    /** o[k] = v (ignored on anything that is not an object) */
    private static void put(JsonNode o, String k, JsonNode v) {
        if (!(o instanceof ObjectNode on)) return;
        if (v == null) on.remove(k); else on.set(k, v);
    }

    /** pctSameCode(a, b) */
    private static boolean sameCode(Object a, Object b) {
        return Js.trim(str(or(a, ""))).equals(Js.trim(str(or(b, ""))));
    }

    /** Object.keys(o) */
    private static List<String> keys(JsonNode o) {
        List<String> out = new ArrayList<>();
        if (o == null) return out;
        if (o.isObject()) {
            List<String> ints = new ArrayList<>(), rest = new ArrayList<>();
            for (Iterator<String> it = o.fieldNames(); it.hasNext(); ) {
                String k = it.next();
                if (index(k) != null) ints.add(k); else rest.add(k);
            }
            ints.sort((a, b) -> Integer.compare(Integer.parseInt(a), Integer.parseInt(b)));
            out.addAll(ints);
            out.addAll(rest);
        } else if (o.isArray()) {
            for (int i = 0; i < o.size(); i++) out.add(String.valueOf(i));
        } else if (o.isTextual()) {
            for (int i = 0; i < o.textValue().length(); i++) out.add(String.valueOf(i));
        }
        return out;
    }

    private static JsonNode copy(JsonNode v) {
        return v == null ? null : v.deepCopy();
    }

    /** cp(sa, sb, keys) */
    private static void cp(JsonNode sa, JsonNode sb, String... ks) {
        for (String k : ks) if (truthyNode(sb) && has(sb, k)) put(sa, k, sb.get(k));
    }

    private static final String[] RATE_KEYS = {"rate", "scrapRate", "scrapMode", "lastApprDate"};

    // ===================================================================
    // Steps from A's sheet towards B's
    // ===================================================================

    /** pctTakeRmRates(hA, sB): B's prices (not its supplier split) on A's matching lines */
    static void takeRmRates(JsonNode hA, JsonNode sB) {
        ArrayNode ra0 = list(field(hA, "rmRows"));
        for (int i = 0; i < ra0.size(); i++) {
            JsonNode ra = ra0.get(i), rb = at(field(sB, "rmRows"), i);
            if (!truthyNode(rb)) continue;
            if (ra == null || ra.isNull()) throw new Fail("blank RM line");
            if (!sameCode(get(ra, "rmCodeSel"), get(rb, "rmCodeSel"))) continue;
            ArrayNode sas = list(field(ra, "suppliers"));
            for (int j = 0; j < sas.size(); j++) {
                JsonNode sa = sas.get(j), sb = at(field(rb, "suppliers"), j);
                if (!truthyNode(sb)) continue;
                if (sa == null || sa.isNull()) throw new Fail("blank supplier");
                if (sameCode(get(sa, "code"), get(sb, "code"))) cp(sa, sb, RATE_KEYS);
            }
            ArrayNode mas = list(field(ra, "mixes"));
            for (int m = 0; m < mas.size(); m++) {
                JsonNode ma = mas.get(m), mb = at(field(rb, "mixes"), m);
                if (!truthyNode(mb)) continue;
                if (ma == null || ma.isNull()) throw new Fail("blank mix");
                if (!sameCode(get(ma, "rmCodeSel"), get(mb, "rmCodeSel"))) continue;
                ArrayNode msa = list(field(ma, "suppliers"));
                for (int j = 0; j < msa.size(); j++) {
                    JsonNode sa = msa.get(j), sb = at(field(mb, "suppliers"), j);
                    if (!truthyNode(sb)) continue;
                    if (sa == null || sa.isNull()) throw new Fail("blank supplier");
                    if (sameCode(get(sa, "code"), get(sb, "code"))) cp(sa, sb, RATE_KEYS);
                }
            }
            if (has(rb, "castScrapRate")) put(ra, "castScrapRate", rb.get("castScrapRate"));
        }
        JsonNode wA = field(hA, "wireRm"), wB = field(sB, "wireRm");
        if (truthyNode(wA) && truthyNode(wB)) {
            for (String k : keys(wA)) {
                JsonNode wa = at(wA, k), wb = at(wB, k);
                if (truthyNode(wa) && truthyNode(wb) && sameCode(get(wa, "rmCodeSel"), get(wb, "rmCodeSel"))) cp(wa, wb, RATE_KEYS);
            }
        }
        ArrayNode ba0 = list(field(hA, "bomRows"));
        for (int i = 0; i < ba0.size(); i++) {
            JsonNode ba = ba0.get(i), bb = at(field(sB, "bomRows"), i);
            if (!truthyNode(bb)) continue;
            if (ba == null || ba.isNull()) throw new Fail("blank BOM line");
            if (!sameCode(get(ba, "code"), get(bb, "code"))) continue;
            // A child line's own price: its frozen cost / sheet and any rate it carries.
            for (String k : keys(bb)) {
                JsonNode v = at(bb, k);
                boolean isObj = v == null ? false : (v.isNull() || v.isContainerNode());
                if (k.toLowerCase(Locale.ROOT).endsWith("rate") && v != null && !isObj) put(ba, k, v);
            }
            if (has(bb, "cost")) put(ba, "cost", bb.get("cost"));
            if (truthyNode(field(bb, "sheet"))) put(ba, "sheet", copy(bb.get("sheet")));
        }
    }

    /** pctTakeFx(hA, sB): B's exchange rates on A's imported BOP lines */
    static void takeFx(JsonNode hA, JsonNode sB) {
        ArrayNode ia0 = list(field(hA, "bopImportRows"));
        for (int i = 0; i < ia0.size(); i++) {
            JsonNode ia = ia0.get(i), ib = at(field(sB, "bopImportRows"), i);
            if (!truthyNode(ib)) continue;
            if (ia == null || ia.isNull()) throw new Fail("blank import line");
            if (!sameCode(get(ia, "bopId"), get(ib, "bopId"))) continue;
            for (String k : new String[]{"fxRate", "fxDate"}) if (has(ib, k)) put(ia, k, ib.get(k));
        }
    }

    // ===================================================================
    // Costing a step, approvals, snapshots
    // ===================================================================

    /** Number(x) || 0 */
    private static double zero(double v) {
        return (v == 0 || Double.isNaN(v)) ? 0 : v;
    }

    /** paSnapPart(sn)[k]: a per-kg snapshot read per part (its numbers x net weight) */
    static Object snapPart(JsonNode sn, String k) {
        Object basis = get(sn, "basis");
        if (strictEq(basis, "part")) return get(sn, k);
        double wt = num(or(get(sn, "netWt"), 0.0));
        if (!(wt > 0)) return get(sn, k);
        if (k.equals("netWt")) return wt;
        if (k.equals("basis")) return "part";
        JsonNode v = sn.isObject() ? sn.get(k) : null;
        if (v != null && v.isNumber()) return v.doubleValue() * wt;
        return get(sn, k);
    }

    /** fa ? Number(fa[k] || 0) : fallback */
    private static double snapNum(JsonNode rec, String k, boolean recFallback) {
        JsonNode sn = field(rec, "snap");
        if (truthyNode(sn)) return num(or(snapPart(sn, k), 0.0));
        return recFallback ? num(or(get(rec, k), 0.0)) : Double.NaN;
    }

    /** plrPrevApproved(rec): the line's previous approval (same part + supplier code), by effective date then approval time */
    static JsonNode prevForSplit(JsonNode rec, ArrayNode reg) {
        String k = lineKey(rec), me = order(rec);
        JsonNode best = null;
        for (JsonNode x : reg) {
            if (!truthyNode(x) || x == rec || strictEq(get(x, "id"), get(rec, "id")) || !strictEq(get(x, "status"), "Approved")
                    || !lineKey(x).equals(k)) continue;
            String o = order(x);
            if (o.compareTo(me) < 0 && (best == null || o.compareTo(order(best)) > 0)) best = x;
        }
        return best;
    }

    private static String lineKey(JsonNode x) {
        return Js.trim(str(or(get(x, "partCode"), ""))).toUpperCase(Locale.ROOT) + "~~" + Js.trim(str(or(get(x, "supplierCode"), "")));
    }

    private static String order(JsonNode x) {
        return str(or(get(x, "effectiveDate"), "")) + "|" + str(or(get(x, "approvedOn"), ""));
    }

    /** plrImpactFor(id): the price move split, or null (no earlier approval, or the steps could not be taken) */
    static JsonNode split(JsonNode rec, ArrayNode reg, RefData ref, String register) {
        return split(rec, prevForSplit(rec, reg), reg, ref, register);
    }

    /**
     * V6: the split against a given earlier approval (the one the certificate
     * compares with) -- the column totals of headSplit, with its rows.
     */
    static JsonNode split(JsonNode rec, JsonNode prev, ArrayNode reg, RefData ref, String register) {
        if (prev == null || prev.isNull()) return F.nullNode();
        try {
            return headSplit(prev, rec, reg, ref, register, new HashMap<>(), 0);
        } catch (RuntimeException e) {
            return F.nullNode();
        }
    }

    // ===================================================================
    // V6 -- the split head by head
    // ===================================================================

    /** The heads, in the certificate's order. */
    static final String[] HEADS = {"headMaterial", "headBop", "headProcess", "headPacking", "headRejection", "headTool", "headFinance"};
    static final int H_RM = 0, H_BOP = 1;
    /** Column of a cause. */
    static final int C = 0, FX = 1, S = 2, D = 3;
    static final String[] COLS = {"commodity", "forex", "sourcing", "design"};
    private static final double[] ONLY_C = {1, 0, 0, 0}, ONLY_FX = {0, 1, 0, 0}, ONLY_S = {0, 0, 1, 0}, ONLY_D = {0, 0, 0, 1};

    /** Every head of a sheet costed by the Part Cost engine, or null if it cannot be costed. */
    static double[] costHeads(JsonNode sheet, RefData ref, String register) {
        if (!(sheet instanceof ObjectNode)) return null;
        try {
            ObjectNode r = PartCostEngine.calc((ObjectNode) sheet.deepCopy(), ref, register);
            double[] h = new double[HEADS.length];
            for (int i = 0; i < HEADS.length; i++) {
                JsonNode v = r.get(HEADS[i]);
                h[i] = zero(v == null ? 0 : v.asDouble());
            }
            return h;
        } catch (RuntimeException e) {
            return null;
        }
    }

    /**
     * The heads as frozen with an approval (per part), read exactly as the
     * certificate reads them (paHeadVal): a head the snapshot does not carry is
     * recovered from the older figures it does carry -- Raw Material = RM cost
     * or what is left of the part cost, BOP = bop, Process = totalProcess,
     * Packing = totalOther, Finance = landed + profit -- and Rejection / Tool,
     * which were inside the part cost then, read 0.
     */
    static double[] snapHeads(JsonNode rec) {
        JsonNode sn = field(rec, "snap");
        if (!truthyNode(sn)) return null;
        ObjectNode part = F.objectNode();
        for (String k : keys(sn)) {
            Object v = snapPart(sn, k);
            part.set(k, JsV.toNode(v));
        }
        double[] h = new double[HEADS.length];
        for (int i = 0; i < HEADS.length; i++) {
            JsonNode v = part.get(HEADS[i]);
            if (v != null && !v.isNull()) { h[i] = zero(num(JsV.of(v))); continue; }
            h[i] = switch (HEADS[i]) {
                case "headMaterial" -> zero(FiguresEngine.headMaterial(part).asDouble());
                case "headBop" -> zero(num(or(get(part, "bop"), 0.0)));
                case "headProcess" -> zero(num(or(get(part, "totalProcess"), 0.0)));
                case "headPacking" -> zero(num(or(get(part, "totalOther"), 0.0)));
                case "headFinance" -> zero(num(or(get(part, "landed"), 0.0)) + num(or(get(part, "profit"), 0.0)));
                default -> 0;
            };
        }
        return h;
    }

    /** The working state of one walk: the sheet, its costing, the table. */
    private static final class Walk {
        final ObjectNode sheet;
        RefData ref;
        final String register;
        double[] cur;
        final double[][] m = new double[4][HEADS.length];   // [column][head]
        Walk(ObjectNode sheet, RefData ref, String register) {
            this.sheet = sheet; this.ref = ref; this.register = register;
            this.cur = costHeads(sheet, ref, register);
            if (cur == null) throw new Fail("A cannot be costed");
        }
        /** Cost the sheet as it now stands; each head's move goes to the columns by the shares given. */
        void step(double[] shares) {
            double[] now = costHeads(sheet, ref, register);
            if (now == null) throw new Fail("a step cannot be costed");
            for (int h = 0; h < HEADS.length; h++) {
                double dlt = now[h] - cur[h];
                if (dlt == 0) continue;
                for (int c = 0; c < 4; c++) m[c][h] += dlt * shares[c];
            }
            cur = now;
        }
    }

    // ---- 7. RM Base Rate: an RM's own split between two rates ----

    private static RmImpactEngine.Index rmIndex(RefData ref) {
        return ref.memo("impact.rmIndex", () -> new RmImpactEngine.Index(new RmImpactEngine.Data(ref), false));
    }

    /** The timeline entry in force on a date: the last approved revision dated on or before it. */
    private static int entryOn(List<RmImpactEngine.Entry> tl, Object date) {
        String d = str(or(date, ""));
        if (d.isEmpty()) return -1;
        int at = -1;
        for (int i = 0; i < tl.size(); i++) if (str(or(tl.get(i).date(), "")).compareTo(d) <= 0) at = i;
        return at;
    }

    /** Shares of the four columns from a split (commodity, forex, sourcing, design), or null when it explains nothing. */
    private static double[] sharesOf(double[] s) {
        double t = s[0] + s[1] + s[2] + s[3];
        if (!Double.isFinite(t) || Math.abs(t) < 1e-9) return null;
        return new double[]{s[0] / t, s[1] / t, s[2] / t, s[3] / t};
    }

    /** RM code moved from its rate on dateA to its rate on dateB: the shares of that move, or Commodity. */
    static double[] rmShares(Object rmCode, Object dateA, Object dateB, RefData ref) {
        try {
            if (!truthy(rmCode)) return ONLY_C;
            RmImpactEngine.Index idx = rmIndex(ref);
            List<RmImpactEngine.Entry> tl = RmImpactEngine.timeline(rmCode, idx);
            int a = entryOn(tl, dateA), b = entryOn(tl, dateB);
            if (a < 0 || b < 0 || a == b) return ONLY_C;
            double[] sum = new double[4];
            int lo = Math.min(a, b), hi = Math.max(a, b), sign = b > a ? 1 : -1;
            for (int k = lo + 1; k <= hi; k++) {
                double[] st = RmImpactEngine.step(tl.get(k - 1), tl.get(k), idx);
                for (int c = 0; c < 4; c++) sum[c] += sign * st[c];
            }
            double[] sh = sharesOf(sum);
            return sh == null ? ONLY_C : sh;
        } catch (RuntimeException e) {
            return ONLY_C;
        }
    }

    // ---- 8. Part / Material Rate: an Approved BOP part's own split between two dates ----

    private static String order(JsonNode x, boolean effOnly) {
        return effOnly ? str(or(get(x, "effectiveDate"), get(x, "approvedOn"))) : order(x);
    }

    /** The register as of: approvals in force on a date (effective date on or before it), per Approved BOP key. */
    private static RefData asOf(RefData ref, String register, ArrayNode reg, String dateA, String dateB, java.util.Set<String> keysOnB) {
        ArrayNode cut = F.arrayNode();
        for (JsonNode x : reg) {
            if (!truthyNode(x)) continue;
            if (!strictEq(get(x, "status"), "Approved")) { cut.add(x); continue; }
            String lim = keysOnB.contains(hitKey(x)) ? dateB : dateA;
            if (order(x, true).compareTo(lim) <= 0) cut.add(x);
        }
        Map<String, JsonNode> lists = new HashMap<>();
        for (String k : RefData.KEYS) { JsonNode v = ref.raw(k); if (v != null) lists.put(k, v); }
        lists.put(BopBomEngine.approvalsKey(register), cut);
        return new RefData(lists);
    }

    /** The key an Approved BOP line uses for a part (bopApprovedSource) */
    private static String hitKey(JsonNode x) {
        return String.join("~~", str(or(get(x, "supplierCode"), "")), str(or(get(x, "supplier"), "")),
                str(or(get(x, "partCode"), "")), str(or(get(x, "partName"), "")));
    }

    /** The BOP part's move between the two dates, split as its own tab 8 columns; null = Commodity. */
    private static double[] bopShares(String key, String dateA, String dateB, ArrayNode reg, RefData ref, String register,
                                      Map<String, JsonNode> memo, int depth) {
        if (depth > 4 || dateA.equals(dateB)) return null;
        double[] sum = new double[4];
        boolean any = false;
        String lo = dateA.compareTo(dateB) < 0 ? dateA : dateB, hi = dateA.compareTo(dateB) < 0 ? dateB : dateA;
        int sign = dateA.compareTo(dateB) < 0 ? 1 : -1;
        for (JsonNode x : reg) {
            if (!truthyNode(x) || !strictEq(get(x, "status"), "Approved") || !hitKey(x).equals(key)) continue;
            String o = order(x, true);
            if (o.compareTo(lo) <= 0 || o.compareTo(hi) > 0) continue;
            String id = str(get(x, "id"));
            JsonNode sp = memo.get(id);
            if (sp == null) {
                JsonNode prev = prevForSplit(x, reg);
                try { sp = prev == null ? F.nullNode() : headSplit(prev, x, reg, ref, register, memo, depth + 1); }
                catch (RuntimeException e) { sp = F.nullNode(); }
                memo.put(id, sp);
            }
            if (sp.isNull() || !sp.path("ok").asBoolean(false)) continue;
            any = true;
            for (int c = 0; c < 4; c++) sum[c] += sign * sp.path(COLS[c]).asDouble(0);
        }
        return any ? sharesOf(sum) : null;
    }

    // ---- copying B's values onto A's sheet ----

    private static boolean sameAt(JsonNode a, JsonNode b, String... ks) {
        if (!truthyNode(a) || !truthyNode(b)) return false;
        for (String k : ks) if (!sameCode(get(a, k), get(b, k))) return false;
        return true;
    }

    private static final String[] PROC_RATES = {"manualRate", "setupManualRate", "manualMainCost", "ratePerPc", "ratePerKg"};
    private static final String[] PROC_TOP = {"inspectionCost", "inspectionMode", "inspectionValue", "pmBase", "pmCost", "pmMode",
            "pmValue", "mode", "modeValue"};

    /** Process rates (Sourcing): each line's typed rates, its operators' typed rates, the inspection / other-operation values. */
    static void takeProcessRates(ObjectNode hA, JsonNode sB) {
        JsonNode pa = field(hA, "process"), pb = field(sB, "process");
        if (!(pa instanceof ObjectNode pao) || !truthyNode(pb)) return;
        for (String k : PROC_TOP) if (has(pb, k)) put(pao, k, pb.get(k));
        for (String t : new String[]{"standard", "special", "outsource"}) {
            JsonNode la = field(pa, t), lb = field(pb, t);
            if (!(la instanceof ArrayNode laa) || !(lb instanceof ArrayNode lba)) continue;
            for (int i = 0; i < laa.size() && i < lba.size(); i++) {
                JsonNode a = laa.get(i), b = lba.get(i);
                boolean same = t.equals("outsource") ? sameAt(a, b, "desc") : sameAt(a, b, "processName", "mhrId");
                if (!same) continue;
                for (String k : PROC_RATES) if (has(b, k)) put(a, k, b.get(k));
                for (String ok : new String[]{"operators", "setupOperators"}) {
                    JsonNode oa = field(a, ok), ob = field(b, ok);
                    if (!(oa instanceof ArrayNode oaa) || !(ob instanceof ArrayNode oba)) continue;
                    for (int j = 0; j < oaa.size() && j < oba.size(); j++)
                        if (sameAt(oaa.get(j), oba.get(j), "labourId", "skillCategory") && has(oba.get(j), "manualRate"))
                            put(oaa.get(j), "manualRate", oba.get(j).get("manualRate"));
                }
            }
        }
    }

    /** Packing rates (Sourcing): the typed (manual) costs and the manpower's typed rates. */
    static void takePackingRates(ObjectNode hA, JsonNode sB) {
        for (String pk : new String[]{"packing", "packing2"}) {
            JsonNode a = field(hA, pk), b = field(sB, pk);
            if (!(a instanceof ObjectNode) || !truthyNode(b)) continue;
            for (String k : keys(b)) if (k.endsWith("ManualCost") || k.endsWith("ManualDesc")) put(a, k, b.get(k));
            JsonNode ma = field(a, "manpower"), mb = field(b, "manpower");
            if (ma instanceof ArrayNode maa && mb instanceof ArrayNode mba)
                for (int j = 0; j < maa.size() && j < mba.size(); j++)
                    if (sameAt(maa.get(j), mba.get(j), "labourId", "skillCategory") && has(mba.get(j), "manualRate"))
                        put(maa.get(j), "manualRate", mba.get(j).get("manualRate"));
        }
    }

    /** Tooling cost and interest (Sourcing) on the same tool. */
    static void takeToolRates(ObjectNode hA, JsonNode sB) {
        JsonNode ta = field(hA, "tools"), tb = field(sB, "tools");
        if (!(ta instanceof ArrayNode taa) || !(tb instanceof ArrayNode tba)) return;
        for (int i = 0; i < taa.size() && i < tba.size(); i++)
            if (sameAt(taa.get(i), tba.get(i), "name"))
                for (String k : new String[]{"cost", "interestPct"}) if (has(tba.get(i), k)) put(taa.get(i), k, tba.get(i).get(k));
    }

    /** Supplier split (Sourcing): RM suppliers' SOB (as before), BOP lines' SOB on the same line. */
    static void takeSob(ObjectNode hA, JsonNode sB) {
        ArrayNode ra0 = list(field(hA, "rmRows"));
        for (int i = 0; i < ra0.size(); i++) {
            JsonNode ra = ra0.get(i), rb = at(field(sB, "rmRows"), i);
            if (!truthyNode(rb) || !truthyNode(ra) || !sameCode(get(ra, "rmCodeSel"), get(rb, "rmCodeSel"))) continue;
            if (truthyNode(field(rb, "suppliers"))) put(ra, "suppliers", copy(rb.get("suppliers")));
            ArrayNode mas = list(field(ra, "mixes"));
            for (int m = 0; m < mas.size(); m++) {
                JsonNode ma = mas.get(m), mb = at(field(rb, "mixes"), m);
                if (truthyNode(ma) && truthyNode(mb) && sameCode(get(ma, "rmCodeSel"), get(mb, "rmCodeSel")) && truthyNode(field(mb, "suppliers")))
                    put(ma, "suppliers", copy(mb.get("suppliers")));
            }
        }
        for (String t : new String[]{"bopRows", "bopImportRows"}) {
            ArrayNode la = list(field(hA, t));
            for (int i = 0; i < la.size(); i++) {
                JsonNode a = la.get(i), b = at(field(sB, t), i);
                if (sameAt(a, b, "bopId") && has(b, "sob")) put(a, "sob", b.get("sob"));
            }
        }
        ArrayNode aa = list(field(hA, "bopApprovedRows"));
        for (int i = 0; i < aa.size(); i++) {
            JsonNode a = aa.get(i), b = at(field(sB, "bopApprovedRows"), i);
            if (sameAt(a, b, "key") && has(b, "sob")) put(a, "sob", b.get("sob"));
        }
    }

    /** A rounding leftover of the steps (under a millionth of a rupee) is shown as 0, never as -0.00. */
    static double tidy(double v) {
        return Math.abs(v) < 1e-6 ? 0 : v;
    }

    /** The walk: every head's move from approval A to approval B, by cause. */
    static ObjectNode headSplit(JsonNode recA, JsonNode recB, ArrayNode reg, RefData ref, String register,
                                Map<String, JsonNode> memo, int depth) {
        double[] oldH = snapHeads(recA), newH = snapHeads(recB);
        double rateA = snapNum(recA, "finalCost", true), rateB = snapNum(recB, "finalCost", true);
        JsonNode sA = field(recA, "sheet"), sB = field(recB, "sheet");
        ObjectNode out = F.objectNode();
        out.put("total", rateB - rateA);
        out.put("fromLabel", str(or(get(recA, "revLabel"), "")));
        out.put("fromDate", str(or(get(recA, "effectiveDate"), "")));
        out.put("fromRate", rateA);
        out.put("fromId", JsV.toNode(get(recA, "id")));
        double[][] m = null;
        if (oldH != null && newH != null && sA instanceof ObjectNode && sB instanceof ObjectNode) {
            try { m = walk((ObjectNode) sA, sB, recA, recB, oldH, newH, reg, ref, register, memo, depth); }
            catch (RuntimeException e) { m = null; }
        }
        boolean ok = m != null;
        double[] col = new double[4];
        if (ok) for (int c = 0; c < 4; c++) for (int h = 0; h < HEADS.length; h++) col[c] += m[c][h];
        out.put("commodity", ok ? tidy(col[C]) : 0);
        out.put("forex", ok ? tidy(col[FX]) : 0);
        out.put("sourcing", ok ? tidy(col[S]) : 0);
        // the four always add up to the move (snapshots without heads: the move is Design, as before)
        out.put("design", tidy((rateB - rateA) - (ok ? col[C] + col[FX] + col[S] : 0)));
        out.put("ok", ok);
        if (ok) {
            ArrayNode rows = out.putArray("rows");
            for (int h = 0; h < HEADS.length; h++) {
                ObjectNode r = rows.addObject();
                r.put("head", HEADS[h]);
                r.put("old", oldH[h]);
                for (int c = 0; c < 4; c++) r.put(COLS[c], tidy(m[c][h]));
                r.put("final", newH[h]);
            }
        }
        return out;
    }

    private static double[][] walk(ObjectNode sA, JsonNode sB, JsonNode recA, JsonNode recB, double[] oldH, double[] newH,
                                   ArrayNode reg, RefData ref, String register, Map<String, JsonNode> memo, int depth) {
        String dA = order(recA, true), dB = order(recB, true);
        RefData refA = asOf(ref, register, reg, dA, dB, java.util.Set.of());
        Walk w = new Walk(sA.deepCopy(), refA, register);
        ObjectNode h = w.sheet;
        double[] start = w.cur.clone();

        // 1. RM rates, one supplier line at a time, each by its RM's own split
        ArrayNode ra0 = list(field(h, "rmRows"));
        for (int i = 0; i < ra0.size(); i++) {
            JsonNode ra = ra0.get(i), rb = at(field(sB, "rmRows"), i);
            if (!truthyNode(rb) || !truthyNode(ra) || !sameCode(get(ra, "rmCodeSel"), get(rb, "rmCodeSel"))) continue;
            List<JsonNode[]> pairs = new ArrayList<>();   // [supplier A, supplier B, rm code holder]
            ArrayNode sas = list(field(ra, "suppliers"));
            for (int j = 0; j < sas.size(); j++) {
                JsonNode sa = sas.get(j), sb = at(field(rb, "suppliers"), j);
                if (truthyNode(sa) && truthyNode(sb) && sameCode(get(sa, "code"), get(sb, "code"))) pairs.add(new JsonNode[]{sa, sb, ra});
            }
            ArrayNode mas = list(field(ra, "mixes"));
            for (int k = 0; k < mas.size(); k++) {
                JsonNode ma = mas.get(k), mb = at(field(rb, "mixes"), k);
                if (!truthyNode(ma) || !truthyNode(mb) || !sameCode(get(ma, "rmCodeSel"), get(mb, "rmCodeSel"))) continue;
                ArrayNode msa = list(field(ma, "suppliers"));
                for (int j = 0; j < msa.size(); j++) {
                    JsonNode sa = msa.get(j), sb = at(field(mb, "suppliers"), j);
                    if (truthyNode(sa) && truthyNode(sb) && sameCode(get(sa, "code"), get(sb, "code"))) pairs.add(new JsonNode[]{sa, sb, ma});
                }
            }
            for (JsonNode[] p : pairs) {
                Object code = or(get(p[0], "rmCodeSel"), get(p[2], "rmCodeSel"));
                double[] sh = rmShares(code, get(p[0], "lastApprDate"), get(p[1], "lastApprDate"), ref);
                cp(p[0], p[1], "rate", "lastApprDate");
                w.step(sh);
            }
        }
        JsonNode wA = field(h, "wireRm"), wB = field(sB, "wireRm");
        if (truthyNode(wA) && truthyNode(wB)) {
            for (String k : keys(wA)) {
                JsonNode wa = at(wA, k), wb = at(wB, k);
                if (truthyNode(wa) && truthyNode(wb) && sameCode(get(wa, "rmCodeSel"), get(wb, "rmCodeSel"))) {
                    double[] sh = rmShares(get(wa, "rmCodeSel"), get(wa, "lastApprDate"), get(wb, "lastApprDate"), ref);
                    cp(wa, wb, "rate", "lastApprDate");
                    w.step(sh);
                }
            }
        }
        // 2. scrap rates and child-part (BOM) costs -> Commodity (what is left of the old pctTakeRmRates)
        takeRmRates(h, sB);
        w.step(ONLY_C);
        // 3. exchange rates on the Import BOP lines -> Forex
        takeFx(h, sB);
        w.step(ONLY_FX);
        // 4. (Import BOP base price and Local BOP price: read from 3. BOP Cost, not from the sheet -- a move
        //    there is a master move, step 8: BOP row -> Commodity, and what it carries along follows it)
        // 5. Approved BOP prices as of B, one part at a time, each by its own tab 8 split
        java.util.Set<String> onB = new java.util.HashSet<>();
        java.util.LinkedHashSet<String> parts = new java.util.LinkedHashSet<>();
        for (JsonNode r : list(field(h, "bopApprovedRows"))) if (truthyNode(r) && truthy(get(r, "key"))) parts.add(str(get(r, "key")));
        for (String k : parts) {
            onB.add(k);
            w.ref = asOf(ref, register, reg, dA, dB, new java.util.HashSet<>(onB));
            double[] sh = bopShares(k, dA, dB, reg, ref, register, memo, depth);
            w.step(sh == null ? ONLY_C : sh);
        }
        // 6. rates and % -> Sourcing
        for (String k : new String[]{"finance", "rejection"}) if (has(sB, k)) put(h, k, copy(sB.get(k)));
        takeToolRates(h, sB);
        takeSob(h, sB);
        takeProcessRates(h, sB);
        takePackingRates(h, sB);
        w.step(ONLY_S);
        // 7. everything else: B's own sheet, every Approved BOP price as of B -> Design
        ObjectNode full = (ObjectNode) sB.deepCopy();
        h.removeAll();
        h.setAll(full);
        w.ref = asOf(ref, register, reg, dA, dB, allKeys(reg));
        w.step(ONLY_D);
        // 8. what the masters moved (not on the sheet): frozen heads vs the walk. The BOP row's rest is a
        //    BOP price (Commodity); on the other rows, the part that BOP move carries along (process / rejection /
        //    profit worked out as a % of BOP -- knockOnPerBop) follows it to Commodity, and the rest is a rate
        //    (Sourcing).
        double[][] m = w.m;
        double[] rest = new double[HEADS.length];
        for (int hd = 0; hd < HEADS.length; hd++) rest[hd] = (newH[hd] - oldH[hd]) - (w.cur[hd] - start[hd]);
        double[] perBop = Math.abs(rest[H_BOP]) > 1e-9 ? knockOnPerBop(h, w.ref, register) : new double[HEADS.length];
        for (int hd = 0; hd < HEADS.length; hd++) {
            if (hd == H_BOP) { m[C][hd] += rest[hd]; continue; }
            double knock = rest[H_BOP] * perBop[hd];
            m[C][hd] += knock;
            m[S][hd] += rest[hd] - knock;
        }
        return m;
    }

    /**
     * What each other head does per rupee of BOP on this sheet (process worked
     * out on BOM + BOP, rejection / profit on BOP ...): every BOP line's
     * quantity +1% on a copy, each head's move divided by the BOP head's move.
     */
    static double[] knockOnPerBop(ObjectNode sheet, RefData ref, String register) {
        double[] out = new double[HEADS.length];
        double[] before = costHeads(sheet, ref, register);
        ObjectNode probe = sheet.deepCopy();
        for (String t : new String[]{"bopRows", "bopImportRows", "bopApprovedRows"}) {
            JsonNode rows = probe.get(t);
            if (!(rows instanceof ArrayNode ra)) continue;
            for (JsonNode r : ra) if (r instanceof ObjectNode ro && truthy(get(ro, "qty"))) ro.put("qty", num(get(ro, "qty")) * 1.01);
        }
        double[] after = costHeads(probe, ref, register);
        if (before == null || after == null) return out;
        double bop = after[H_BOP] - before[H_BOP];
        if (Math.abs(bop) < 1e-12) return out;
        for (int hd = 0; hd < HEADS.length; hd++) if (hd != H_BOP) out[hd] = (after[hd] - before[hd]) / bop;
        return out;
    }

    private static java.util.Set<String> allKeys(ArrayNode reg) {
        java.util.Set<String> all = new java.util.HashSet<>();
        for (JsonNode x : reg) if (truthyNode(x)) all.add(hitKey(x));
        return all;
    }


    // ===================================================================
    // Product BOM impact
    // ===================================================================

    /** One register's context: its approvals, its costing lines, model mix inputs. */
    static final class Ctx {
        final ArrayNode reg, rows;
        final RefData ref;
        Map<String, Double> byCode, byMachine;
        Map<String, String> machineOf;

        Ctx(ArrayNode reg, RefData ref, String register) {
            this.reg = reg;
            this.ref = ref;
            JsonNode r = ref.raw(REG_ROWS.getOrDefault(register, "pct_should_cost"));
            this.rows = r instanceof ArrayNode a ? a : F.arrayNode();
        }
    }

    /** scRevSeq(r): the line's revisions in order -> [kind, ri] */
    private static List<Object[]> revSeq(JsonNode r) {
        JsonNode cr = field(r, "costRevs"), pr = field(r, "priceRevs");
        int nc = cr instanceof ArrayNode a ? a.size() : 0, np = pr instanceof ArrayNode b ? b.size() : 0;
        List<Object[]> out = new ArrayList<>();
        for (int c = 0; c < Math.max(nc, 1); c++) {
            JsonNode cv = c < nc ? cr.get(c) : null;
            if (cv != null && !cv.isNull()) { metaCheck(r); out.add(new Object[]{"cost", (double) c}); }
            for (int q = 0; q < np; q++) {
                if (underCost(r, q, nc) == c) { metaCheck(r); out.add(new Object[]{"price", (double) q}); }
            }
        }
        return out;
    }

    /** scRevMeta(r, ...) creates the revision's meta on the line: a plain-value revMeta cannot take it. */
    private static void metaCheck(JsonNode r) {
        JsonNode m = field(r, "revMeta");
        if (r == null || !r.isContainerNode()) throw new Fail("line is not an object");
        if (truthyNode(m) && !m.isContainerNode()) throw new Fail("revMeta is not an object");
    }

    /** scUnderCost(r, ri) */
    private static double underCost(JsonNode r, int ri, int nc) {
        JsonNode m = field(r, "revMeta");
        JsonNode mm = truthyNode(m) ? at(m, "priceRevs") : null;
        JsonNode e = truthyNode(mm) ? at(mm, String.valueOf(ri)) : null;
        if (truthyNode(e)) {
            Object uc = get(e, "underCost");
            if (!nullish(uc) && !isEmptyStr(uc)) return num(uc);
        }
        return Math.max(0, Math.min(ri, nc - 1));
    }

    /** paSeqIndex(rec) */
    private static int seqIndex(JsonNode rec, Ctx c) {
        JsonNode r = atValue(c.rows, get(rec, "rowIndex"));
        if (!truthyNode(r)) return -1;
        List<Object[]> seq = revSeq(r);
        for (int i = 0; i < seq.size(); i++) {
            if (strictEq(seq.get(i)[0], get(rec, "kind")) && strictEq(seq.get(i)[1], get(rec, "ri"))) return i;
        }
        return -1;
    }

    private static final Collator COLLATOR = Collator.getInstance(Locale.ROOT);

    /** paPrevApproved(rec): the approval before this one on the same costing line */
    static JsonNode prevForBom(JsonNode rec, Ctx c) {
        int myIdx = seqIndex(rec, c);
        String myEff = str(or(get(rec, "effectiveDate"), ""));
        List<JsonNode> mine = new ArrayList<>();
        for (JsonNode x : c.reg) {
            if (x == null || x.isNull()) throw new Fail("blank approval");
            if (!strictEq(get(x, "rowIndex"), get(rec, "rowIndex")) || !strictEq(get(x, "status"), "Approved")
                    || strictEq(get(x, "id"), get(rec, "id")) || !truthy(get(x, "snap"))) continue;
            int xi = seqIndex(x, c);
            boolean keep = (myIdx >= 0 && xi >= 0) ? xi < myIdx : str(or(get(x, "effectiveDate"), "")).compareTo(myEff) < 0;
            if (keep) mine.add(x);
        }
        jsSort(mine, (a, b) -> {
            int ai = seqIndex(a, c), bi = seqIndex(b, c);
            if (ai >= 0 && bi >= 0) return Integer.compare(ai - bi, 0);
            return Integer.signum(COLLATOR.compare(str(or(get(a, "effectiveDate"), "")), str(or(get(b, "effectiveDate"), ""))));
        });
        return mine.isEmpty() ? null : mine.get(mine.size() - 1);
    }

    /**
     * Array.prototype.sort as the browser (Chrome 141) runs it. With a
     * comparator that is not consistent (this one mixes revision order and
     * dates) the result depends on the algorithm, so it is copied: up to 7
     * items a binary insertion sort; up to 63 one natural run, then binary
     * insertion (TimSort's short path); longer lists Java's own TimSort.
     */
    static <T> void jsSort(List<T> a, java.util.Comparator<T> cmp) {
        int n = a.size();
        if (n < 2) return;
        if (n >= 64) { a.sort(cmp); return; }
        int start = 1;
        if (n > 7) {
            // CountAndMakeRun: the leading ascending (or strictly descending, then reversed) run
            int run = 2;
            boolean desc = cmp.compare(a.get(1), a.get(0)) < 0;
            for (int i = 2; i < n; i++) {
                int o = cmp.compare(a.get(i), a.get(i - 1));
                if (desc ? o >= 0 : o < 0) break;
                run++;
            }
            if (desc) java.util.Collections.reverse(a.subList(0, run));
            start = run;
        }
        for (; start < n; start++) {
            T pivot = a.get(start);
            int left = 0, right = start;
            while (left < right) {
                int mid = left + ((right - left) >> 1);
                if (cmp.compare(pivot, a.get(mid)) < 0) right = mid; else left = mid + 1;
            }
            for (int p = start; p > left; p--) a.set(p, a.get(p - 1));
            a.set(left, pivot);
        }
    }

    /** ypTotals(): yearly plan volume by machine code and by machine */
    private static void planTotals(Ctx c) {
        if (c.byCode != null) return;
        c.byCode = new HashMap<>();
        c.byMachine = new HashMap<>();
        c.machineOf = new HashMap<>();
        JsonNode d = c.ref.raw("pct_year_plan");
        ArrayNode rows = (truthyNode(d) && field(d, "rows") instanceof ArrayNode ra) ? ra : F.arrayNode();
        JsonNode mo = truthyNode(d) && rows.size() > 0 ? field(d, "months") : null;
        ArrayNode months = mo instanceof ArrayNode ma ? ma : F.arrayNode();
        for (JsonNode r : rows) {
            if (r == null || r.isNull()) throw new Fail("blank plan line");
            String code = Js.trim(str(or(get(r, "machineCode"), "")));
            String mach = Js.trim(str(or(get(r, "machine"), "")));
            double sum = 0;
            for (JsonNode m : months) {
                JsonNode rm = field(r, "months");
                Object v0 = truthyNode(rm) ? (Object) JsV.of(at(rm, str(JsV.of(m)))) : 0.0;
                double v = pf(v0);
                if (!Double.isNaN(v)) sum += v;
            }
            if (!code.isEmpty()) {
                Double prev = c.byCode.get(code);
                c.byCode.put(code, ((prev == null || prev == 0 || prev.isNaN()) ? 0 : prev) + sum);
                if (!mach.isEmpty()) c.machineOf.put(code, mach);
            }
            if (!mach.isEmpty()) {
                Double prev = c.byMachine.get(mach);
                c.byMachine.put(mach, ((prev == null || prev == 0 || prev.isNaN()) ? 0 : prev) + sum);
            }
        }
    }

    /** scModelMix(row): the part's model mix % from the machine BOM and the yearly plan, or '' */
    private static Object modelMix(JsonNode row, Ctx c) {
        String code = Js.trim(str(or(get(row, "partCode"), "")));
        if (code.isEmpty()) return "";
        JsonNode mb = c.ref.raw("pct_machine_bom");
        ArrayNode rows = mb instanceof ArrayNode a ? a : F.arrayNode();
        planTotals(c);
        double sum = 0;
        boolean hit = false;
        for (JsonNode m : rows) {
            if (m == null || m.isNull()) throw new Fail("blank machine BOM line");
            if (!Js.trim(str(or(get(m, "partCode"), ""))).equals(code)) continue;
            // mbModelMix(m, t)
            String mc = Js.trim(str(or(get(m, "machineCode"), "")));
            if (mc.isEmpty() || !c.byCode.containsKey(mc)) continue;
            String mach = Js.trim(str(or(get(m, "machine"), "")));
            if (mach.isEmpty()) mach = c.machineOf.getOrDefault(mc, "");
            Double whole = c.byMachine.get(mach);
            if (whole == null || whole == 0 || whole.isNaN()) continue;
            sum += (c.byCode.get(mc) / whole) * 100;
            hit = true;
        }
        return hit ? (Object) sum : "";
    }

    /** scModelMix(row) on its own (Stage J): the part's model mix %, or '' */
    static Object scModelMix(JsonNode row, RefData ref) {
        return modelMix(row, new Ctx(F.arrayNode(), ref, "shouldcost"));
    }

    /** mbModelMix(r): one machine BOM line's share of its machine's yearly plan, in %, or '' (Stage J) */
    static Object mbModelMix(JsonNode r, RefData ref) {
        Ctx c = new Ctx(F.arrayNode(), ref, "shouldcost");
        planTotals(c);
        String code = Js.trim(str(or(get(r, "machineCode"), "")));
        if (code.isEmpty() || !c.byCode.containsKey(code)) return "";
        String mach = Js.trim(str(or(get(r, "machine"), "")));
        if (mach.isEmpty()) mach = c.machineOf.getOrDefault(code, "");
        Double whole = c.byMachine.get(mach);
        if (whole == null || whole == 0 || whole.isNaN()) return "";
        return (c.byCode.get(code) / whole) * 100;
    }

    /** a % that is blank reads as 100; text that is not a number too */
    private static double pct(Object v) {
        if (isEmptyStr(v) || nullish(v)) return 100;
        double n = num(v);
        return Double.isFinite(n) ? n : 100;
    }

    /** pctBomImpactHtml(rec) -- the figures behind the chart */
    static ObjectNode bom(JsonNode rec, Ctx c) {
        ObjectNode out = F.objectNode();
        // paBatchMembers(rec)
        List<JsonNode> mems = new ArrayList<>();
        Object batch = get(rec, "batchId");
        if (!truthy(batch)) mems.add(rec);
        else for (JsonNode x : c.reg) {
            if (x == null || x.isNull()) throw new Fail("blank approval");
            if (strictEq(get(x, "batchId"), batch)) mems.add(x);
        }
        ArrayNode rows = out.putArray("rows");
        out.put("lines", mems.size());
        if (mems.size() > 1) {
            for (String[] p : PRODUCTS) {
                double oldV = 0, newV = 0;
                boolean used = false, anyOld = false;
                for (JsonNode mb : mems) {
                    JsonNode q = field(mb, "qty");
                    JsonNode qty = truthyNode(q) ? q : F.objectNode();
                    double uses = num(JsV.of(at(qty, p[0])));
                    if (uses == 0 || Double.isNaN(uses)) continue;
                    double share = (pct(get(mb, "sob")) / 100) * (pct(get(mb, "modelMix")) / 100);
                    JsonNode pv = prevForBom(mb, c);
                    Double oldP = pv != null && truthyNode(field(pv, "snap")) ? (Double) snapNum(pv, "finalCost", false) : null;
                    double newP = snapNum(mb, "finalCost", true);
                    used = true;
                    if (oldP != null) { oldV += share * uses * oldP; anyOld = true; }
                    newV += share * uses * newP;
                }
                if (used) {
                    ObjectNode r = rows.addObject();
                    r.put("label", p[1]); r.put("oldV", oldV); r.put("newV", newV); r.put("anyOld", anyOld);
                }
            }
            return out;
        }
        Object sob = get(rec, "sob"), mix = get(rec, "modelMix");
        JsonNode qty = field(rec, "qty");
        if (nullish(sob) || nullish(mix) || !truthyNode(qty)) {      // older submissions
            JsonNode row = atValue(c.rows, get(rec, "rowIndex"));
            if (truthyNode(row)) {
                if (nullish(sob)) sob = get(row, "sob");
                if (nullish(mix)) mix = modelMix(row, c);
                if (!truthyNode(qty)) {
                    ObjectNode q = F.objectNode();
                    for (String[] p : PRODUCTS) q.put(p[0], zero(num(get(row, p[0]))));
                    qty = q;
                }
            }
        }
        if (!truthyNode(qty)) qty = F.objectNode();
        double share = (pct(sob) / 100) * (pct(mix) / 100);
        JsonNode prev = prevForBom(rec, c);
        Double oldP = (prev != null && truthyNode(field(prev, "snap"))) ? (Double) snapNum(prev, "finalCost", false) : null;
        double newP = snapNum(rec, "finalCost", true);
        for (String[] p : PRODUCTS) {
            double uses = num(JsV.of(at(qty, p[0])));
            if (!(uses > 0)) continue;
            ObjectNode r = rows.addObject();
            r.put("label", p[1]);
            r.put("oldV", oldP == null ? 0 : share * uses * oldP);
            r.put("newV", share * uses * newP);
        }
        out.put("sob", pct(sob));
        out.put("modelMix", pct(mix));
        out.put("share", share);
        if (oldP == null) out.putNull("oldPrice"); else out.put("oldPrice", oldP);
        out.put("newPrice", newP);
        return out;
    }

    // ===================================================================
    // The whole register
    // ===================================================================

    /** For every approval on the register (or the ids asked for): its price move split and product impact. */
    static ArrayNode forRegister(RefData ref, String register, List<Object> ids) {
        return forRegister(ref, register, ids, "both");
    }

    /** what: "both", or only the price move "split", or only the product "bom" impact (the page asks for the one it shows). */
    static ArrayNode forRegister(RefData ref, String register, List<Object> ids, String what) {
        return forRegister(ref, register, ids, what, null);
    }

    /**
     * V6: prevIds (same order as ids) names the earlier approval each split is
     * taken against -- the one the certificate compares with (null = none, so
     * no split). Without prevIds: the line's previous approval, as before.
     */
    static ArrayNode forRegister(RefData ref, String register, List<Object> ids, String what, List<Object> prevIds) {
        boolean doSplit = !what.equals("bom"), doBom = !what.equals("split");
        JsonNode raw = ref.raw(BopBomEngine.approvalsKey(register));
        ArrayNode reg = raw instanceof ArrayNode a ? a : F.arrayNode();
        Ctx c = new Ctx(reg, ref, register);
        ArrayNode out = F.arrayNode();
        List<Object> want = ids;
        if (want == null) {
            want = new ArrayList<>();
            for (JsonNode x : reg) if (truthyNode(x)) want.add(get(x, "id"));
        }
        Map<String, JsonNode> memo = new HashMap<>();
        for (int wi = 0; wi < want.size(); wi++) {
            Object id = want.get(wi);
            ObjectNode r = out.addObject();
            r.set("id", id instanceof Double d ? F.numberNode(d) : id instanceof String s ? F.textNode(s) : F.nullNode());
            JsonNode rec = null;
            for (JsonNode x : reg) if (truthyNode(x) && strictEq(get(x, "id"), id)) { rec = x; break; }
            if (rec == null) { r.putNull("split"); r.putNull("bom"); continue; }
            if (doSplit) {
                JsonNode prev;
                if (prevIds == null) prev = prevForSplit(rec, reg);
                else {
                    Object pid = wi < prevIds.size() ? prevIds.get(wi) : null;
                    prev = null;
                    if (!nullish(pid)) for (JsonNode x : reg) if (truthyNode(x) && strictEq(get(x, "id"), pid) && strictEq(get(x, "status"), "Approved")) { prev = x; break; }
                }
                JsonNode sp;
                if (prev == null) sp = F.nullNode();
                else { try { sp = headSplit(prev, rec, reg, ref, register, memo, 0); } catch (RuntimeException e) { sp = F.nullNode(); } }
                r.set("split", sp);
            }
            if (doBom) {
                try {
                    r.set("bom", bom(rec, c));
                } catch (RuntimeException e) {
                    ObjectNode err = r.putObject("bom");
                    err.put("error", "the product impact cannot be worked out for this approval");
                }
            }
        }
        return out;
    }
}
