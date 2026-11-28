package com.dtc.core.costing;

import com.dtc.core.Js;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static com.dtc.core.costing.JsV.UNDEF;
import static com.dtc.core.costing.JsV.get;
import static com.dtc.core.costing.JsV.isEmptyStr;
import static com.dtc.core.costing.JsV.nullish;
import static com.dtc.core.costing.JsV.num;
import static com.dtc.core.costing.JsV.or;
import static com.dtc.core.costing.JsV.pf;
import static com.dtc.core.costing.JsV.pf0;
import static com.dtc.core.costing.JsV.str;
import static com.dtc.core.costing.JsV.strictEq;
import static com.dtc.core.costing.JsV.truthy;

/**
 * STAGE 6 of the Part Cost engine: the part's GHG footprint (kg CO2e per
 * part), head by head -- the same rules as pctGhgCompute() and its helpers:
 *
 *   Raw material   material consumed x the RM code's GHG factor
 *                  (sheet / bar / tube: gross weight; casting: net + melt loss)
 *   BOM            wire: copper / tin / PVC grams x (1 + loss %) x factor;
 *                  a made child: its own raw material; a bought line: spend
 *   BOP            spend-based, or the GHG frozen on an approved part
 *   Process        machine hours x the machine's GHG per hour
 *   Packing        packaging weight x material factor, spread like its cost;
 *                  each trip km / mileage x diesel factor over the truck load
 *   Rejection      the % rejected of each head's GHG; recovery gives no credit
 *   Tool, finance  nil
 *
 * If anything in the app's own GHG step fails, the app shows no GHG for the
 * sheet (the cost is unaffected); the server answers ghg = null the same way.
 *
 * V4 (Amit, 2026-10-24): the values are no longer fixed in this file. Each one
 * is read, in this order, from
 *   1. the costing sheet itself (sheet.ghgEdit -- typed on "4. Should / Running
 *      Costing" for this costing / revision only), then
 *   2. "2. Reference Data -> I. GHG Value" (pct_ghg_values; grid, tariff, diesel
 *      and gas are the Power & Fuel lines themselves -- one copy), then
 *   3. the published default below.
 * Raw Material: each RM line may carry its own factor (rmRows[i].ghgFactor,
 * blank = "5. Costing of RM"); the quantity is the line's Gross Wt, the same
 * gross the RM cost is worked out on (casting: the whole pour incl. runner).
 * BOP: a typed GHG per part (row.ghgPerPart) wins; an Approved BOP line then
 * takes the part's own GHG PER PART -- the footprint of its approved costing
 * sheet (the approval "8. Part / Material Rate (Live / Current)" shows; V7,
 * Amit 2026-11-01: tab 8's GHG Emissions column is kg CO2e per kg of the part's
 * raw material, so it is not used as a per-part figure); otherwise the rule
 * stays as before (frozen GHG, else spend-based).
 */
final class GhgEngine {
    private GhgEngine() {}

    private static final JsonNodeFactory F = JsonNodeFactory.instance;

    // GHG_DEF -- published defaults (kg CO2e per unit)
    static final double GRID = 0.675, DIESEL = 2.68, GAS = 2.0, LPG = 2.94, TARIFF = 9.5,
            ELEC_PCT = 50, CONV_PCT = 20, SPEND = 0.006;
    private static final Map<String, Double> WIRE_DEF = Map.of("cu", 4.0, "tin", 17.0, "pvc", 2.4);

    /**
     * The GHG values in force (V4): what this costing sheet typed (sheet.ghgEdit),
     * else "I. GHG Value" (pct_ghg_values), else the published default. A value
     * counts only when it is a number of 0 or more; anything else (blank, text,
     * negative) falls through to the next source.
     */
    static final class Vals {
        private final JsonNode master, sheet;
        Vals(JsonNode master, JsonNode sheet) {
            this.master = (master != null && master.isObject()) ? master : EMPTY;
            this.sheet = (sheet != null && sheet.isObject()) ? sheet : EMPTY;
        }
        static Double pos(Object v) {
            Double n = ghgNum(v);
            return (n != null && n >= 0) ? n : null;
        }
        /** the recommended value: "I. GHG Value", else the published default */
        double rec(String k, double def) {
            Double m = pos(get(master, k));
            return m != null ? m : def;
        }
        /** the value typed on this costing sheet, or null */
        Double typed(String k) {
            return pos(get(sheet, k));
        }
        double used(String k, double def) {
            Double t = typed(k);
            return t != null ? t : rec(k, def);
        }
        static Vals master(RefData ref) {
            return new Vals(ref.raw("pct_ghg_values"), null);
        }
    }

    /** A packaging material's factor (kg CO2e per kg), or null for an unknown material. */
    private static Double pkFactor(Object gm, Vals v) {
        if (!(gm instanceof String gs) || !PK_MATS.containsKey(gs)) return null;
        return v.used("pk_" + gs, PK_MATS.get(gs));
    }

    // PK_GHG_MATS -- packaging materials, kg CO2e per kg
    private static final Map<String, Double> PK_MATS = Map.of("ldpe", 2.6, "pp", 2.4, "hdpe", 2.3,
            "board", 1.0, "wood", 0.3, "steel", 2.8, "al", 11.5);

    // RMT_GHG_BY_RMCODE / _BY_COREMATERIAL / _BY_NAME_KEYWORD -- the fallbacks of "5. Costing of RM"
    private static final Map<String, Double> BY_RMCODE = new HashMap<>();
    static {
        Object[] t = {"STEMFEHROCOI1010", 2.3, "STEMFEHROCOI1011", 2.3, "STEMFEEN8COI1010", 2.0,
                "STEMFEGP0COI1010", 2.7, "ESTMFECRGCOI1010", 3.0, "SSTMFESS4COI1010", 3.0,
                "CIRMFEGCIING1010", 1.95, "ALUMFNALUING1010", 11.5, "ALUMFNA12ING1010", 4.5,
                "ALUMFNAFICOI1010", 9.0, "ZINMFNZINING1010", 3.4, "COPMFNCOPTUB1010", 4.0,
                "ZINMFNZ5ING1010", 3.3, "BRAMFNBRATUB1010", 3.8, "ABSPLAANAGRA1010", 3.5,
                "ABSPLAACOGRA1010", 3.6, "ABSPLAASPGRA1010", 3.6, "BMCPLABMCGRA1010", 2.3,
                "RUBRUBEPDGRA1010", 2.8, "EPSPLAEPSGRA1010", 3.4, "HIPPLAHNAGRA1010", 3.1,
                "HIPPLAHCOGRA1010", 3.2, "PPRPLAPNAROA1010", 1.95, "PPRPLAPC4GRA1010", 1.2,
                "PPRPLAPG3GRA1010", 1.85, "PPRPLAPGRGRA1010", 0.6, "PVCOMAPVCGRA1010", 2.4,
                "POWOMAPOWPOW1010", 3.5, "SANPLASANGRA1010", 3.6, "GASOMAR32GAS1010", 675.0,
                "GLAOMAGLAOT1010", 0.9, "PAPOMARCPROL1010", 0.7};
        for (int i = 0; i < t.length; i += 2) BY_RMCODE.put((String) t[i], (Double) t[i + 1]);
    }
    private static final Map<String, Double> BY_CORE = new HashMap<>();
    static {
        Object[] t = {"steel", 2.3, "electrical steel", 3.0, "stainless steel", 3.0, "cast iron", 1.95,
                "aluminium", 11.5, "zinc", 3.4, "copper", 4.0, "brass", 3.8, "abs", 3.5, "bmc", 2.3,
                "rubber", 2.8, "eps", 3.4, "hips", 3.1, "poly propylene", 1.95, "pvc", 2.4, "powder", 3.5,
                "san", 3.6, "glass", 0.9, "paper", 0.7};
        for (int i = 0; i < t.length; i += 2) BY_CORE.put((String) t[i], (Double) t[i + 1]);
    }
    private static final String SUP_CODE_10008280 = "10008280";
    private static final String SUP_NAME_10008280 = "CADM TOOLS & COMPONENTS PRIVATE LIM";

    // JavaScript's \s and \b (Java's differ for non-ASCII text)
    private static final String S = "[\\s\\u00a0\\u1680\\u2000-\\u200a\\u2028\\u2029\\u202f\\u205f\\u3000\\ufeff]";
    private static final String WB_L = "(?<![A-Za-z0-9_])l(?![A-Za-z0-9_])";
    private static final Pattern RE_KWH = Pattern.compile("kwh");
    private static final Pattern RE_DIESEL = Pattern.compile("lit|ltr|" + WB_L + "|diesel");
    private static final Pattern RE_GAS_FIRST = Pattern.compile("scm|m3|png|gas");
    private static final Pattern RE_GAS_DEF = Pattern.compile("scm|m3|m³|png|gas");
    private static final Pattern RE_LPG = Pattern.compile("kg|lpg");
    private static final int CI = Pattern.CASE_INSENSITIVE;
    private static final Pattern RE_KM_RANGE = Pattern.compile("(\\d+)" + S + "*-" + S + "*(\\d+)" + S + "*km", CI);
    private static final Pattern RE_KM = Pattern.compile("(\\d+)" + S + "*km", CI);

    private static final JsonNode EMPTY = F.objectNode();

    static class GhgFail extends RuntimeException {
        GhgFail(String m) { super(m, null, false, false); }
    }

    private static void noNull(JsonNode x) {
        if (x == null || x.isNull()) throw new GhgFail("blank row");
    }

