package com.dtc.core.costing;

import com.dtc.core.Js;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static com.dtc.core.costing.JsV.UNDEF;
import static com.dtc.core.costing.JsV.add;
import static com.dtc.core.costing.JsV.arr;
import static com.dtc.core.costing.JsV.get;
import static com.dtc.core.costing.JsV.isEmptyStr;
import static com.dtc.core.costing.JsV.node;
import static com.dtc.core.costing.JsV.nullish;
import static com.dtc.core.costing.JsV.num;
import static com.dtc.core.costing.JsV.or;
import static com.dtc.core.costing.JsV.pf;
import static com.dtc.core.costing.JsV.pf0;
import static com.dtc.core.costing.JsV.strictEq;
import static com.dtc.core.costing.JsV.truthy;

/**
 * Part Cost engine -- the costing sheet's formulas ("4. Should / Running
 * Costing" calcAll()), rewritten in Java.
 *
 * STAGE 1 (this file): Raw Material cost -- every RM line's gross / net /
 * scrap weights, the SOB-weighted RM and scrap rates, castings priced off the
 * melt, wire harness core / branch lines, the part's net weight and the
 * net-weight-weighted scrap rate the Rejection section uses.
 *
 * Every formula follows the browser engine line for line, including how it
 * treats a blank or text value, so the result is the same to the last digit.
 * The browser's function names are noted beside each piece for the auditor.
 */
public final class PartCostEngine {
    private static final JsonNodeFactory F = JsonNodeFactory.instance;

    /** Engine input could not be costed (the browser engine would stop with an error too). */
    public static final class CalcError extends RuntimeException {
        public CalcError(String m) {
            super(m);
        }
    }

    // ===================================================================
    // Sheet preparation -- normalizeRmRows(), normalizeWireHarness(), group
    // ===================================================================

    /** makeBlankRmRow().shape */
    private static ObjectNode blankShape() {
        ObjectNode s = F.objectNode();
        s.put("type", "fixed");
        for (String k : List.of("a", "l", "w", "h", "d", "od", "idd", "t", "fixedWt")) s.put(k, 0);
        s.put("partsPerSheet", 1);
        s.put("cavity", 1);
        return s;
    }

    private static ObjectNode blankRmRow() {
        ObjectNode r = F.objectNode();
        r.put("materialId", "");
        r.set("shape", blankShape());
        r.put("netWt", 0);
        r.put("scrapRecoveryPct", 100);
        return r;
    }

    private static ObjectNode supplier(int sob, boolean full) {
        ObjectNode s = F.objectNode();
        s.put("name", "");
        s.put("code", "");
        s.put("sob", sob);
        s.put("rate", "");
        if (full) {
            s.put("scrapRate", "");
            s.put("lastApprDate", "");
            s.put("dateEdited", false);
        }
        return s;
    }

    private static boolean isJsNumber(JsonNode n) {
        return n != null && n.isNumber();
    }

