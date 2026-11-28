package com.dtc.core.costing;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.List;

import static com.dtc.core.costing.JsV.UNDEF;
import static com.dtc.core.costing.JsV.get;
import static com.dtc.core.costing.JsV.isEmptyStr;
import static com.dtc.core.costing.JsV.nullish;
import static com.dtc.core.costing.JsV.num;
import static com.dtc.core.costing.JsV.or;
import static com.dtc.core.costing.JsV.pf;
import static com.dtc.core.costing.JsV.pf0;
import static com.dtc.core.costing.JsV.strictEq;
import static com.dtc.core.costing.JsV.truthy;

/**
 * STAGE 3 of the Part Cost engine: Process cost -- standard and special
 * processes (machine hour rate, cycle time, OEE, cavities, operators,
 * set-up), outsourced operations (per kg, per piece, manpower), Other
 * Operations (fixed or % of the blocks) and the shortcut modes (% of raw
 * material / BOM / BOM + BOP, or a fixed figure). Same rules as calcAll().
 */
final class ProcessEngine {
    private ProcessEngine() {}

    private static final JsonNodeFactory F = JsonNodeFactory.instance;

    private static void noNull(JsonNode x, String what) {
        if (x == null || x.isNull()) throw new PartCostEngine.CalcError("A blank row in " + what);
    }

    /** One labour line of labourSource(): id and rupees per hour. */
    record Labour(Object id, double ratePerHr) {}

    /**
     * labourSource(): the labour wage list. A line's hourly rate = day wage x 25 x 1.2 / 25 / 8.
     * Lines the app has to create or number itself get fresh random ids, so no
     * operator can point at them -- they are left out here.
     */
    static List<Labour> labourSource(RefData ref) {
        List<Labour> out = new ArrayList<>();
        JsonNode saved = ref.raw("pct_labour_wage");
        if (!(saved instanceof ArrayNode rows) || rows.isEmpty()) return out;
        for (JsonNode r : rows) {
            noNull(r, "the labour wage list");
            Object id = get(r, "id");
            if (!truthy(id)) continue;
            double d = pf(get(r, "dayWage"));
            double perHr = 0;
            if (!Double.isNaN(d) && d != 0) {
                double ctc = d * 25 * 1.2;
                double p = ctc / 25 / 8;
                perHr = (p != 0 && !Double.isNaN(p)) ? p : 0;
            }
            out.add(new Labour(id, perHr));
        }
        return out;
    }

    /** pctOpRate(op, labourLib): an operator line's rupees per hour. */
    static double opRate(JsonNode op, List<Labour> lib) {
        if (op == null || !truthy(JsV.of(op))) return 0;
        Object sk = get(op, "skillCategory");
        if (strictEq(sk, "None")) return 0;
        if (strictEq(sk, "Manual")) return pf0(get(op, "manualRate"));
        Object want = get(op, "labourId");
        for (Labour l : lib) if (strictEq(l.id(), want)) return l.ratePerHr();
        return 0;
    }

    /** mhrSrcOf(row, 'mhrSrc'): market / supplier / manual / direct. */
    static String mhrSrc(JsonNode row, ArrayNode mhr) {
        Object v = get(row, "mhrSrc");
        for (String s : List.of("market", "supplier", "manual", "direct")) if (strictEq(v, s)) return s;
        Object id = get(row, "mhrId");
        if (!truthy(id)) return "manual";
        JsonNode hit = find(mhr, id);
        return (hit != null && truthy(get(hit, "fromMachineMaster"))) ? "supplier" : "market";
    }

    private static JsonNode find(ArrayNode mhr, Object id) {
        for (JsonNode x : mhr) {
            noNull(x, "the machine hour rate list");
            if (strictEq(get(x, "id"), id)) return x;
        }
        return null;
    }

    /** a blank number of operators means one operator; "0" means none. */
    private static double operators(JsonNode op) {
        Object n = get(op, "operatorNumber");
        return (n == UNDEF || n == null || isEmptyStr(n)) ? 1 : pf0(n);
    }

    /** JS "x <= 0" */
    private static boolean le0(Object v) {
        return num(v) <= 0;
    }

    /** operator lines that are not a list stop the browser engine (".reduce is not a function") */
    private static ArrayNode opList(Object ops) {
        if (ops instanceof ArrayNode a) return a;
        throw new PartCostEngine.CalcError("Operator lines are not a list");
    }

    /** x.length for a JS value */
    private static Object lengthOf(Object v) {
        if (v instanceof ArrayNode a) return (double) a.size();
        if (v instanceof String s) return (double) s.length();
        if (v instanceof ObjectNode o) return get(o, "length");
        return UNDEF;
    }