    /** list.forEach / .find / .filter on a value: a falsy value reads as none; anything else that is not a list fails. */
    private static ArrayNode jsList(JsonNode v) {
        if (v == null || !truthy(JsV.of(v))) return F.arrayNode();
        if (v instanceof ArrayNode a) return a;
        throw new GhgFail("not a list");
    }

    /** LS.get(key, []) used without "|| []": a stored null fails when it is used. */
    private static ArrayNode lsStrict(JsonNode v) {
        if (v == null) return F.arrayNode();
        if (v instanceof ArrayNode a) return a;
        throw new GhgFail("not a list");
    }

    private static String lower(Object v) {
        return str(v).toLowerCase(Locale.ROOT);
    }

    /** ghgNum(v): parseFloat when finite, else null. */
    private static Double ghgNum(Object v) {
        double n = pf(v);
        return Double.isFinite(n) ? n : null;
    }

    private static Object row(String label, double value) {
        return new Object[]{label, value};
    }

    // ===================================================================
    // The table text (Quantity / Basis / Factor columns), as the page prints it.
    // Numbers the page formats itself (fmtNum, ghgFmt) travel as values with a
    // format mark, so the page prints them exactly as before:
    //   "text"                          printed as is
    //   {"f":"num","n":1.5}             fmtNum(1.5)   ("j": a non-number JS value, "u": undefined)
    //   {"f":"ghg","n":1.5,"d":2}       ghgFmt(1.5, 2)
    // ===================================================================

    static final class Seg {
        final ArrayNode a = F.arrayNode();

        Seg t(String text) {
            if (text.isEmpty()) return this;
            int n = a.size();
            if (n > 0 && a.get(n - 1).isTextual()) {
                String prev = a.get(n - 1).textValue();
                a.remove(n - 1);
                a.add(prev + text);
            } else a.add(text);
            return this;
        }

        /** fmtNum(v) of a JS value: a number, or whatever the line holds. fmtNum(null) fails in the page. */
        Seg num(Object v) {
            if (v == null) throw new GhgFail("fmtNum(null)");
            ObjectNode o = a.addObject();
            o.put("f", "num");
            if (v instanceof Double d) o.put("n", d);
            else if (v == UNDEF) o.put("u", 1);
            else o.set("j", JsV.toNode(v));
            return this;
        }

        Seg ghg(Double v, Integer dp) {
            ObjectNode o = a.addObject();
            o.put("f", "ghg");
            if (v == null) o.putNull("n"); else o.put("n", v);
            if (dp != null) o.put("d", dp);
            return this;
        }

        Seg all(Seg other) {
            for (JsonNode x : other.a) {
                if (x.isTextual()) t(x.textValue()); else a.add(x);
            }
            return this;
        }
    }

    static Seg seg(String text) { return new Seg().t(text); }

    /** how.replace(/\/hr/, ''): the first "/hr" removed (it follows the rate, which fmtNum never prints with "/hr") */
    static Seg noHr(Seg how) {
        Seg out = new Seg();
        boolean done = false;
        for (JsonNode x : how.a) {
            if (!done && x.isTextual() && x.textValue().contains("/hr")) {
                String tx = x.textValue();
                int k = tx.indexOf("/hr");
                out.t(tx.substring(0, k) + tx.substring(k + 3));
                done = true;
            } else if (x.isTextual()) out.t(x.textValue());
            else out.a.add(x);
        }
        return out;
    }

    private static String nts(double d) { return Js.numberToString(d); }

    /** A table line: [label, Quantity, Basis, Factor / formula, kg CO2e] */
    private static Object[] line(String label, Seg c1, Seg c2, Seg c3, double v) {
        return new Object[]{label, v, c1, c2, c3};
    }

    /** ghgElecShare(...) with its text: perHr and how. */
    record PerHr(double perHr, Seg how) {}

    // ===================================================================
    // Reference lists, with the one-time GHG defaults (ghgSeedRefData)
    // ===================================================================

    /** The GHG view of the reference lists. */
    record Lists(JsonNode power, JsonNode transport, JsonNode bag, JsonNode bin, JsonNode pallet, JsonNode trolley) {}
    /** The Reference Data GHG columns (Stage J): GHG / trip and GHG / piece. */
    static JsonNode libColumn(String kind, JsonNode row, RefData ref) {
        Vals vals = Vals.master(ref);
        Power pw = new Power(lists(ref).power(), vals);
        switch (kind) {
            case "trip" -> {
                // ghgTripOf(t)
                if (!truthy(JsV.of(row))) return F.nullNode();
                Double km = ghgNum(get(row, "distanceKm")), kmpl = ghgNum(get(row, "kmpl"));
                if (!(km != null && km > 0) || !(kmpl != null && kmpl > 0)) return F.nullNode();
                return RmSheetEngine.n(km / kmpl * pw.diesel());
            }
            case "item" -> {
                // ghgItemOf(it): weight x packaging material factor
                if (!truthy(JsV.of(row))) return F.nullNode();
                Object gm = get(row, "ghgMat");
                Double mf = pkFactor(gm, vals);
                Double w = ghgNum(get(row, "weightKg"));
                if (mf == null || w == null || !(w >= 0)) return F.nullNode();
                return RmSheetEngine.n(w * mf);
            }
            default -> throw new IllegalArgumentException("kind");
        }
    }


    static Lists lists(RefData ref) {
        return ref.memo("ghg.lists", () -> {
            JsonNode power = ref.raw("pct_power"), transport = ref.raw("pct_transport"), bag = ref.raw("pct_bag"),
                    bin = ref.raw("pct_bin"), pallet = ref.raw("pct_pallet"), trolley = ref.raw("pct_trolley");
            if (ref.raw("pct_ghg_seed_v1") != null) return new Lists(power, transport, bag, bin, pallet, trolley);
            // ghgSeedRefData(): defaults filled in only where a value is missing, once.
            ArrayNode pw = seedList(power);
            for (JsonNode r : pw) {
                noNull(r);
                if (r instanceof ObjectNode o) {
                    Object f0 = get(o, "ghgFactor");
                    if (nullish(f0) || isEmptyStr(f0)) {
                        Double f = powerDefault(get(o, "unit"));
                        if (f != null) o.put("ghgFactor", f);
                    }
                }
            }
            if (!hasUnit(pw, RE_DIESEL)) {
                ObjectNode d = pw.addObject();
                d.put("id", "seed-diesel"); d.put("process", "Diesel (transport / DG set)"); d.put("ratePerUnit", 92);
                d.put("unit", "per litre"); d.put("ghgFactor", DIESEL);
            }
            if (!hasUnit(pw, RE_GAS_FIRST)) {
                ObjectNode d = pw.addObject();
                d.put("id", "seed-gas"); d.put("process", "PNG / Natural gas (furnace)"); d.put("ratePerUnit", 55);
                d.put("unit", "per SCM"); d.put("ghgFactor", GAS);
            }
            ArrayNode tr = seedList(transport);
            for (JsonNode t : tr) {
                noNull(t);
                if (!(t instanceof ObjectNode o)) continue;
                String v = str(or(get(o, "vehicle"), "")) + " " + str(or(get(o, "route"), ""));
                Object km0 = get(o, "kmpl");
                if (nullish(km0) || isEmptyStr(km0)) {
                    o.put("kmpl", find(v, "ace|pick ?up|tempo|lcv") ? 16
                            : (find(v, "trailer|32 ?ft|40 ?ft|container") ? 4 : (find(v, "truck|ft") ? 7 : 8)));
                }
                Object d0 = get(o, "distanceKm");
                if (nullish(d0) || isEmptyStr(d0)) {
                    String route = str(or(get(o, "route"), ""));
                    Matcher m = RE_KM_RANGE.matcher(route);
                    double oneWay = 50;
                    if (m.find()) oneWay = Double.parseDouble(m.group(2));
                    else {
                        m = RE_KM.matcher(route);
                        if (m.find()) oneWay = Double.parseDouble(m.group(1));
                    }
                    o.put("distanceKm", oneWay * 2);   // delivery and back
                }
            }
            ArrayNode bg = seedPk(bag, "desc", n -> find(n, "woven|reus") ? new Object[]{"pp", 0.15}
                    : (find(n, "poly|ldpe|film") ? new Object[]{"ldpe", 0.02} : new Object[]{"ldpe", 0.03}));
            ArrayNode bn = seedPk(bin, "binType", n -> find(n, "large|big") ? new Object[]{"pp", 3.0}
                    : (find(n, "small") ? new Object[]{"pp", 1.5} : new Object[]{"pp", 2.0}));
            ArrayNode pl = seedPk(pallet, "desc", n -> find(n, "plastic|hdpe") ? new Object[]{"hdpe", 18.0} : new Object[]{"wood", 20.0});
            ArrayNode tl = seedPk(trolley, "trolleyType", n -> find(n, "alu") ? new Object[]{"al", 25.0} : new Object[]{"steel", 45.0});
            return new Lists(pw, tr, bg, bn, pl, tl);
        });
    }

    private static boolean find(String text, String regex) {
        return Pattern.compile(regex, CI).matcher(text).find();
    }

    /** LS.get(key, []) || [] as a list of its own (the seeding changes it). */
    private static ArrayNode seedList(JsonNode v) {
        if (v == null || !truthy(JsV.of(v))) return F.arrayNode();
        if (v instanceof ArrayNode a) return a.deepCopy();
        throw new GhgFail("not a list");
    }

    private static boolean hasUnit(ArrayNode rows, Pattern re) {
        for (JsonNode r : rows) {
            noNull(r);
            if (re.matcher(lower(or(get(r, "unit"), ""))).find()) return true;
        }
        return false;
    }