    /** normalizeRmRows(): fills the defaults every RM line is costed with. */
    static void normalizeRmRows(ObjectNode pc) {
        JsonNode rows = pc.get("rmRows");
        if (!(rows instanceof ArrayNode list)) return;
        ArrayNode out = F.arrayNode();
        for (JsonNode r0 : list) {
            ObjectNode row;
            if (!truthy(JsV.of(r0))) row = F.objectNode();
            else if (r0 instanceof ObjectNode o) row = o;
            else throw new CalcError("An RM line is not a row");
            JsonNode shape = row.get("shape");
            if (!(shape instanceof ObjectNode) || !truthy(get(shape, "type"))) {
                row.set("shape", blankShape());
            }
            ObjectNode s = (ObjectNode) row.get("shape");
            Object type = get(s, "type");
            if (strictEq(type, "cube") || strictEq(type, "cuboid")) s.put("type", "fixed");
            if (get(s, "castGross") == UNDEF) {
                s.put("castGross", 0); s.put("castBop", 0); s.put("castFg", 0);
                s.put("lossPct", 0); s.put("lossBasis", "gross");
            }
            if (get(s, "castNetWithBop") == UNDEF) {
                s.put("castNetWithBop", pf0(get(s, "castFg")) + pf0(get(s, "castBop")));
            }
            JsonNode mixes = row.get("mixes");
            if (!(mixes instanceof ArrayNode ma) || ma.isEmpty()) {
                ArrayNode m = F.arrayNode();
                ObjectNode mx = F.objectNode();
                mx.put("materialId", "");
                mx.put("ratio", 100);
                mx.set("suppliers", F.arrayNode().add(supplier(100, false)));
                m.add(mx);
                row.set("mixes", m);
            }
            for (JsonNode mx : (ArrayNode) row.get("mixes")) {
                if (!(mx instanceof ObjectNode mxo)) throw new CalcError("A melt mix line is not a row");
                JsonNode sps = mxo.get("suppliers");
                if (!(sps instanceof ArrayNode sa) || sa.isEmpty()) mxo.set("suppliers", F.arrayNode().add(supplier(100, false)));
            }
            if (get(row, "castScrapRate") == UNDEF) row.put("castScrapRate", "");
            if (!isJsNumber(row.get("netWt"))) row.put("netWt", 0);
            if (!isJsNumber(row.get("scrapRecoveryPct"))) row.put("scrapRecoveryPct", 100);
            if (!isJsNumber(row.get("numPerUnit"))) row.put("numPerUnit", 1);
            if (get(row, "densitySel") == UNDEF) row.put("densitySel", "");
            JsonNode sups = row.get("suppliers");
            if (!(sups instanceof ArrayNode sa2) || sa2.isEmpty()) {
                row.set("suppliers", F.arrayNode().add(supplier(100, true)).add(supplier(0, true)).add(supplier(0, true)));
            }
            out.add(row);
        }
        if (out.isEmpty()) out.add(blankRmRow());
        pc.set("rmRows", out);
    }

    /** normalizeWireHarness() */
    static void normalizeWireHarness(ObjectNode pc) {
        JsonNode wh = pc.get("wireHarness");
        if (!(wh instanceof ObjectNode)) {
            ObjectNode n = F.objectNode();
            n.put("enabled", false);
            n.set("coreRows", F.arrayNode());
            n.set("branchRows", F.arrayNode());
            pc.set("wireHarness", n);
            return;
        }
        ObjectNode w = (ObjectNode) wh;
        if (!(w.get("coreRows") instanceof ArrayNode)) w.set("coreRows", F.arrayNode());
        if (!(w.get("branchRows") instanceof ArrayNode)) w.set("branchRows", F.arrayNode());
    }

    /** The sheet's group as the Group box shows it ("1", "3", "6", "7", ...). */
    static String group(ObjectNode pc) {
        Object g = get(pc, "group");
        if (nullish(g) || isEmptyStr(g)) return "";
        return JsV.str(g);
    }

    // ===================================================================
    // Lookups
    // ===================================================================

    /** list.find(x => x[field] === value) */
    private static JsonNode find(ArrayNode list, String field, Object value) {
        for (JsonNode x : list) {
            if (x == null || x.isNull()) throw new CalcError("A blank row in a master list");
            if (strictEq(get(x, field), value)) return x;
        }
        return null;
    }

    /** pctDensityFor(code, name) -- density from the RM registers. */
    static Object densityFor(RefData ref, Object code0, Object name0) {
        if (!(code0 instanceof String) || !(name0 instanceof String)) throw new CalcError("RM code / name is not text");
        String code = Js.trim((String) code0);
        List<RefData.LiveRm> rows = ref.liveRm();
        for (RefData.LiveRm r : rows) {
            if (r.rmCode().equals(code) && !isEmptyStr(r.density()) && !nullish(r.density())) return r.density();
        }
        String wanted = Js.trim((String) name0);
        if (wanted.isEmpty()) {
            for (RefData.LiveRm r : rows) {
                if (r.rmCode().equals(code)) { wanted = r.name(); break; }
            }
        }
        if (!wanted.isEmpty()) {
            for (RefData.LiveRm r : rows) {
                if (r.name().equals(wanted) && !isEmptyStr(r.density()) && !nullish(r.density())) return r.density();
            }
        }
        String grp = code.length() > 6 ? code.substring(0, 6) : code;
        if (grp.length() == 6) {
            for (RefData.LiveRm r : rows) {
                String rg = r.rmCode().length() > 6 ? r.rmCode().substring(0, 6) : r.rmCode();
                if (rg.equals(grp) && !isEmptyStr(r.density()) && !nullish(r.density())) return r.density();
            }
        }
        return "";
    }