    /** cost of one standard / special process line */
    private static ObjectNode processLine(JsonNode row, ArrayNode mhr, List<Labour> lib) {
        noNull(row, "the process lines");
        String src = mhrSrc(row, mhr);
        JsonNode m = (src.equals("manual") || src.equals("direct")) ? null : find(mhr, get(row, "mhrId"));
        Object rate = m != null ? get(m, "ratePerHr") : or(get(row, "manualRate"), 0.0);
        Object oeeV = get(row, "oeePct");
        Object oee = (oeeV == UNDEF || oeeV == null || le0(oeeV)) ? (Object) 100.0 : oeeV;
        Object cyc = or(get(row, "cycleSec"), 0.0);
        double baseCost = (num(rate) / 3600) * num(cyc);
        boolean typed = src.equals("direct");
        double cavRaw = pf(get(row, "cavity"));
        double cav = (Double.isFinite(cavRaw) && cavRaw > 0) ? cavRaw : 1;
        double machCost = (typed ? pf0(get(row, "manualMainCost")) : (baseCost / (num(oee) / 100))) / cav;
        Object utilV = get(row, "utilizationPct");
        Object util = nullish(utilV) ? (Object) 100.0 : utilV;
        Object opsV = get(row, "operators");
        ArrayNode mainOps = (truthy(opsV) && truthy(lengthOf(opsV))) ? opList(opsV) : F.arrayNode();
        double labCost = 0;
        for (JsonNode op : mainOps) {
            if (op == null || op.isNull()) throw new PartCostEngine.CalcError("A blank operator line");
            double labRate = opRate(op, lib);
            labCost = labCost + (((labRate / 3600) * num(cyc)) * (num(util) / 100) * operators(op)) / cav;
        }
        double mainCost = machCost + labCost;
        JsonNode sm = find(mhr, get(row, "setupMhrId"));
        boolean setupOff = truthy(get(row, "setupOff"));
        Object setupRate = setupOff ? (Object) 0.0 : (sm != null ? get(sm, "ratePerHr") : or(get(row, "setupManualRate"), 0.0));
        Object sbq = get(row, "setupBatchQty");
        Object setupBatchQty = (sbq == UNDEF || sbq == null || le0(sbq)) ? (Object) 1.0 : sbq;
        double setupTimeHrs = num(or(get(row, "setupTimeMin"), 0.0)) / 60;
        Object sc = get(row, "setupCavity");
        double scavRaw = pf((sc != UNDEF && !isEmptyStr(sc)) ? sc : get(row, "cavity"));
        double scav = (Double.isFinite(scavRaw) && scavRaw > 0) ? scavRaw : 1;
        double setupMachCost = ((num(setupRate) * setupTimeHrs) / num(setupBatchQty)) / scav;
        Object sOps = get(row, "setupOperators");
        ArrayNode setupOps = (setupOff || !truthy(sOps)) ? F.arrayNode() : opList(sOps);
        Object suV = get(row, "setupUtilPct");
        Object setupUtil = nullish(suV) ? (Object) 100.0 : suV;
        double setupLabCost = 0;
        for (JsonNode op : setupOps) {
            if (op == null || op.isNull()) throw new PartCostEngine.CalcError("A blank set-up operator line");
            double labRate = opRate(op, lib);
            setupLabCost = setupLabCost + ((labRate * setupTimeHrs / num(setupBatchQty)) * (num(setupUtil) / 100) * operators(op)) / scav;
        }
        double setupCost = setupMachCost + setupLabCost;
        ObjectNode line = F.objectNode();
        line.put("machCost", machCost);
        line.put("labCost", labCost);
        line.put("setupMachCost", setupMachCost);
        line.put("setupLabCost", setupLabCost);
        line.put("setupCost", setupCost);
        line.put("cost", mainCost + setupCost);
        return line;
    }

    private static ArrayNode kindRows(ObjectNode p, String kind) {
        JsonNode v = p.get(kind);
        if (v instanceof ArrayNode a) return a;
        throw new PartCostEngine.CalcError("process." + kind + " is not a list");
    }

    /** Other Operations line ("pm" / "inspection"): a rupee figure, or % of the blocks chosen. Writes its result back, as the app does. */
    private static double otherCost(ObjectNode p, String key, double a, double b, double c) {
        Object mode = or(get(p, key + "Mode"), "fixed");
        Object v = get(p, key + "Value");
        double val = (v != UNDEF && v != null && !isEmptyStr(v)) ? pf0(v) : pf0(get(p, key + "Cost"));
        double out;
        if (strictEq(mode, "pct")) {
            Object baseKey = or(get(p, key + "Base"), "A+B+C");
            String bk = JsV.str(baseKey);
            Double base = switch (bk) {
                case "A" -> a;
                case "B" -> b;
                case "C" -> c;
                case "A+B" -> a + b;
                case "A+C" -> a + c;
                case "B+C" -> b + c;
                case "A+B+C" -> a + b + c;
                default -> null;
            };
            double bv = (base == null || base == 0 || base.isNaN()) ? 0 : base; // "|| 0"
            out = bv * val / 100;
        } else {
            out = val;
        }
        p.put(key + "Cost", out);
        return out;
    }