    private static ArrayNode seedPk(JsonNode v, String nameKey, java.util.function.Function<String, Object[]> pick) {
        ArrayNode rows = seedList(v);
        for (JsonNode r : rows) {
            noNull(r);
            if (!(r instanceof ObjectNode o)) continue;
            Object w = get(o, "weightKg");
            if (!truthy(get(o, "ghgMat")) || nullish(w) || isEmptyStr(w)) {
                Object[] s = pick.apply(str(or(get(o, nameKey), "")));
                if (!truthy(get(o, "ghgMat"))) o.put("ghgMat", (String) s[0]);
                if (nullish(w) || isEmptyStr(w)) o.put("weightKg", (Double) s[1]);
            }
        }
        return rows;
    }

    // ===================================================================
    // Power & fuel -- tariff, grid, diesel and gas factors
    // ===================================================================

    /** ghgPowerDefault(unit) */
    private static Double powerDefault(Object unit) {
        String u = lower(or(unit, ""));
        if (RE_KWH.matcher(u).find()) return GRID;
        if (RE_DIESEL.matcher(u).find()) return DIESEL;
        if (RE_GAS_DEF.matcher(u).find()) return GAS;
        if (RE_LPG.matcher(u).find()) return LPG;
        return null;
    }

    /** One costing's view of Power & Fuel. */
    static final class Power {
        private final JsonNode raw;
        private final Vals vals;
        Power(JsonNode raw, Vals vals) { this.raw = raw; this.vals = vals; }

        /** ghgPowerRows(): LS.get(K.power, []) || [] */
        private ArrayNode rows() {
            return jsList(raw);
        }

        private List<JsonNode> matching(Pattern re) {
            List<JsonNode> out = new ArrayList<>();
            for (JsonNode r : rows()) {
                noNull(r);
                if (re.matcher(lower(or(get(r, "unit"), ""))).find()) out.add(r);
            }
            return out;
        }

        private static Double factor(JsonNode r) {
            Double v = ghgNum(get(r, "ghgFactor"));
            return v != null ? v : powerDefault(get(r, "unit"));
        }

        private double first(Pattern re, double def) {
            List<JsonNode> m = matching(re);
            Double f = m.isEmpty() ? null : factor(m.get(0));
            return f != null ? f : def;
        }

        // The Power & Fuel line's own figure is the recommended one; a figure typed on the sheet wins.
        double gridRec() { return first(RE_KWH, GRID); }
        double dieselRec() { return first(RE_DIESEL, DIESEL); }
        double gasRec() { return first(RE_GAS_FIRST, GAS); }
        double grid() { Double t = vals.typed("grid"); return t != null ? t : gridRec(); }
        double diesel() { Double t = vals.typed("diesel"); return t != null ? t : dieselRec(); }
        double gas() { Double t = vals.typed("gas"); return t != null ? t : gasRec(); }
        double elecPct() { return vals.used("elecPct", ELEC_PCT); }
        double convPct() { return vals.used("convPct", CONV_PCT); }

        /** ghgTariff(process): a tariff typed on the sheet, else that process's electricity line, else the first, else 9.5 */
        double tariff(Object process) {
            Double typed = vals.typed("tariff");
            if (typed != null && typed > 0) return typed;
            return tariffRec(process);
        }

        double tariffRec(Object process) {
            String p = Js.trim(str(or(process, ""))).toLowerCase(Locale.ROOT);
            List<JsonNode> rows = matching(RE_KWH);
            JsonNode hit = null;
            if (!p.isEmpty()) {
                for (JsonNode r : rows) {
                    String q = Js.trim(str(or(get(r, "process"), ""))).toLowerCase(Locale.ROOT);
                    if (!q.isEmpty() && (q.equals(p) || p.contains(q) || q.contains(p))) { hit = r; break; }
                }
            }
            JsonNode src = hit != null ? hit : (!rows.isEmpty() ? rows.get(0) : EMPTY);
            Double t = ghgNum(get(src, "ratePerUnit"));
            return (t != null && t != 0 && t > 0) ? t : TARIFF;
        }

        /** ghgElecShare(rate, elecPct, process).perHr: the electricity share of an hourly rate */
        double elecShare(Object rateRsHr, Object elecPct, Object process) {
            return elecShareOf(rateRsHr, elecPct, process).perHr();
        }

        /** ghgElecShare(...): perHr, and its how text ("₹450/hr × 50% electricity ÷ ₹9.50/kWh = ...") */
        PerHr elecShareOf(Object rateRsHr, Object elecPct, Object process) {
            Double pct = ghgNum(elecPct);
            if (pct == null) pct = elecPct();
            double rate = num(rateRsHr);
            if (rate == 0 || Double.isNaN(rate)) rate = 0;
            double tariff = tariff(process);
            double kwh = rate * pct / 100 / tariff;
            Seg how = seg("₹").num(rateRsHr).t("/hr × " + nts(JsV.toFixedNum(pct, 1)) + "% electricity ÷ ₹").num(tariff)
                    .t("/kWh = ").ghg(kwh, 2).t(" kWh × " + nts(grid()) + " kg/kWh");
            return new PerHr(kwh * grid(), how);
        }
    }

    // ===================================================================
    // Machines -- ghgMhrPerHr(), ghgMachineOf(), computeMachineMHR()
    // ===================================================================

    /** MHR_MACHINE_FIELDS: key -> [fromStd, noStd, default] */
    static final Map<String, Object[]> FIELDS = new HashMap<>();
    static {
        Object[][] t = {
                {"investmentCost", false, true, UNDEF}, {"installPct", true, false, 10.0},
                {"buildingInvestment", false, true, UNDEF}, {"lifetimeYears", true, false, 20.0},
                {"lifetimeExceeded", true, false, "No"}, {"residualPct", true, false, 10.0},
                {"interestPct", true, false, 6.5}, {"buildingDepPct", true, false, 2.0},
                {"floorSpaceRate", true, false, 14.0}, {"floorSpaceArea", false, true, 0.0},
                {"energyRate", true, false, 7.5}, {"energyConsumption", false, true, 0.0},
                {"dutyCyclePct", false, true, UNDEF}, {"airRate", true, false, 1.2},
                {"airConsumption", false, false, 0.0}, {"waterRate", true, false, 18.0},
                {"waterConsumption", false, false, 0.0}, {"gasRate", true, false, 60.0},
                {"gasConsumption", false, false, 0.0}, {"otherConsumables", true, false, 3.0},
                {"maintenancePct", true, false, 3.0}, {"insurancePct", true, false, 0.5},
                {"daysInYear", false, false, 365.0}, {"sundays", false, false, 52.0},
                {"holidays", false, false, 15.0}, {"shifts", false, false, 2.0},
                {"shiftHrs", false, false, 7.5}, {"utilisationPct", false, false, 85.0}};
        for (Object[] r : t) FIELDS.put((String) r[0], new Object[]{r[1], r[2], r[3]});
    }

    /** mhrStdOf(field) */
    static Object stdOf(String key, JsonNode std) {
        Object[] f = FIELDS.get(key);
        if ((Boolean) f[1]) return "";
        Object v = get(std, key);
        if (!nullish(v) && !isEmptyStr(v)) return v;
        return f[2] != UNDEF ? f[2] : "";
    }

    /** computeMachineMHR(m).productionMHR */
    static double productionMhr(JsonNode m, JsonNode std) {
        if (strictEq(get(m, "mhrMode"), "direct")) return pf0(get(m, "directProdMHR"));
        java.util.function.ToDoubleFunction<String> g = k -> {
            Object[] fld = FIELDS.get(k);
            if (fld != null && (Boolean) fld[0]) {
                double sv = pf(stdOf(k, std));
                return Double.isFinite(sv) ? sv : 0;
            }
            Object v = get(m, k);
            if (nullish(v) || isEmptyStr(v)) {
                if (fld != null) v = stdOf(k, std);
            }
            double n = pf(v);
            return Double.isFinite(n) ? n : 0;
        };
        double investment = g.applyAsDouble("investmentCost");
        double installCost = investment * (g.applyAsDouble("installPct") / 100);
        double buildingInvestment = g.applyAsDouble("buildingInvestment");
        double lifetime = g.applyAsDouble("lifetimeYears");
        boolean lifetimeExceeded = str(or(stdOf("lifetimeExceeded", std), "No")).toLowerCase(Locale.ROOT).equals("yes");
        double residualPct = g.applyAsDouble("residualPct") / 100;
        double interestPct = g.applyAsDouble("interestPct") / 100;
        double buildingDepPct = g.applyAsDouble("buildingDepPct") / 100;
        double floorSpaceRate = g.applyAsDouble("floorSpaceRate"), floorSpaceArea = g.applyAsDouble("floorSpaceArea");
        double energyRate = g.applyAsDouble("energyRate"), energyConsumption = g.applyAsDouble("energyConsumption"),
                dutyCycle = g.applyAsDouble("dutyCyclePct") / 100;
        double airRate = g.applyAsDouble("airRate"), airCons = g.applyAsDouble("airConsumption");
        double waterRate = g.applyAsDouble("waterRate"), waterCons = g.applyAsDouble("waterConsumption");
        double gasRate = g.applyAsDouble("gasRate"), gasCons = g.applyAsDouble("gasConsumption");
        double otherConsumables = g.applyAsDouble("otherConsumables");
        double maintenancePct = g.applyAsDouble("maintenancePct") / 100, insurancePct = g.applyAsDouble("insurancePct") / 100;
        double daysInYear = g.applyAsDouble("daysInYear"), sundays = g.applyAsDouble("sundays"), holidays = g.applyAsDouble("holidays");
        double shifts = g.applyAsDouble("shifts"), shiftHrs = g.applyAsDouble("shiftHrs"), utilisation = g.applyAsDouble("utilisationPct") / 100;

        double netWorkingDays = daysInYear - sundays - holidays;
        double netWorkingHrs = netWorkingDays * shifts * shiftHrs;
        double monthlyProductiveHrs = netWorkingHrs * utilisation / 12;
        double annualProductiveHrs = netWorkingHrs * utilisation;

        double depMachine = (annualProductiveHrs == 0 || lifetimeExceeded || lifetime == 0) ? 0
                : (investment * (1 - residualPct) + installCost) / lifetime / annualProductiveHrs;
        double depBuilding = (buildingInvestment == 0 || annualProductiveHrs == 0) ? 0
                : buildingInvestment * buildingDepPct / annualProductiveHrs;
        double floorSpace = (depBuilding > 0 || monthlyProductiveHrs == 0) ? 0
                : floorSpaceArea * floorSpaceRate / monthlyProductiveHrs;
        double interest = (annualProductiveHrs == 0 || lifetimeExceeded) ? 0
                : (investment + installCost) / 2 * interestPct / annualProductiveHrs;
        double utilities = (airRate * airCons + waterRate * waterCons + gasRate * gasCons);
        double maintenanceFull = annualProductiveHrs != 0 ? (investment * maintenancePct / annualProductiveHrs) : 0;
        double insuranceFull = annualProductiveHrs != 0 ? (insurancePct * investment / annualProductiveHrs) : 0;
        double energyFull = energyConsumption * dutyCycle * energyRate;
        double[] lines = {depMachine, depBuilding, floorSpace, interest, energyFull * 1, utilities * 1,
                maintenanceFull * 1, insuranceFull, otherConsumables};
        double s = 0;
        for (double l : lines) s = s + l;
        return s;
    }