    // ===================================================================
    // Weights and rates
    // ===================================================================

    /** castWeights(row) -- one shot off the die, divided by the cavities. */
    static Map<String, Double> castWeights(JsonNode row) {
        JsonNode s0 = node(row, "shape");
        JsonNode s = s0 == null ? F.objectNode() : s0;
        double gr = pf0(get(s, "castGross")), bp = pf0(get(s, "castBop"));
        double netWithBop = pf0(get(s, "castNetWithBop"));
        double grossRm = Math.max(gr - bp, 0);
        double b = Math.max(netWithBop - bp, 0);
        double gate = Math.max(grossRm - b, 0);
        Object basis = get(s, "lossBasis");
        double basisWt = strictEq(basis, "net") ? b : strictEq(basis, "gate") ? gate : grossRm;
        double lossWt = basisWt * (pf0(get(s, "lossPct")) / 100);
        double cavRaw = pf(get(s, "cavity"));
        double cav = (Double.isFinite(cavRaw) && cavRaw > 0) ? cavRaw : 1;
        Map<String, Double> out = new LinkedHashMap<>();
        out.put("cavity", cav);
        out.put("netWithBop", netWithBop / cav);
        out.put("grossRm", grossRm / cav);
        out.put("netRm", b / cav);
        out.put("gate", gate / cav);
        out.put("lossWt", lossWt / cav);
        out.put("totalWt", (grossRm + lossWt) / cav);
        return out;
    }

    /** computeGrossWeightKg(shape, density) -- a JS value (a typed fixed weight is returned as typed). */
    static Object grossWeightKg(JsonNode s, Object density) {
        Object t = get(s, "type");
        if (strictEq(t, "fixed")) return or(get(s, "fixedWt"), 0.0);
        if (strictEq(t, "casting")) return castWeights(wrapShape(s)).get("totalWt");
        double pi = Math.PI;
        double vol = 0;
        if (strictEq(t, "cube")) vol = pow(n0(s, "a"), 3);
        else if (strictEq(t, "cuboid")) vol = n0(s, "l") * n0(s, "w") * n0(s, "h");
        else if (strictEq(t, "cylinder")) vol = pi * pow(n0(s, "d") / 2, 2) * n0(s, "h");
        else if (strictEq(t, "sphere")) vol = (4.0 / 3) * pi * pow(n0(s, "d") / 2, 3);
        else if (strictEq(t, "tube")) vol = pi * (pow(n0(s, "od") / 2, 2) - pow(n0(s, "idd") / 2, 2)) * n0(s, "h");
        else if (strictEq(t, "sheet")) vol = n0(s, "l") * n0(s, "w") * n0(s, "t");
        double volCm3 = vol / 1000;
        double wtGrams = volCm3 * num(or(density, 0.0));
        double kg = wtGrams / 1000;
        if (strictEq(t, "sheet")) {
            double pps = pf(get(s, "partsPerSheet"));
            if (Double.isFinite(pps) && pps > 0) kg = kg / pps;
        }
        return kg;
    }

    /**
     * Math.pow(x, n) for the whole-number powers the shapes use (squares, cubes):
     * the exact power, rounded once to the nearest number. Browsers do not all
     * agree here -- Chrome 141 and Node 22 give different last digits for
     * about 5% of cubes -- so the server uses the exact value. It matches
     * current Chrome on 99.9% of cubes and every square, and where they differ
     * it is in the last binary digit (about 1 part in 10^16).
     */
    static double pow(double x, int n) {
        if (Double.isNaN(x) || Double.isInfinite(x) || x == 0) return Math.pow(x, n);
        return new java.math.BigDecimal(x).pow(n).doubleValue();
    }

    private static JsonNode wrapShape(JsonNode s) {
        ObjectNode r = F.objectNode();
        r.set("shape", s);
        return r;
    }

    /** (s.x || 0) used in arithmetic */
    private static double n0(JsonNode s, String f) {
        return num(or(get(s, f), 0.0));
    }