    static ObjectNode calc(ObjectNode pc, String g, RefData ref, double netWt, double netRmCost,
                           double componentCost, double bomCost, double bopCost) {
        return calc(pc, g, ref, netWt, netRmCost, componentCost, bomCost, bopCost, 2);
    }

    /**
     * otherPasses: how many times Other Operations is worked out. The app's
     * off-screen costing (pctCalcHeads) works the sheet out twice; the sheet on
     * screen works it out once per change (the switched-over page asks for 1).
     */
    static ObjectNode calc(ObjectNode pc, String g, RefData ref, double netWt, double netRmCost,
                           double componentCost, double bomCost, double bopCost, int otherPasses) {
        JsonNode pv = pc.get("process");
        if (!(pv instanceof ObjectNode p)) throw new PartCostEngine.CalcError("The sheet has no process section");
        // renderProcModeBar(): a sheet saved on a BOM group and reopened on another
        // falls back to "full" when its mode is one this group cannot offer.
        Object m0 = get(p, "mode");
        Object m = truthy(m0) ? m0 : "full";
        boolean bomGroup = BopBomEngine.isBomGroup(g);
        boolean offered = strictEq(m, "full") || strictEq(m, "pct") || strictEq(m, "fixed")
                || (bomGroup && (strictEq(m, "bom") || strictEq(m, "bombop")));
        if (!offered) p.put("mode", "full");
        JsonNode mhrRaw = ref.raw("pct_mhr");
        ArrayNode mhr = mhrRaw instanceof ArrayNode ma ? ma : F.arrayNode();
        List<Labour> lib = labourSource(ref);

        double processCost = 0;
        double std = 0, spl = 0, outs = 0;
        ArrayNode stdLines = F.arrayNode(), splLines = F.arrayNode(), outLines = F.arrayNode();
        for (String kind : List.of("standard", "special")) {
            double kindTotal = 0;
            for (JsonNode row : kindRows(p, kind)) {
                ObjectNode line = processLine(row, mhr, lib);
                double cost = line.get("cost").doubleValue();
                processCost += cost;
                kindTotal += cost;
                (kind.equals("standard") ? stdLines : splLines).add(line);
            }
            if (kind.equals("standard")) std = kindTotal; else spl = kindTotal;
        }
        for (JsonNode row : kindRows(p, "outsource")) {
            noNull(row, "the outsource lines");
            double oCost;
            Object basis = get(row, "basis");
            if (strictEq(basis, "man")) {
                double oRate = opRate(row, lib);
                double oNum = operators(row);
                Object uV = get(row, "utilizationPct");
                Object oUtil = nullish(uV) ? (Object) 100.0 : uV;
                double oQph = pf0(get(row, "qtyPerHr"));
                oCost = (oQph > 0) ? (oRate * oNum * (num(oUtil) / 100)) / oQph : 0;
            } else {
                oCost = strictEq(basis, "kg") ? pf0(get(row, "ratePerKg")) * netWt : pf0(get(row, "ratePerPc"));
            }
            processCost += oCost;
            outs += oCost;
            outLines.add(oCost);
        }
        // The app works the sheet out twice when it costs it (pctCalcHeads), and
        // an Other Operations line keeps its last result; so this runs twice too.
        double pm = 0, insp = 0;
        for (int pass = 0; pass < otherPasses; pass++) {
            pm = otherCost(p, "pm", std, spl, outs);
            insp = otherCost(p, "inspection", std, spl, outs);
        }
        double otherTotal = pm + insp;
        processCost += otherTotal;

        Object modeV = get(p, "mode");
        Object pMode = truthy(modeV) ? modeV : "full";
        double pModeVal = pf0(get(p, "modeValue"));
        String shortcut = "full";
        if (strictEq(pMode, "pct")) { processCost = (g.equals("5") ? componentCost : netRmCost) * pModeVal / 100; shortcut = "pct"; }
        else if (strictEq(pMode, "bom")) { processCost = bomCost * pModeVal / 100; shortcut = "bom"; }
        else if (strictEq(pMode, "bombop")) { processCost = (bomCost + bopCost) * pModeVal / 100; shortcut = "bombop"; }
        else if (strictEq(pMode, "fixed")) { processCost = pModeVal; shortcut = "fixed"; }

        ObjectNode out = F.objectNode();
        out.put("processCost", processCost);
        out.put("standard", std);
        out.put("special", spl);
        out.put("outsource", outs);
        out.put("otherOperations", otherTotal);
        out.put("pm", pm);
        out.put("inspection", insp);
        out.put("mode", shortcut);
        out.set("standardLines", stdLines);
        out.set("specialLines", splLines);
        out.set("outsourceLines", outLines);
        return out;
    }
}