    /** ghgMachineOf(m): kW x duty cycle x grid factor (+ gas), or the electricity share of its MHR */
    private static double machinePerHr(JsonNode m, Power pw, JsonNode std) {
        return machineOf(m, pw, std).perHr();
    }

    private static PerHr machineOf(JsonNode m, Power pw, JsonNode std) {
        Double kw = ghgNum(get(m, "energyConsumption")), duty = ghgNum(get(m, "dutyCyclePct"));
        boolean direct = strictEq(get(m, "mhrMode"), "direct");
        if (direct) kw = null;
        if (!(kw != null && kw > 0)) {
            double r = productionMhr(m, std);
            double rate = direct ? zeroIfNaN(num(get(m, "directProdMHR"))) : r;
            return pw.elecShareOf(rate, null, get(m, "machineType"));
        }
        double d = (duty == null || duty <= 0) ? 100 : duty;
        double kwh = kw * d / 100;
        Double g0 = ghgNum(get(m, "gasConsumption"));
        double gas = Math.max((g0 == null || g0 == 0) ? 0 : g0, 0);
        Seg how = seg(nts(kw) + " kW × " + nts(d) + "% duty = ").ghg(kwh, 2).t(" kWh × " + nts(pw.grid()) + " kg/kWh"
                + (gas != 0 ? " + gas " + nts(gas) + " SCM × " + nts(pw.gas()) : ""));
        return new PerHr(kwh * pw.grid() + gas * pw.gas(), how);
    }

    private static double zeroIfNaN(double v) {
        return (v == 0 || Double.isNaN(v)) ? 0 : v;
    }

    private static final Pattern MM_PREFIX = Pattern.compile("^mm_");
    private static final Pattern MM_SUFFIX = Pattern.compile("_(prod|setup)\\z");

    /** ghgMhrPerHr(mrow) */
    private static double mhrPerHr(JsonNode mrow, Power pw, RefData ref) {
        return mhrOf(mrow, pw, ref).perHr();
    }

    private static PerHr mhrOf(JsonNode mrow, Power pw, RefData ref) {
        if (truthy(get(mrow, "fromMachineMaster"))) {
            String mid = MM_SUFFIX.matcher(MM_PREFIX.matcher(str(or(get(mrow, "id"), ""))).replaceFirst("")).replaceFirst("");
            JsonNode mach = null;
            for (JsonNode x : jsList(ref.raw("pct_mhr_machines"))) {
                noNull(x);
                if (mach == null && strictEq(get(x, "id"), mid)) mach = x;
            }
            if (mach != null) return machineOf(mach, pw, stdAll(ref));
            return pw.elecShareOf(get(mrow, "ratePerHr"), null, get(mrow, "process"));
        }
        return pw.elecShareOf(get(mrow, "ratePerHr"), get(mrow, "elecPct"), get(mrow, "process"));
    }

    /** mhrStdAll(): the plant standards when they are an object, else none */
    static JsonNode stdAll(RefData ref) {
        JsonNode o = ref.raw("pct_mhr_standards");
        return (o != null && o.isContainerNode()) ? o : EMPTY;
    }

    // ===================================================================
    // RM factors -- rmtGhgForRmCode() over the costing sources of "5. Costing of RM"
    // ===================================================================

    /** One costable material: its RM code (as compared), GHG figure, core material and name hint. */
    record Mat(Object rmCode, Object ghg, boolean hasGhg, Object core, Object name, String key) {}

    /** rmtCostingSourceMaterials(): approved Material Master rows, then SAP rows not already there. */
    static List<Mat> costingMaterials(RefData ref) {
        return ref.memo("ghg.materials", () -> {
            List<Mat> out = new ArrayList<>();
            java.util.Set<String> seen = new java.util.HashSet<>();
            JsonNode mm = ref.raw("rmt_material_master");
            ArrayNode master = (mm == null || mm.isNull()) ? F.arrayNode() : jsList(mm);
            for (JsonNode m : master) {
                noNull(m);   // rmtNormalizeMaterialUnits reads every row
            }
            for (JsonNode m : master) {
                Object status = or(get(m, "status"), "Approved");
                boolean enabled = !truthy(JsV.of(m)) || !strictEq(get(m, "enabled"), false);
                if (!strictEq(status, "Approved") || !enabled) continue;
                Object supplier = fixedSupplier(m, "supplier");
                if (truthy(get(m, "rmCode"))) seen.add(keyMake(get(m, "rmCode"), supplierCodeDisplay(supplier, get(m, "supplierCode"))));
                out.add(new Mat(rmCodeOf(m), get(m, "ghgEmissions"), true, get(m, "coreMaterial"),
                        or(get(m, "rmNameDesign"), get(m, "description")), str(or(get(m, "rmCode"), ""))));
            }
            JsonNode sapRaw = ref.raw("rmt_sap_approved_rm");
            ArrayNode sap = (sapRaw == null || sapRaw.isNull()) ? F.arrayNode() : lsStrict(sapRaw);
            for (JsonNode r : sap) {
                if (!truthy(JsV.of(r)) || !truthy(get(r, "rmCode"))) continue;
                if (!strictEq(or(get(r, "status"), "Waiting for Approval"), "Approved")) continue;
                if (strictEq(get(r, "enabled"), false)) continue;
                Object supplierName = fixedSupplier(r, "supplierName");
                Object supplierCode = or(get(r, "supplierCode"), "");
                Object display = supplierCodeDisplay(or(supplierName, ""), supplierCode);
                // rmtRmCodeOf(): the composite key's RM code part
                Object code = rmCodeOfValue(get(r, "rmCode"));
                String k = keyMake(code, display);
                if (seen.contains(k)) continue;
                seen.add(k);
                Object nameDesign = or(get(r, "rmNameDesign"), get(r, "rmCode"));
                // V8: a SAP supplier line carries its own GHG typed on "5. Costing of RM" too (its costing key: code~~supplier)
                out.add(new Mat(code, get(r, "ghgEmissions"), true, UNDEF, or(nameDesign, or(get(r, "rmNameDesign"), "")),
                        keyMake(code, or(or(get(r, "supplierCode"), get(r, "supplierName")), ""))));
            }
            return out;
        });
    }

    /** rmtFixSupplier10008280Name(): one supplier code always shows its registered name. */
    private static Object fixedSupplier(JsonNode r, String field) {
        if (Js.trim(str(or(get(r, "supplierCode"), ""))).equals(SUP_CODE_10008280)) return SUP_NAME_10008280;
        return get(r, field);
    }

    /** rmtSupplierCodeDisplay(m): "Market" is supplier 100000 */
    private static Object supplierCodeDisplay(Object supplier, Object supplierCode) {
        Object name = or(supplier, "Market");
        if (strictEq(name, "Market")) return "100000";
        return or(supplierCode, "");
    }

    private static String keyMake(Object rmCode, Object supplierCode) {
        return (nullish(rmCode) ? "" : str(rmCode)) + "~~" + (nullish(supplierCode) ? "" : str(supplierCode));
    }

    /** rmtRmCodeOf(x) for a material row */
    private static Object rmCodeOf(JsonNode m) {
        if (!(m != null && m.isContainerNode())) return str(JsV.of(m));
        Object s = or(or(get(m, "__rmCodeDisp"), get(m, "rmCode")), "");
        return rmCodeOfValue(s);
    }

    private static Object rmCodeOfValue(Object s) {
        if (s instanceof String t) {
            int i = t.indexOf("~~");
            return i == -1 ? t : t.substring(0, i);
        }
        if (s instanceof ArrayNode) return s;          // never equal to a code
        throw new GhgFail("RM code is not text");
    }