    /** pctScrapRateOf(sp, fallbackRate, fallbackScrap) */
    static Object scrapRateOf(JsonNode sp, Object fallbackRate, Object fallbackScrap) {
        if (sp == null || !truthy(JsV.of(sp))) return or(fallbackScrap, 0.0);
        Object raw = get(sp, "scrapRate");
        if (isEmptyStr(raw) || nullish(raw)) return nullish(fallbackScrap) ? (Object) 0.0 : fallbackScrap;
        double v = pf0(raw);
        if (!strictEq(get(sp, "scrapMode"), "pct")) return v;
        Object rate = get(sp, "rate");
        double base = (isEmptyStr(rate) || nullish(rate)) ? num(or(fallbackRate, 0.0)) : pf0(rate);
        return base * v / 100;
    }

    /** rmEffectiveRates(row, mat): SOB-weighted RM rate and scrap rate (JS values). */
    static Object[] effectiveRates(JsonNode row, JsonNode mat) {
        Object mR = mat != null ? or(get(mat, "rate"), 0.0) : (Object) 0.0;
        Object mS = mat != null ? or(get(mat, "scrapRate"), 0.0) : (Object) 0.0;
        double sobSum = 0, rateW = 0, scrapW = 0;
        for (JsonNode sp : arr(row, "suppliers")) {
            double sb = pf0(get(sp, "sob"));
            if (sb == 0) continue;
            Object rate = get(sp, "rate");
            Object r = (isEmptyStr(rate) || nullish(rate)) ? mR : (Object) pf0(rate);
            Object sc = scrapRateOf(sp, r, mS);
            sobSum += sb;
            rateW += sb * num(r);
            scrapW += sb * num(sc);
        }
        return sobSum != 0 ? new Object[]{rateW / sobSum, scrapW / sobSum} : new Object[]{mR, mS};
    }

    @FunctionalInterface
    interface MeltValue {
        Object of(JsonNode sp, Object rate);
    }

    /** castMeltSum(row, materials, valueOf): SUM( SOB% x Mix Ratio% x value ). */
    static double meltSum(JsonNode row, ArrayNode materials, MeltValue valueOf) {
        double acc = 0;
        for (JsonNode mx : arr(row, "mixes")) {
            double ratio = pf0(get(mx, "ratio")) / 100;
            if (ratio == 0) continue;
            JsonNode mat = find(materials, "id", get(mx, "materialId"));
            Object fallback = mat != null ? or(get(mat, "rate"), 0.0) : (Object) 0.0;
            for (JsonNode sp : arr(mx, "suppliers")) {
                double sob = pf0(get(sp, "sob")) / 100;
                if (sob == 0) continue;
                Object rate0 = get(sp, "rate");
                Object rate = (isEmptyStr(rate0) || nullish(rate0)) ? fallback : (Object) pf0(rate0);
                acc += sob * ratio * num(valueOf.of(sp, rate));
            }
        }
        return acc;
    }

    /** pctSyncMeltScrapRate(row): the melt's blended scrap rate, kept on the line. */
    static void syncMeltScrapRate(ObjectNode row, ArrayNode materials) {
        if (truthy(get(row, "castScrapEdited"))) return;
        double v = meltSum(row, materials, (sp, rate) -> {
            Object sr = get(sp, "scrapRate");
            if (isEmptyStr(sr) || nullish(sr)) return 0.0;
            double x = pf0(sr);
            return strictEq(get(sp, "scrapMode"), "pct") ? (Object) (num(rate) * x / 100) : (Object) x;
        });
        row.put("castScrapRate", JsV.toFixedNum(v, 4));
    }

    /**
     * The figures the Raw Material table shows on one RM line, worked out on the
     * server (the page keeps none of these formulas):
     *   castWeights   A / B / C weights of a casting (castWeights), with castFg
     *   meltRate      SUM( SOB% x Mix Ratio% x Rate ) of the melt (castBlendedRate)
     *   meltScrapRate the melt's blended scrap rate (pctSyncMeltScrapRate), or null
     *                 when the scrap rate was typed by hand (castScrapEdited)
     *   ratioSum / shareSum  the melt's Mix Ratio total and SOB x Mix Ratio total
     *   mixContribution      each melt line's SOB% x Mix Ratio% x Rate
     *   supplierScrap / mixSupplierScrap  what each supplier line is credited at
     *                 per kg (pctScrapRateOf), null where no scrap rate is typed
     */
    public static ObjectNode rmRowDetail(JsonNode row, RefData ref) {
        ArrayNode materials = ref.list("pct_material");
        ObjectNode out = F.objectNode();
        Map<String, Double> cw = castWeights(row);
        ObjectNode cwo = out.putObject("castWeights");
        cw.forEach(cwo::put);
        JsonNode s = node(row, "shape");
        out.put("castFg", Math.max(pf0(s == null ? UNDEF : get(s, "castNetWithBop")) - pf0(s == null ? UNDEF : get(s, "castBop")), 0));
        out.put("meltRate", meltSum(row, materials, (sp, r) -> r));
        if (truthy(get(row, "castScrapEdited"))) out.putNull("meltScrapRate");
        else {
            ObjectNode copy = row instanceof ObjectNode o ? o.deepCopy() : F.objectNode();
            syncMeltScrapRate(copy, materials);
            out.set("meltScrapRate", copy.get("castScrapRate"));
        }
        // castMeltGroups(): one group per material, its first non-zero Mix Ratio
        Map<String, Double> groupRatio = new LinkedHashMap<>();
        ArrayNode mixes = arr(row, "mixes");
        for (int mi = 0; mi < mixes.size(); mi++) {
            JsonNode mx = mixes.get(mi);
            Object mid = get(mx, "materialId");
            String key = truthy(mid) ? "id:" + JsV.str(mid) : "__blank" + mi;
            double r = pf0(get(mx, "ratio"));
            Double cur = groupRatio.get(key);
            if (cur == null) groupRatio.put(key, r);
            else if (cur == 0 || Double.isNaN(cur)) groupRatio.put(key, r);
        }
        double ratioSum = 0;
        for (double r : groupRatio.values()) ratioSum = ratioSum + r;
        out.put("ratioSum", ratioSum);
        double shareSum = 0;
        ArrayNode contrib = out.putArray("mixContribution");
        ArrayNode mixScrap = out.putArray("mixSupplierScrap");
        for (JsonNode mx : mixes) {
            double rt = pf0(get(mx, "ratio")) / 100;
            double inner = 0, acc = 0;
            JsonNode mat = find(materials, "id", get(mx, "materialId"));
            Object fallback = mat != null ? or(get(mat, "rate"), 0.0) : (Object) 0.0;
            ArrayNode sc = mixScrap.addArray();
            for (JsonNode sp : arr(mx, "suppliers")) {
                double sob = pf0(get(sp, "sob")) / 100;
                inner = inner + sob * rt;
                if (rt != 0 && sob != 0) {
                    Object rate0 = get(sp, "rate");
                    Object rate = (isEmptyStr(rate0) || nullish(rate0)) ? fallback : (Object) pf0(rate0);
                    acc += sob * rt * num(rate);
                }
                sc.add(scrapEff(sp));
            }
            if (rt != 0) shareSum = shareSum + inner;
            contrib.add(rt != 0 ? acc : 0.0);
        }
        out.put("shareSum", shareSum * 100);
        ArrayNode supScrap = out.putArray("supplierScrap");
        for (JsonNode sp : arr(row, "suppliers")) supScrap.add(scrapEff(sp));
        return out;
    }

    private static JsonNode scrapEff(JsonNode sp) {
        Object raw = sp == null ? UNDEF : get(sp, "scrapRate");
        if (isEmptyStr(raw) || nullish(raw)) return F.nullNode();
        return F.numberNode(num(scrapRateOf(sp, 0.0, 0.0)));
    }

    // ===================================================================
    // Wire harness -- computeWireGradeCost() and its masters
    // ===================================================================

    private static Object rawOr0(JsonNode o, String f) {
        return or(get(o, f), 0.0);
    }

    /** computeCopperWireRow(row).costInrM */
    static double copperCostM(JsonNode row) {
        Object dia = rawOr0(row, "strandDia"), n = rawOr0(row, "noStrands"), density = rawOr0(row, "density"), rate = rawOr0(row, "rateInrKg");
        double csa = (Math.PI / 4) * num(dia) * num(dia) * num(n);
        double weightKgKm = csa * num(density);
        double costKm = weightKgKm * num(rate);
        return costKm / 1000;
    }