    /**
     * V8 (Amit, 2026-11-09): an RM line on a part sheet takes its GHG per kg from "7. RM Base Rate" only -- the RM
     * price certificate's GHG (tab 5's value + conversion, RmGhgEngine); null when the RM has no approved certificate.
     */
    static Double rmFactor(Object code, RefData ref) {
        if (Js.trim(str(or(code, ""))).isEmpty()) return null;
        return RmGhgEngine.forCode(code, ref);
    }

    /**
     * V8 (Amit, 2026-11-09): the GHG "5. Costing of RM" shows for one costing line (its key: the RM code, or
     * CODE~~SUPPLIER for a SAP supplier line) -- typed on that row, else the reference table (rmtGhgFallback).
     */
    static Double tab5ForKey(String costKey, RefData ref) {
        String k = costKey == null ? "" : costKey;
        for (Mat m : costingMaterials(ref)) {
            if (!k.equals(m.key())) continue;
            Object gv = m.ghg();
            if (m.hasGhg() && !nullish(gv) && !isEmptyStr(gv)) {
                double t = pf(gv);
                double n = Double.isNaN(t) ? 0 : t;   // toNum()
                if (Double.isFinite(n)) return n;
            }
            return fallback(str(m.rmCode()), m.core(), m.name());
        }
        return fallback(RmGhgEngine.code(k), UNDEF, UNDEF);
    }

    /** rmtGhgFallback(code, coreMaterial, name): the reference table by RM code, core material, name keyword, else GP steel */
    static Double fallback(String c, Object core, Object name) {
        Double v = BY_RMCODE.get(c);
        if (v == null) {
            String cm = Js.trim(str(or(core, ""))).toLowerCase(Locale.ROOT);
            if (!cm.isEmpty() && BY_CORE.containsKey(cm)) v = BY_CORE.get(cm);
        }
        if (v == null) {
            String nm = str(or(name, ""));
            if (!nm.isEmpty() && find(nm, "ppgi")) v = 2.9;
        }
        if (v == null) v = BY_RMCODE.get("STEMFEGP0COI1010");
        return Double.isFinite(v) ? v : null;
    }

    /** ghgMixFactor(row): the RM code's factor, or the ratio-weighted factor of a melt mix */
    private static Object[] mixFactor(JsonNode row, RefData ref) {
        List<JsonNode> mixes = new ArrayList<>();
        for (JsonNode m : jsList(row.isObject() ? row.get("mixes") : null)) {
            if (truthy(JsV.of(m)) && !Js.trim(str(or(get(m, "rmCodeSel"), ""))).isEmpty()) mixes.add(m);
        }
        if (mixes.isEmpty()) return new Object[]{rmFactor(get(row, "rmCodeSel"), ref), or(get(row, "rmCodeSel"), "")};
        double s = 0, t = 0;
        StringBuilder code = new StringBuilder();
        for (JsonNode m : mixes) {
            Double g = rmFactor(get(m, "rmCodeSel"), ref);
            double r = num(get(m, "ratio"));
            if (!(r > 0)) r = 100.0 / mixes.size();
            if (g != null) { s += g * r; t += r; }
        }
        for (int i = 0; i < mixes.size(); i++) {
            if (i > 0) code.append(" + ");
            code.append(str(get(mixes.get(i), "rmCodeSel")));
        }
        return new Object[]{t > 0 ? (Double) (s / t) : null, code.toString()};
    }

    /** ghgRmLines(sheet, materials): one line per raw material row -> [label, kg CO2e, kg, code, basis, factor] */
    private static List<Object[]> rmLines(JsonNode sheet, RefData ref) {
        List<Object[]> out = new ArrayList<>();
        ArrayNode rows = jsList(sheet.isObject() ? sheet.get("rmRows") : null);
        ArrayNode materials = ref.list("pct_material");
        for (int i = 0; i < rows.size(); i++) {
            JsonNode row = rows.get(i);
            if (!truthy(JsV.of(row))) continue;
            double kg;
            Seg basis;
            JsonNode shape = row.isObject() ? row.get("shape") : null;
            if (shape != null && truthy(JsV.of(shape)) && strictEq(get(shape, "type"), "casting")) {
                // V4 (Amit): the GHG quantity is the Gross Wt the RM cost is worked out on -- for a
                // casting the whole pour (net + runner / gate + melt loss), as "Total Wt" shows it.
                Map<String, Double> cw = PartCostEngine.castWeights(row);
                kg = cw.get("totalWt");
                basis = seg("gross weight (net ").ghg(cw.get("netRm"), null).t(" + runner ").ghg(cw.get("gate"), null)
                        .t(" + melt loss ").ghg(cw.get("lossWt"), null).t(" kg)");
            } else {
                JsonNode mat = null;
                for (JsonNode m : materials) {
                    noNull(m);
                    if (strictEq(get(m, "id"), get(row, "materialId"))) { mat = m; break; }
                }
                Object ds = get(row, "densitySel");
                Object density;
                if (!isEmptyStr(ds) && !nullish(ds)) density = pf0(ds);
                else {
                    double reg = pf(PartCostEngine.densityFor(ref, or(get(row, "rmCodeSel"), ""), or(get(row, "rmNameSel"), "")));
                    density = (reg != 0 && !Double.isNaN(reg)) ? (Object) reg : (mat != null ? get(mat, "density") : (Object) 0.0);
                }
                // computeGrossWeightKg(row.shape, ...) reads shape.type: a row with no shape fails
                if (shape == null || shape.isNull()) throw new GhgFail("RM row without a shape");
                Object npu = get(row, "numPerUnit");
                kg = num(PartCostEngine.grossWeightKg(shape, density)) * (nullish(npu) ? 1 : num(npu));
                double nw = num(get(row, "netWt"));
                if (!(kg > 0) && nw > 0) { kg = nw; basis = seg("net weight (no gross weight on the line)"); }
                else basis = seg("gross weight (scrap to recycler, no credit)");
            }
            Object[] mf = mixFactor(row, ref);
            Double auto = (Double) mf[0];
            // V8 (Amit, 2026-11-09): "tab 7 only" -- a factor typed on the part's RM line is no longer used.
            Double f = auto;
            String code = truthy(mf[1]) ? str(mf[1]) : "—";
            out.add(new Object[]{"RM " + (i + 1) + " · " + code, f != null ? kg * f : 0.0, kg, code, basis, f, i});
        }
        return out;
    }

    /** ghgWireLine(r, wireRm).ghg: copper / tin / PVC per wire line */
    private static double wireLine(JsonNode r, JsonNode wireRm, RefData ref, Vals vals, Seg how) {
        double tot = 0;
        Map<String, String> names = Map.of("cu", "Copper", "tin", "Tin", "pvc", "PVC");
        for (String m : List.of("cu", "tin", "pvc")) {
            double netKg = BopBomEngine.wireNetG(r, ref, m) / 1000;
            if (netKg == 0 || Double.isNaN(netKg)) continue;
            double loss = pf0(get(r, m + "Loss"));
            double gross = netKg * (1 + loss / 100);
            Object code = UNDEF;
            if (wireRm != null && truthy(JsV.of(wireRm))) {
                JsonNode wm = JsV.node(wireRm, m);
                if (wm != null && truthy(JsV.of(wm))) code = get(wm, "rmCodeSel");
            }
            Double f = rmFactor(code, ref);
            if (f == null) f = vals.used(m, WIRE_DEF.get(m));
            tot += gross * f;
            if (!how.a.isEmpty()) how.t(" + ");
            how.t(names.get(m) + " ").ghg(gross * 1000, 1).t(" g × " + nts(JsV.toFixedNum(f, 3)));   // V8: a "7." factor shown to 3 decimals
        }
        return tot;
    }

    private static double sum(List<Object[]> rows) {
        double s = 0;
        for (Object[] r : rows) {
            double v = (Double) r[1];
            s += (v == 0 || Double.isNaN(v)) ? 0 : v;
        }
        return s;
    }

    private static String qtyText(Object q) {
        return str(or(q, 0.0));
    }

    private static double sobOf(JsonNode row) {
        Object sob = get(row, "sob");
        return (nullish(sob) || isEmptyStr(sob)) ? 100 : pf0(sob);
    }

    // ===================================================================
    // The footprint
    // ===================================================================

    /** Inputs from the cost stages (the x of pctGhgCompute). */
    record Costs(String g, double netWt, double netRmCost, double processCost, double otherTotal, double preSubtotal,
                 ObjectNode bopBom) {}

    /** pctGhgCompute(x), or null when the app's GHG step would fail. */
    /** How deep a part's Approved BOP lines may reach into other parts' costings (a part inside a part ...). */
    private static final ThreadLocal<Integer> CHILD_DEPTH = ThreadLocal.withInitial(() -> 0);

    /**
     * V7: an approved part's GHG per part -- its approved costing sheet costed
     * by the Part Cost engine (raw material, BOP, process, packing, rejection),
     * once per request. Null when it cannot be had (then the frozen GHG, else
     * spend-based, as before).
     */
    static Double partGhgPerPart(JsonNode rec, RefData ref, String register) {
        JsonNode sheet = rec == null ? null : rec.get("sheet");
        if (!(sheet instanceof ObjectNode so) || CHILD_DEPTH.get() >= 4) return null;
        String key = register + "." + str(get(rec, "id")) + "." + str(get(rec, "approvedOn"));
        // the request's own table (worked out outside it, so a part inside a part can use it too)
        Map<String, Double[]> seen = ref.memo("ghg.partPerPart", java.util.concurrent.ConcurrentHashMap::new);
        Double[] hit = seen.get(key);
        if (hit != null) return hit[0];
        Double v = null;
        CHILD_DEPTH.set(CHILD_DEPTH.get() + 1);
        try {
            ObjectNode r = PartCostEngine.calc(so.deepCopy(), ref, register);
            JsonNode g = r.get("ghg");
            JsonNode t = (g != null && g.isObject()) ? g.get("total") : null;
            if (t != null && t.isNumber() && Double.isFinite(t.doubleValue())) v = t.doubleValue();
        } catch (RuntimeException e) {
            v = null;
        } finally {
            CHILD_DEPTH.set(CHILD_DEPTH.get() - 1);
        }
        seen.put(key, new Double[]{v});
        return v;
    }