    /** computePvcInsRow(row).costInrM -- note "condOD + 2*wall" joins as text when condOD is text. */
    static double pvcCostM(JsonNode row) {
        Object condOD = rawOr0(row, "conductorOD"), wall = rawOr0(row, "wallThickness"), density = rawOr0(row, "density"), rate = rawOr0(row, "rateInrKg");
        Object overallOD = add(condOD, 2 * num(wall));
        double csa = (Math.PI / 4) * (num(overallOD) * num(overallOD) - num(condOD) * num(condOD));
        double weightKgKm = csa * num(density);
        double costKm = weightKgKm * num(rate);
        return costKm / 1000;
    }

    /** computeWireGradeCost(row).totalWireCostM (a JS value: text when a piece was typed as text). */
    static Object wireGradeCostM(JsonNode row, RefData ref) {
        JsonNode cw = find(ref.list("pct_copper_wire"), "code", get(row, "copperCode"));
        JsonNode pv = find(ref.list("pct_pvc_ins"), "code", get(row, "pvcCode"));
        double copper = cw != null ? copperCostM(cw) : 0;
        double pvc = pv != null ? pvcCostM(pv) : 0;
        Object other = rawOr0(row, "otherRmCostM");
        Object subtotal = add(add(copper, pvc), other);
        Object scrapPct = rawOr0(row, "scrapPct");
        double scrapCost = num(subtotal) * (num(scrapPct) / 100);
        return add(subtotal, scrapCost);
    }

    // ===================================================================
    // Stage 1: Raw Material cost
    // ===================================================================

    /**
     * The costing sheet through every stage ported so far, in calcAll()'s order.
     * register = which approval register the "Approved BOP" lines read
     * ("shouldcost", "rfq" or "project" -- the register the sheet belongs to).
     */
    /** The Part Cost stages the server works out. */
    public static final String STAGES =
            "1-raw-material, 2-bop-bom, 3-process, 4-packing-rejection-tool, 5-finance-total, 6-ghg";

    public static ObjectNode calc(ObjectNode pc, RefData ref, String register) {
        return calc(pc, ref, register, 2);
    }

    /** otherPasses: see ProcessEngine.calc (1 = the sheet on screen, 2 = the app's off-screen costing). */
    public static ObjectNode calc(ObjectNode pc, RefData ref, String register, int otherPasses) {
        ObjectNode rm = rawMaterial(pc, ref);
        String g = rm.get("group").asText();
        ObjectNode bb = BopBomEngine.calc(pc, g, ref, register);
        ObjectNode pr = ProcessEngine.calc(pc, g, ref, rm.get("netWt").doubleValue(), rm.get("netRmCost").doubleValue(),
                bb.get("componentCost").doubleValue(), bb.get("bomCost").doubleValue(), bb.get("bopCost").doubleValue(), otherPasses);
        double headMaterial = BopBomEngine.isBomGroup(g) ? bb.get("bomCost").doubleValue()
                : g.equals("5") ? bb.get("componentCost").doubleValue() : rm.get("netRmCost").doubleValue();
        double bopCost = bb.get("bopCost").doubleValue();
        double processCost = pr.get("processCost").doubleValue();

        // Stage 4 -- Packing & Freight; then Finance's line tables (Stage 5), which
        // charge on the heads so far; then Rejection and Tool Amortization.
        ObjectNode pk = PackRejToolEngine.packing(pc, ref, PackRejToolEngine.labour(ref));
        double packingTotal = pk.get("packingTotal").doubleValue();
        double preSubtotal = headMaterial + bopCost + processCost + packingTotal;
        PackRejToolEngine.Heads heads = new PackRejToolEngine.Heads(headMaterial, bopCost,
                bb.get("bopLocalCost").doubleValue(), bb.get("bopImportCost").doubleValue(), bb.get("bopApprovedCost").doubleValue(),
                processCost, packingTotal, preSubtotal);
        ObjectNode fin = FinanceEngine.calc(pc, heads);
        ObjectNode rej = PackRejToolEngine.rejection(pc, heads, rm.get("rejScrapRate").doubleValue(), rm.get("rejNetWt").doubleValue());
        ObjectNode tl = PackRejToolEngine.tools(pc);
        double rejectionNet = rej.get("rejectionNet").doubleValue();
        double toolCost = tl.get("toolCost").doubleValue();

        // Stage 5 -- Subtotal and Total Part Cost, added in the app's order.
        double financeCost = fin.get("financeCost").doubleValue(), ohCost = fin.get("ohCost").doubleValue();
        double subtotal = headMaterial + fin.get("rmProfit").doubleValue() + bopCost + fin.get("bopProfit").doubleValue()
                + processCost + fin.get("processProfit").doubleValue() + packingTotal + rejectionNet + toolCost;
        double total = subtotal + financeCost + fin.get("iccCost").doubleValue() + ohCost;

        // Stage 6 -- GHG footprint (null when the app's own GHG step would fail)
        ObjectNode ghg = GhgEngine.calc(pc, ref, register, new GhgEngine.Costs(g, rm.get("netWt").doubleValue(),
                rm.get("netRmCost").doubleValue(), processCost, pr.get("otherOperations").doubleValue(), preSubtotal, bb));

        ObjectNode out = F.objectNode();
        out.put("stages", STAGES);
        out.put("group", g);
        out.put("headMaterial", headMaterial);
        out.put("headBop", bopCost);
        out.put("headProcess", processCost);
        out.put("headPacking", packingTotal);
        out.put("headRejection", rejectionNet);
        out.put("headTool", toolCost);
        out.put("headFinance", financeCost + ohCost + fin.get("profitTotal").doubleValue());
        out.put("preSubtotal", preSubtotal);
        out.put("subtotal", subtotal);
        out.put("total", total);
        rm.remove("stage");
        out.set("rawMaterial", rm);
        out.set("bopBom", bb);
        out.set("process", pr);
        out.set("packing", pk);
        out.set("rejection", rej);
        out.set("tools", tl);
        out.set("finance", fin);
        out.set("ghg", ghg == null ? F.nullNode() : ghg);
        return out;
    }

    /** Result of the Raw Material stage, line by line. */
    public static ObjectNode rawMaterial(ObjectNode pc, RefData ref) {
        normalizeRmRows(pc);
        normalizeWireHarness(pc);
        String g = group(pc);
        ArrayNode materials = ref.list("pct_material");
        double grossWt = 0, netRmCost = 0, netWt = 0;
        ArrayNode lines = F.arrayNode();
        ObjectNode wire = null;

        if (g.equals("1") || g.equals("2") || g.equals("3")) {
            normalizeWireHarness(pc);
            ObjectNode wh = (ObjectNode) pc.get("wireHarness");
            if (g.equals("3") && truthy(get(wh, "enabled"))) {
                ArrayNode grades = ref.list("pct_wire_grade");
                double core = 0, branch = 0;
                ArrayNode coreLines = F.arrayNode(), branchLines = F.arrayNode();
                ArrayNode coreCostM = F.arrayNode(), branchCostM = F.arrayNode();   // Wire Cost (INR/m) of each line
                for (String kind : List.of("coreRows", "branchRows")) {
                    for (JsonNode row : arr(wh, kind)) {
                        JsonNode wg = find(grades, "id", get(row, "wireGradeId"));
                        Object costM = wg != null ? wireGradeCostM(wg, ref) : (Object) 0.0;
                        double line = num(costM) * num(rawOr0(row, "lengthM")) * num(rawOr0(row, "qty"));
                        if (kind.equals("coreRows")) { core += line; coreLines.add(line); coreCostM.add(num(costM)); }
                        else { branch += line; branchLines.add(line); branchCostM.add(num(costM)); }
                    }
                }
                netRmCost = core + branch;
                wire = F.objectNode();
                wire.put("coreSubtotal", core);
                wire.put("branchSubtotal", branch);
                wire.set("coreLines", coreLines);
                wire.set("branchLines", branchLines);
                wire.set("coreCostM", coreCostM);
                wire.set("branchCostM", branchCostM);
            } else {
                normalizeRmRows(pc);
                ArrayNode rows = (ArrayNode) pc.get("rmRows");
                for (int i = 0; i < rows.size(); i++) {
                    ObjectNode row = (ObjectNode) rows.get(i);
                    JsonNode mat = find(materials, "id", get(row, "materialId"));
                    // Row density wins; then the RM registers; the material master last.
                    Object densitySel = get(row, "densitySel");
                    Object density;
                    if (!isEmptyStr(densitySel) && !nullish(densitySel)) {
                        density = pf0(densitySel);
                    } else {
                        double reg = pf(densityFor(ref, or(get(row, "rmCodeSel"), ""), or(get(row, "rmNameSel"), "")));
                        density = (reg != 0 && !Double.isNaN(reg)) ? (Object) reg : (mat != null ? get(mat, "density") : (Object) 0.0);
                    }
                    ObjectNode shape = (ObjectNode) row.get("shape");
                    Object npu = get(row, "numPerUnit");
                    double rowGross = num(grossWeightKg(shape, density)) * (nullish(npu) ? 1 : num(npu));
                    double rowNet = num(or(get(row, "netWt"), 0.0));
                    double rowScrap = Math.max(rowGross - rowNet, 0);
                    Object rec = get(row, "scrapRecoveryPct");
                    double recoveryPct = nullish(rec) ? 100 : num(rec);
                    double recoverable = rowScrap * (recoveryPct / 100);
                    double loss = rowScrap - recoverable;
                    ObjectNode line = F.objectNode();
                    line.put("index", i);
                    line.put("materialId", JsV.str(get(row, "materialId")));
                    if (strictEq(get(shape, "type"), "casting")) {
                        Map<String, Double> cw = castWeights(row);
                        double rate = meltSum(row, materials, (sp, r) -> r);
                        syncMeltScrapRate(row, materials);
                        double scr = pf0(get(row, "castScrapRate"));
                        double rmCost = cw.get("totalWt") * rate;
                        double scrapRec = cw.get("gate") * scr;
                        double net = rmCost - scrapRec;
                        grossWt += cw.get("totalWt");
                        netWt += cw.get("netRm");
                        netRmCost += net;
                        line.put("type", "casting");
                        line.put("totalWt", cw.get("totalWt"));
                        line.put("netRmWt", cw.get("netRm"));
                        line.put("gateWt", cw.get("gate"));
                        line.put("meltRate", rate);
                        line.put("scrapRate", scr);
                        line.put("rmCost", rmCost);
                        line.put("scrapRecovery", scrapRec);
                        line.put("cost", net);
                    } else {
                        Object[] eff = effectiveRates(row, mat);
                        double rowCost = 0;
                        if (mat != null || truthy(eff[0])) {
                            rowCost = rowGross * num(eff[0]) - recoverable * num(eff[1]);
                        }
                        grossWt += rowGross;
                        netWt += rowNet;
                        netRmCost += rowCost;
                        line.put("type", JsV.str(get(shape, "type")));
                        line.put("density", num(or(density, 0.0)));
                        line.put("grossWt", rowGross);
                        line.put("netWt", rowNet);
                        line.put("scrapWt", rowScrap);
                        line.put("recoverableScrapWt", recoverable);
                        line.put("scrapLossWt", loss);
                        // as the page prints them: a rate taken straight off the material master stays as stored
                        line.set("rate", JsV.toNode(eff[0]));
                        line.set("scrapRate", JsV.toNode(eff[1]));
                        line.put("cost", rowCost);
                    }
                    lines.add(line);
                }
            }
        }

        // Rejection's scrap rate: the RM lines' own, weighted by net weight.
        double scrapWtSum = 0, scrapRateW = 0;
        JsonNode rmRows = pc.get("rmRows");
        if (rmRows instanceof ArrayNode rr) {
            for (JsonNode row : rr) {
                double wt = pf0(get(row, "netWt"));
                double sr;
                JsonNode shape = node(row, "shape");
                if (shape != null && truthy(JsV.of(shape)) && strictEq(get(shape, "type"), "casting")) {
                    sr = pf0(get(row, "castScrapRate"));
                } else {
                    JsonNode mat0 = find(materials, "id", get(row, "materialId"));
                    sr = num(or(effectiveRates(row, mat0)[1], 0.0));
                }
                if (wt > 0) {
                    scrapWtSum += wt;
                    scrapRateW += wt * sr;
                }
            }
        }
        double rejScrapRate = scrapWtSum != 0 ? (scrapRateW / scrapWtSum) : 0;
        double rejNetWt = (netWt != 0 && !Double.isNaN(netWt)) ? netWt : scrapWtSum;

        ObjectNode out = F.objectNode();
        out.put("stage", "1-raw-material");
        out.put("group", g);
        out.put("grossWt", grossWt);
        out.put("netWt", netWt);
        out.put("netRmCost", netRmCost);
        out.put("rejScrapRate", rejScrapRate);
        out.put("rejNetWt", rejNetWt);
        out.set("rmLines", lines);
        if (wire != null) out.set("wireHarness", wire);
        return out;
    }
}