    static ObjectNode calc(ObjectNode pc, RefData ref, String register, Costs x) {
        try {
            return compute(pc, ref, register, x);
        } catch (RuntimeException e) {
            return null;   // the app shows no GHG for the sheet
        }
    }

    /** The edit mark of a table line (V4): which cell the page lets you type into. */
    private static ObjectNode edit(String kind, int i, Double typed, Double auto) {
        ObjectNode e = F.objectNode();
        e.put("k", kind);
        e.put("i", i);
        if (typed == null) e.putNull("v"); else e.put("v", typed);
        if (auto == null) e.putNull("a"); else e.put("a", auto);
        return e;
    }

    private static Object[] withEdit(Object[] line, ObjectNode e) {
        Object[] o = java.util.Arrays.copyOf(line, 6);
        o[5] = e;
        return o;
    }

    private static ObjectNode compute(ObjectNode pc, RefData ref, String register, Costs x) {
        Lists L = lists(ref);
        Vals vals = new Vals(ref.raw("pct_ghg_values"), pc.get("ghgEdit"));
        Power pw = new Power(L.power(), vals);
        final double SPEND = vals.used("spend", GhgEngine.SPEND);
        String g = x.g();
        Map<String, List<Object[]>> T = new java.util.LinkedHashMap<>();

        // 1 Raw material
        List<Object[]> rm = new ArrayList<>();
        JsonNode wh = pc.get("wireHarness");
        boolean whOn = wh != null && truthy(JsV.of(wh)) && truthy(get(wh, "enabled"));
        if ((g.equals("1") || g.equals("2") || g.equals("3")) && !(g.equals("3") && whOn)) {
            for (Object[] l : rmLines(pc, ref)) {
                Double f = (Double) l[5];
                // V8 (Amit, 2026-11-09): the factor is "7. RM Base Rate"'s (the RM price certificate's GHG); no typing on the line.
                rm.add(line((String) l[0], new Seg().ghg((Double) l[2], null).t(" kg"), (Seg) l[4],
                        seg(f == null ? "no approved RM price certificate (7. RM Base Rate)" : nts(JsV.toFixedNum(f, 3)) + " kg/kg (7. RM Base Rate)"), (Double) l[1]));
            }
        } else if (g.equals("3") && whOn) {
            double nrc = x.netRmCost();
            rm.add(line("Wire harness (core / branch lines)", seg("—"), seg("no weights on this route"),
                    seg("spend-based " + nts(SPEND) + " kg/₹"), ((nrc == 0 || Double.isNaN(nrc)) ? 0 : nrc) * SPEND));
        }
        T.put("rm", rm);
        double hRm = sum(rm);

        // BOM (wire / proprietary groups)
        List<Object[]> bom = new ArrayList<>();
        if (BopBomEngine.isBomGroup(g)) {
            ArrayNode rows = jsList(pc.get("bomRows"));
            for (int i = 0; i < rows.size(); i++) {
                JsonNode r = rows.get(i);
                noNull(r);
                double q = pf0(get(r, "qty"));
                Object nm = or(or(or(get(r, "code"), get(r, "name")), get(r, "wireKey")), "Line " + (i + 1));
                JsonNode sheet = r.isObject() ? r.get("sheet") : null;
                if (strictEq(get(r, "kind"), "wire")) {
                    Seg how = new Seg();
                    double w = wireLine(r, pc.get("wireRm"), ref, vals, how);
                    String s = str(nm);
                    int k = s.indexOf("~~");
                    bom.add(line(k == -1 ? s : s.substring(0, k), seg("qty " + nts(q)), how.a.isEmpty() ? seg("no wire grade") : how,
                            seg("material"), w * q));
                } else if (sheet != null && truthy(JsV.of(sheet)) && truthy(get(sheet, "rmRows")) && !strictEq(get(r, "kind"), "bop")) {
                    double s = 0;
                    Seg how = new Seg();
                    List<Object[]> ls = rmLines(sheet, ref);
                    for (int li = 0; li < ls.size(); li++) {
                        Object[] l = ls.get(li);
                        s = s + (Double) l[1];
                        if (li > 0) how.t(" + ");
                        how.ghg((Double) l[2], null).t(" kg " + l[3]);
                    }
                    bom.add(line(str(nm), seg("qty " + nts(q)), ls.isEmpty() ? seg("no RM lines") : how, seg("its raw material"), s * q));
                } else {
                    double c = BopBomEngine.bomLineCost(r, ref);
                    bom.add(line(str(nm), seg("₹").num(c), seg("bought line"), seg("spend " + nts(SPEND) + " kg/₹"), c * SPEND));
                }
            }
        }
        T.put("bom", bom);
        double hBom = sum(bom);

        // 2 BOP
        List<Object[]> bop = new ArrayList<>();
        double hLocal = 0, hImport = 0, hApproved = 0;
        if (BopBomEngine.bopOn(g, pc)) {
            ArrayNode locals = jsList(pc.get("bopRows"));
            for (int li = 0; li < locals.size(); li++) {
                JsonNode row = locals.get(li);
                noNull(row);
                BopBomEngine.Bop b = BopBomEngine.bopResolve(get(row, "bopId"), "local", ref);
                double sob = sobOf(row);
                Double typed = Vals.pos(get(row, "ghgPerPart"));
                double c = b != null ? b.price() * num(or(get(row, "qty"), 0.0)) * sob / 100 : 0;
                double v = typed != null ? typed * num(or(get(row, "qty"), 0.0)) * sob / 100 : c * SPEND;
                if (b == null) v = c * SPEND;
                hLocal += v;
                if (b != null) bop.add(withEdit(line("Local · " + b.code() + " ×" + qtyText(get(row, "qty")), seg("₹").num(c),
                        seg(typed != null ? "GHG per part typed on this costing" : "no product data"),
                        typed != null ? new Seg().ghg(typed, null).t(" kg/part × qty × SOB") : seg("spend " + nts(SPEND) + " kg/₹"), v),
                        edit("bopLocal", li, typed, null)));
            }
            ArrayNode imps = jsList(pc.get("bopImportRows"));
            ArrayNode impCalc = (ArrayNode) x.bopBom().get("bopImportLines");
            for (int i = 0; i < imps.size(); i++) {
                JsonNode row = imps.get(i);
                noNull(row);
                double landed = impCalc.get(i).get("landed").doubleValue();
                double sob = sobOf(row);
                Double typed = Vals.pos(get(row, "ghgPerPart"));
                double c = landed * pf0(get(row, "qty")) * sob / 100;
                double v = typed != null ? typed * pf0(get(row, "qty")) * sob / 100 : c * SPEND;
                hImport += v;
                String id = str(or(get(row, "bopId"), ""));
                int k = id.indexOf("~~");
                bop.add(withEdit(line("Import · " + (k == -1 ? id : id.substring(0, k)) + " ×" + qtyText(get(row, "qty")), seg("₹").num(c),
                        seg(typed != null ? "GHG per part typed on this costing" : "no product data"),
                        typed != null ? new Seg().ghg(typed, null).t(" kg/part × qty × SOB") : seg("spend " + nts(SPEND) + " kg/₹"), v),
                        edit("bopImport", i, typed, null)));
            }
            Map<String, BopBomEngine.Approved> hits = null;
            ArrayNode apprs = jsList(pc.get("bopApprovedRows"));
            for (int ai = 0; ai < apprs.size(); ai++) {
                JsonNode row = apprs.get(ai);
                noNull(row);
                Object key = get(row, "key");
                if (!truthy(key)) continue;
                if (hits == null) hits = BopBomEngine.approvedHits(ref, register);
                BopBomEngine.Approved hit = (key instanceof String ks) ? hits.get(ks) : null;
                if (hit == null) continue;
                double sob = sobOf(row), q = pf0(get(row, "qty"));
                // paRegister().filter(r => r.id === hit.id)[0]: the first record with that id
                JsonNode reg = ref.raw(BopBomEngine.approvalsKey(register));
                JsonNode rec = null;
                if (reg instanceof ArrayNode ra) {
                    for (JsonNode r : ra) {
                        noNull(r);
                        if (rec == null && strictEq(get(r, "id"), hit.id())) rec = r;
                    }
                }
                Double own = null;
                if (rec != null) {
                    JsonNode snap = JsV.node(rec, "snap");
                    if (snap != null && truthy(JsV.of(snap))) {
                        JsonNode gh = JsV.node(snap, "ghg");
                        if (gh != null && truthy(JsV.of(gh))) {
                            Object tot = get(gh, "total");
                            if (Double.isFinite(num(tot))) own = num(tot);
                        }
                    }
                }
                // V7 (Amit, 2026-11-01): the part's own GHG per part -- its approved costing sheet's footprint
                // (raw material, process, packing, rejection), for the approval 8. Part / Material Rate shows.
                Double tab8 = rec == null ? null : partGhgPerPart(rec, ref, register);
                Double typed = Vals.pos(get(row, "ghgPerPart"));
                double c = pf0(hit.rate()) * q * sob / 100;
                Double per = typed != null ? typed : (tab8 != null ? tab8 : own);
                double v = per != null ? per * q * sob / 100 : c * SPEND;
                hApproved += v;
                String basisTxt = typed != null ? "GHG per part typed on this costing"
                        : tab8 != null ? "GHG per part of its approved costing (8. Part / Material Rate)"
                        : own != null ? "its own approved GHG" : "approved before GHG was frozen";
                bop.add(withEdit(line("Approved · " + str(hit.partCode()) + " ×" + Js.numberToString(q),
                        per != null ? new Seg().ghg(per, null).t(" kg/part") : seg("₹").num(c),
                        seg(basisTxt),
                        seg(per != null ? "× qty × SOB" : "spend " + nts(SPEND) + " kg/₹"), v),
                        edit("bopApproved", ai, typed, tab8 != null ? tab8 : own)));
            }
        }
        T.put("bop", bop);
        double hBop = hLocal + hImport + hApproved;

        // 3 Process
        List<Object[]> proc = new ArrayList<>();
        JsonNode p = pc.get("process");
        Object pMode0 = (p != null && truthy(JsV.of(p))) ? get(p, "mode") : UNDEF;
        Object pMode = truthy(pMode0) ? pMode0 : "full";
        java.util.function.Supplier<ArrayNode> mhr = () -> {
            JsonNode v = ref.raw("pct_mhr");
            return (v == null || !truthy(JsV.of(v))) ? F.arrayNode() : lsStrict(v);
        };
        if (!strictEq(pMode, "full")) {
            String what = switch (str(pMode)) {
                case "pct" -> "% of RM";
                case "bom" -> "% of BOM";
                case "bombop" -> "% of BOM + BOP";
                case "fixed" -> "direct value";
                default -> str(pMode);
            };
            PerHr es = pw.elecShareOf(x.processCost(), pw.convPct(), "");
            proc.add(line("Process cost (" + what + ")", seg("₹").num(x.processCost()), seg("no machine on the line"), noHr(es.how()), es.perHr()));
        } else {
            if (p == null || p.isNull()) throw new GhgFail("no process section");
            for (String kind : List.of("standard", "special")) {
                ArrayNode rows = jsList(p.isObject() ? p.get(kind) : null);
                for (int i = 0; i < rows.size(); i++) {
                    JsonNode row = rows.get(i);
                    noNull(row);
                    String src = ProcessEngine.mhrSrc(row, mhr.get());
                    Object oeeV = get(row, "oeePct");
                    Object oee = (nullish(oeeV) || num(oeeV) <= 0) ? (Object) 100.0 : oeeV;
                    double cavRaw = pf(get(row, "cavity"));
                    double cav = (Double.isFinite(cavRaw) && cavRaw > 0) ? cavRaw : 1;
                    String nm = str(or(get(row, "processName"), kind)) + " " + (i + 1);
                    if (src.equals("direct")) {
                        double c = pf0(get(row, "manualMainCost")) / cav;
                        PerHr e1 = pw.elecShareOf(c, null, get(row, "processName"));
                        proc.add(line(nm + " (direct cost)", seg("₹").num(c), seg("no machine data"), noHr(e1.how()), e1.perHr()));
                    } else {
                        JsonNode m = null;
                        if (!src.equals("manual")) {
                            for (JsonNode z : mhr.get()) {
                                noNull(z);
                                if (strictEq(get(z, "id"), get(row, "mhrId"))) { m = z; break; }
                            }
                        }
                        PerHr per = m != null ? mhrOf(m, pw, ref)
                                : pw.elecShareOf(or(get(row, "manualRate"), 0.0), null, get(row, "processName"));
                        double hrs = ((num(or(get(row, "cycleSec"), 0.0)) / 3600) / (num(oee) / 100)) / cav;
                        proc.add(line(nm, new Seg().ghg(hrs * 3600, 2).t(" s/part"),
                                seg(str(or(get(row, "cycleSec"), 0.0)) + " s ÷ " + str(oee) + "% OEE ÷ " + nts(cav) + " cav"),
                                new Seg().all(per.how()).t(" = ").ghg(per.perHr(), null).t(" kg/hr"), hrs * per.perHr()));
                    }
                    Object stm = get(row, "setupTimeMin");
                    if (!truthy(get(row, "setupOff")) && num(or(stm, 0.0)) > 0) {
                        JsonNode sm = null;
                        for (JsonNode z : mhr.get()) {
                            noNull(z);
                            if (strictEq(get(z, "id"), get(row, "setupMhrId"))) { sm = z; break; }
                        }
                        PerHr sp = sm != null ? mhrOf(sm, pw, ref)
                                : pw.elecShareOf(or(get(row, "setupManualRate"), 0.0), null, get(row, "processName"));
                        Object bq = get(row, "setupBatchQty");
                        Object batch = num(bq) > 0 ? bq : (Object) 1.0;
                        Object scv = get(row, "setupCavity");
                        double scRaw = pf((scv != UNDEF && !isEmptyStr(scv)) ? scv : get(row, "cavity"));
                        double sc = (Double.isFinite(scRaw) && scRaw > 0) ? scRaw : 1;
                        double sh = ((num(stm) / 60) / num(batch)) / sc;
                        proc.add(line(nm + " setup", new Seg().ghg(sh * 3600, 2).t(" s/part"),
                                seg(str(stm) + " min ÷ " + str(batch) + " pcs"),
                                new Seg().ghg(sp.perHr(), null).t(" kg/hr"), sh * sp.perHr()));
                    }
                }
            }
            for (JsonNode row : jsList(p.isObject() ? p.get("outsource") : null)) {
                noNull(row);
                Object basis = get(row, "basis");
                double nw = x.netWt();
                double c = strictEq(basis, "kg") ? pf0(get(row, "ratePerKg")) * ((nw == 0 || Double.isNaN(nw)) ? 0 : nw)
                        : (strictEq(basis, "man") ? 0 : pf0(get(row, "ratePerPc")));
                if (c == 0 || Double.isNaN(c)) continue;
                PerHr e2 = pw.elecShareOf(c, null, get(row, "desc"));
                proc.add(line(str(or(get(row, "desc"), "Post process")) + " (outsourced)", seg("₹").num(c), seg("cost only"), noHr(e2.how()), e2.perHr()));
            }
            double ot = x.otherTotal();
            if (ot != 0 && !Double.isNaN(ot)) {
                PerHr e3 = pw.elecShareOf(ot, pw.convPct(), "");
                proc.add(line("Other operations", seg("₹").num(ot), seg("cost only"), noHr(e3.how()), e3.perHr()));
            }
        }
        T.put("process", proc);
        double hProcess = sum(proc);

        // 4 Packing & freight
        List<Object[]> pack = new ArrayList<>();
        JsonNode p1 = pc.get("packing");
        leg(p1, "", L, pw, vals, SPEND, pack);
        if (p1 != null && truthy(JsV.of(p1)) && strictEq(get(p1, "route"), "indirect")) {
            if (!truthy(get(pc, "packing2"))) throw new GhgFail("second leg missing");   // created by the cost stage
            leg(pc.get("packing2"), "Leg 2 · ", L, pw, vals, SPEND, pack);
        }
        T.put("packing", pack);
        double hPacking = sum(pack);

        // 5 Rejection
        List<Object[]> rej = new ArrayList<>();
        double headRm = g.equals("5") ? 0 : (BopBomEngine.isBomGroup(g) ? hBom : hRm);
        Map<String, Double> headG = new HashMap<>();
        headG.put("rm", headRm); headG.put("bop", hBop); headG.put("bopLocal", hLocal); headG.put("bopImport", hImport);
        headG.put("bopApproved", hApproved); headG.put("process", hProcess); headG.put("packing", hPacking);
        headG.put("subtotal", headRm + hBop + hProcess + hPacking);
        Map<String, String> HN = Map.of("rm", "Raw material", "bop", "BOP", "bopLocal", "Local BOP", "bopImport", "Import BOP",
                "bopApproved", "Approved BOP", "process", "Process", "packing", "Packing", "subtotal", "Subtotal");
        JsonNode rj = pc.get("rejection");
        JsonNode lines = JsV.node(rj, "lines");
        JsonNode costLines = null, recLines = null;
        if (lines != null && lines.isObject()) {
            costLines = lines.get("cost");
            recLines = lines.get("recovery");
        }
        for (JsonNode ln : jsList(costLines)) {
            noNull(ln);
            double val = pf0(get(ln, "value"));
            Object head = get(ln, "head");
            double v;
            Seg how;
            boolean fixed = strictEq(get(ln, "basis"), "fixed");
            if (fixed) {
                v = x.preSubtotal() > 0 ? (val / x.preSubtotal()) * headG.get("subtotal") : 0;
                how = seg("₹").num(val).t(" ÷ ₹").num(x.preSubtotal()).t(" of subtotal GHG");
            } else {
                Double hv = head instanceof String hs ? headG.get(hs) : null;
                double hv0 = (hv == null || hv == 0 || hv.isNaN()) ? 0 : hv;
                v = hv0 * val / 100;
                how = seg(nts(val) + "% of ").ghg(hv0, null).t(" kg");
            }
            String hn = head instanceof String hs ? HN.get(hs) : null;
            rej.add(line("Rejection on " + (hn != null ? hn : (truthy(head) ? str(head) : "subtotal")),
                    seg(nts(val) + (fixed ? " ₹" : " %")), seg("parts scrapped"), how, v));
        }
        if (recLines != null && truthy(JsV.of(recLines)) && truthy(lengthOf(recLines))) rej.add(line("Scrap recovery", seg("—"), seg("no credit (cut-off rule)"), seg("—"), 0.0));
        T.put("rejection", rej);
        double hRejection = sum(rej);

        double hMaterial = g.equals("5") ? 0 : (BopBomEngine.isBomGroup(g) ? hBom : hRm);
        double total = hMaterial + hBop + hProcess + hPacking + hRejection;

        ObjectNode out = F.objectNode();
        out.put("total", total);
        if (x.netWt() > 0) out.put("perKg", total / x.netWt()); else out.putNull("perKg");
        out.put("material", hMaterial);
        out.put("rm", hRm);
        out.put("bom", hBom);
        out.put("bop", hBop);
        out.put("bopLocal", hLocal);
        out.put("bopImport", hImport);
        out.put("bopApproved", hApproved);
        out.put("process", hProcess);
        out.put("packing", hPacking);
        out.put("rejection", hRejection);
        out.put("tool", 0);
        out.put("finance", 0);
        ObjectNode tables = out.putObject("tables");
        T.forEach((k, rows) -> {
            ArrayNode a = tables.putArray(k);
            for (Object[] r : rows) {
                ArrayNode e = a.addArray();
                e.add((String) r[0]);
                e.add(((Seg) r[2]).a);
                e.add(((Seg) r[3]).a);
                e.add(((Seg) r[4]).a);
                e.add((Double) r[1]);
                if (r.length > 5 && r[5] != null) e.add((JsonNode) r[5]);
            }
        });
        // V4: every GHG value with its recommended figure ("2. Reference Data") and the one used on this sheet.
        ObjectNode vo = out.putObject("vals");
        putVal(vo, "grid", pw.gridRec(), pw.grid(), vals);
        putVal(vo, "tariff", pw.tariffRec(""), pw.tariff(""), vals);
        putVal(vo, "gas", pw.gasRec(), pw.gas(), vals);
        putVal(vo, "diesel", pw.dieselRec(), pw.diesel(), vals);
        putVal(vo, "elecPct", vals.rec("elecPct", ELEC_PCT), pw.elecPct(), vals);
        putVal(vo, "convPct", vals.rec("convPct", CONV_PCT), pw.convPct(), vals);
        putVal(vo, "spend", vals.rec("spend", GhgEngine.SPEND), SPEND, vals);
        for (String m : List.of("cu", "tin", "pvc")) putVal(vo, m, vals.rec(m, WIRE_DEF.get(m)), vals.used(m, WIRE_DEF.get(m)), vals);
        for (String m : List.of("ldpe", "pp", "hdpe", "board", "wood", "steel", "al"))
            putVal(vo, "pk_" + m, vals.rec("pk_" + m, PK_MATS.get(m)), vals.used("pk_" + m, PK_MATS.get(m)), vals);
        return out;
    }

    private static void putVal(ObjectNode vo, String k, double rec, double used, Vals vals) {
        ObjectNode o = vo.putObject(k);
        o.put("rec", rec);
        o.put("used", used);
        Double t = vals.typed(k);
        if (t == null) o.putNull("typed"); else o.put("typed", t);
    }

    /** x.length (an array's size, a text's length) */
    private static Object lengthOf(JsonNode v) {
        if (v instanceof ArrayNode a) return (double) a.size();
        if (v.isTextual()) return (double) v.textValue().length();
        if (v.isObject()) return get(v, "length");
        return UNDEF;
    }

    /** legGhg(p, tag): one packing & freight leg */
    private static void leg(JsonNode p0, String tag, Lists L, Power pw, Vals vals, double SPEND, List<Object[]> out) {
        if (p0 == null || !truthy(JsV.of(p0))) return;
        if (!p0.isContainerNode()) throw new GhgFail("packing leg is not a section");
        ObjectNode p = p0 instanceof ObjectNode o ? o : F.objectNode();   // a list reads as an empty leg
        if (strictEq(get(p, "mode"), "fixed")) {
            double dv = pf0(get(p, "modeValue"));
            if (dv != 0) out.add(line(tag + "Packing & freight (direct value)", seg("₹").num(dv), seg("no packaging data"),
                    seg("spend " + nts(SPEND) + " kg/₹"), dv * SPEND));
            return;
        }
        Object perBag = truthy(get(p, "useBag")) ? or(get(p, "qtyPerBag"), 1.0) : (Object) 1.0;
        double perBin = num(perBag) * (truthy(get(p, "useBin")) ? num(or(get(p, "qtyPerBin"), 1.0)) : 1);
        PackRejToolEngine.migrateTertiary(p);
        double perPal = perBin * (truthy(get(p, "usePallet")) ? num(or(get(p, "qtyPerPallet"), 1.0)) : 1);
        double perTro = perPal * (truthy(get(p, "useTrolley")) ? num(or(get(p, "qtyPerTrolley"), 1.0)) : 1);
        double perTruck = perTro * num(or(get(p, "unitsPerTruck"), 1.0));
        item(p, "useBag", L.bag(), false, "bagId", "bagLifeOverride", perBag, "bagUtilPct", "Bag", tag, vals, out);
        item(p, "useBin", L.bin(), false, "binId", "binLifeOverride", perBin, "binUtilPct", "Bin", tag, vals, out);
        // pltRows(): pallets then trolleys, every row read
        ArrayNode pal = jsList(L.pallet()), tro = jsList(L.trolley());
        for (JsonNode r : pal) noNull(r);
        for (JsonNode r : tro) noNull(r);
        item(p, "usePallet", pal, true, "palletId", "palletLifeOverride", perPal, "palletUtilPct", "Pallet", tag, vals, out);
        item(p, "useTrolley", tro, true, "trolleyId", "trolleyLifeOverride", perTro, "trolleyUtilPct", "Trolley", tag, vals, out);
        trip(L.transport(), get(p, "transportId"), "Freight", perTruck, tag, pw, out);
        if (truthy(get(p, "returnActive"))) trip(L.transport(), get(p, "returnTransportId"), "Return trip", perTruck, tag, pw, out);
    }

    private static void item(ObjectNode p, String useKey, JsonNode list0, boolean plt, String idKey, String lifeKey, Object per,
                             String utilKey, String what, String tag, Vals vals, List<Object[]> out) {
        Object id = get(p, idKey);
        if (!truthy(get(p, useKey)) || !truthy(id) || strictEq(id, "__manual__")) return;
        ArrayNode list = plt ? (ArrayNode) list0 : lsStrict(list0);
        JsonNode it = null;
        for (JsonNode z : list) {
            noNull(z);
            if (strictEq(get(z, "id"), id)) { it = z; break; }
        }
        if (it == null) return;
        // ghgItemOf(it): weight x material factor
        Double gp = null;
        Object gm = get(it, "ghgMat");
        Double mf = pkFactor(gm, vals);
        Double w = ghgNum(get(it, "weightKg"));
        if (mf != null && w != null && w >= 0) gp = w * mf;
        Object lo = get(p, lifeKey);
        Object life = (lo != null && lo != UNDEF) ? lo : or(get(it, "lifeCycles"), 1.0);
        double v = gp == null ? 0 : gp / num(or(life, 1.0)) / num(or(per, 1.0)) / util(get(p, utilKey));
        String label = plt ? str(or(get(it, what.equals("Pallet") ? "desc" : "trolleyType"), ""))
                : str(or(or(or(get(it, "desc"), get(it, "binType")), get(it, "name")), or(get(it, "trolleyType"), "")));
        Object perV = or(per, 1.0);
        out.add(line(tag + what + " · " + label, gp == null ? seg("no material / weight") : new Seg().ghg(gp, null).t(" kg/pc"),
                seg("÷ " + str(or(life, 1.0)) + " uses ÷ " + nts(jsRound(num(perV))) + " parts"),
                seg(gp == null ? "—" : str(get(it, "weightKg")) + " kg × " + nts(mf)), v));
    }

    /** Math.round(x) */
    private static double jsRound(double x) {
        if (Double.isNaN(x) || Double.isInfinite(x)) return x;
        double r = Math.floor(x + 0.5);
        return (r == 0 && (x < 0 || 1 / x < 0)) ? -0.0 : r;
    }

    private static double util(Object v) {
        double n = pf(v);
        return (Double.isFinite(n) && n > 0) ? n / 100 : 1;
    }

    private static void trip(JsonNode trs0, Object id, String what, double perTruck, String tag, Power pw, List<Object[]> out) {
        ArrayNode trs = lsStrict(trs0);
        JsonNode t = null;
        for (JsonNode z : trs) {
            noNull(z);
            if (strictEq(get(z, "id"), id)) { t = z; break; }
        }
        if (t == null) return;
        // ghgTripOf(t): km / mileage x diesel factor
        Double km = ghgNum(get(t, "distanceKm")), kmpl = ghgNum(get(t, "kmpl"));
        Double gt = (km != null && km > 0 && kmpl != null && kmpl > 0) ? km / kmpl * pw.diesel() : null;
        double v = gt == null ? 0 : gt / ((perTruck == 0 || Double.isNaN(perTruck)) ? 1 : perTruck);
        out.add(line(tag + what + " · " + str(or(get(t, "vehicle"), "")) + " " + str(or(get(t, "route"), "")),
                gt == null ? seg("no km / mileage") : new Seg().ghg(gt, 2).t(" kg/trip"),
                seg("÷ " + nts(jsRound((perTruck == 0 || Double.isNaN(perTruck)) ? 1 : perTruck)) + " parts/truck"),
                seg(gt == null ? "—" : str(get(t, "distanceKm")) + " km ÷ " + str(get(t, "kmpl")) + " km/l × " + nts(pw.diesel())), v));
    }
}
