package com.dtc.core.costing;

import com.dtc.core.Js;
import com.dtc.core.Json;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.InputStream;
import java.text.Collator;
import java.util.ArrayList;
import java.util.LinkedHashMap;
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
 * STAGE 2 of the Part Cost engine: BOM child parts (Group 3 / Group 4),
 * Standard Market BOP parts -- local, import (landed rupee rate with forex)
 * and approved (the rate approved on "7. Part Price Approval") -- and the
 * Assembly component parts. Same rules as the browser's calcAll(), line by line.
 */
final class BopBomEngine {
    private BopBomEngine() {}

    private static final JsonNodeFactory F = JsonNodeFactory.instance;
    private static final List<String> MON = List.of("Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec");
    private static final Map<String, String> REGISTER_APPROVALS = Map.of(
            "shouldcost", "pct_part_approvals", "rfq", "pct_rfq_approvals", "project", "pct_project_approvals");
    private static ArrayNode wireSeed;

    /** WM_SEED -- the wire master the app starts with when none is saved. */
    private static synchronized ArrayNode wireSeed() {
        if (wireSeed == null) {
            try (InputStream in = BopBomEngine.class.getResourceAsStream("/costing/wire_master_seed.json")) {
                wireSeed = (ArrayNode) Json.MAPPER.readTree(in);
            } catch (Exception e) {
                throw new IllegalStateException("wire master seed missing", e);
            }
        }
        return wireSeed;
    }

    static boolean isBomGroup(String g) {
        return g.equals("6") || g.equals("7");
    }

    /** pctBopOn(g) */
    static boolean bopOn(String g, ObjectNode pc) {
        if (g.equals("1")) return !strictEq(get(pc, "useBop"), false);
        return g.equals("3") || g.equals("4") || isBomGroup(g);
    }

    private static ArrayNode mustArray(ObjectNode pc, String field) {
        JsonNode v = pc.get(field);
        if (v instanceof ArrayNode a) return a;
        throw new PartCostEngine.CalcError(field + " is not a list");
    }

    private static void noNull(JsonNode x, String what) {
        if (x == null || x.isNull()) throw new PartCostEngine.CalcError("A blank row in " + what);
    }

    /** row.sob blank = single source = 100 %. */
    private static double sobPct(JsonNode row) {
        Object sob = get(row, "sob");
        return (nullish(sob) || isEmptyStr(sob)) ? 100 : pf0(sob);
    }

    // ===================================================================
    // BOM -- bomLineCost(), wireRowCost(), wireMatCost(), wireNetG()
    // ===================================================================

    private static ArrayNode wireMasterRows(RefData ref) {
        JsonNode r = ref.raw("pct_wire_master");
        if (!(r instanceof ArrayNode a) || a.isEmpty()) return wireSeed();
        return a;
    }

    /** wmFind(key) by wmKey = cableType ~~ core */
    private static JsonNode wireMasterFind(RefData ref, Object key) {
        for (JsonNode r : wireMasterRows(ref)) {
            noNull(r, "the wire master");
            String k = str(or(get(r, "cableType"), "")) + "~~" + str(or(get(r, "core"), ""));
            if (strictEq(k, key)) return r;
        }
        return null;
    }

    static double wireNetG(JsonNode row, RefData ref, String mat) {
        Object wk = get(row, "wireKey");
        JsonNode m = truthy(wk) ? wireMasterFind(ref, wk) : null;
        if (m == null) return 0;
        double perM = 0;
        if (mat.equals("cu")) perM = pf0(get(m, "cuWt"));
        if (mat.equals("tin")) perM = pf0(get(m, "tinWt"));
        if (mat.equals("pvc")) perM = pf0(get(m, "pvcWt")) + pf0(get(m, "sheathWt"));
        Object l = get(row, "lengthM");
        double len = (isEmptyStr(l) || nullish(l)) ? 0 : pf0(l);
        return perM * len;
    }

    private static double wireMatNet(JsonNode row, RefData ref, String mat) {
        double netKg = wireNetG(row, ref, mat) / 1000;
        if (netKg == 0 || Double.isNaN(netKg)) return 0;
        double rate = pf0(get(row, mat + "Rate"));
        double loss = pf0(get(row, mat + "Loss"));
        Object recV = get(row, mat + "Rec");
        double rec = (isEmptyStr(recV) || nullish(recV)) ? 0 : pf0(recV);
        boolean pct = strictEq(get(row, mat + "ScrapBasis"), "pct");
        double sVal = pf0(get(row, mat + "Scrap"));
        double grossKg = netKg * (1 + loss / 100);
        double rmCost = grossKg * rate;
        double scrapRate = pct ? (rate * sVal / 100) : sVal;
        double recovery = (grossKg - netKg) * (rec / 100) * scrapRate;
        return rmCost - recovery;
    }

    /** bomLineCost(r) */
    static double bomLineCost(JsonNode r, RefData ref) {
        noNull(r, "the BOM");
        double per;
        if (strictEq(get(r, "kind"), "wire")) {
            per = 0;
            for (String mat : List.of("cu", "tin", "pvc")) per += wireMatNet(r, ref, mat);
        } else {
            per = pf0(get(r, "cost"));
        }
        return per * pf0(get(r, "qty"));
    }

    // ===================================================================
    // BOP lookups -- bopResolve(), bopFxRateOn(), bopApprovedFind()
    // ===================================================================

    private static String keyPart(JsonNode x, String f) {
        Object v = get(x, f);
        return Js.trim(nullish(v) ? "" : str(v));
    }

    /** bopResolve(bopId, kind): the unit price, or null when the line names no known BOP. */
    static Double bopPrice(Object bopId, String kind, RefData ref) {
        Bop b = bopResolve(bopId, kind, ref);
        return b == null ? null : b.price();
    }

    /** A resolved BOP: its unit price and its house code (bopSrcNorm(): price, code). */
    record Bop(double price, String code) {}

    /** bopResolve(bopId, kind): the price list line the BOP id names, or null. */
    static Bop bopResolve(Object bopId, String kind, RefData ref) {
        if (!truthy(bopId)) return null;
        JsonNode raw = ref.raw(kind.equals("import") ? "pct_bop_cost" : "pct_bop_dev");
        ArrayNode list = raw instanceof ArrayNode a ? a : F.arrayNode();
        JsonNode hit = null;
        for (JsonNode x : list) {
            noNull(x, "the BOP price list");
            if (strictEq(keyPart(x, "bopCode") + "~~" + keyPart(x, "supplierCode"), bopId)) { hit = x; break; }
        }
        if (hit == null) {
            for (JsonNode x : list) {
                String own = keyPart(x, "supBopCode");
                if (!own.isEmpty() && strictEq(own + "~~" + keyPart(x, "supplierCode"), bopId)) { hit = x; break; }
            }
        }
        if (hit != null) return new Bop(pf0(get(hit, kind.equals("import") ? "rate" : "price")), str(or(get(hit, "bopCode"), "")));
        JsonNode legacyList = ref.raw("pct_bop");
        if (legacyList != null && !legacyList.isNull() && !(legacyList instanceof ArrayNode)) {
            throw new PartCostEngine.CalcError("The old BOP list is not a list");
        }
        if (legacyList instanceof ArrayNode la) {
            for (JsonNode x : la) {
                noNull(x, "the old BOP list");
                if (strictEq(get(x, "id"), bopId)) return new Bop(pf0(get(x, "price")), str(or(get(x, "code"), "")));
            }
        }
        return null;
    }

    /** bopFxRate(cur): today's rate from the Forex list. */
    static double fxRate(String cur, RefData ref) {
        if (cur.isEmpty() || cur.equals("INR")) return 1;
        JsonNode raw = ref.raw("pct_fx");
        if (raw != null && !raw.isNull() && !(raw instanceof ArrayNode)) throw new PartCostEngine.CalcError("Forex list is not a list");
        if (raw instanceof ArrayNode list) {
            String want = Js.trim(cur).toUpperCase(Locale.ROOT);
            for (JsonNode x : list) {
                noNull(x, "the Forex list");
                if (Js.trim(str(or(get(x, "currency"), ""))).toUpperCase(Locale.ROOT).equals(want)) return pf0(get(x, "rate"));
            }
        }
        return 0;
    }

    private static final Pattern YM = Pattern.compile("^(\\d{4})-(\\d{2})");

    /** parseInt(s, 10) */
    private static double parseInt10(String s) {
        int i = 0;
        while (i < s.length() && Js.trim(String.valueOf(s.charAt(i))).isEmpty()) i++;
        int j = i;
        if (j < s.length() && (s.charAt(j) == '+' || s.charAt(j) == '-')) j++;
        int k = j;
        while (k < s.length() && s.charAt(k) >= '0' && s.charAt(k) <= '9') k++;
        if (k == j) return Double.NaN;
        return Double.parseDouble(s.substring(i, k));
    }

    /** element i of a JS value used as values[i] */
    private static Object indexOf(Object values, int i) {
        if (values instanceof ArrayNode a) return i < a.size() ? JsV.of(a.get(i)) : UNDEF;
        if (values instanceof ObjectNode o) return JsV.of(o.get(String.valueOf(i)));
        if (values instanceof String s) return i < s.length() ? String.valueOf(s.charAt(i)) : UNDEF;
        return UNDEF;
    }

    /** bopFxRateOn(cur, date): that month's rate from RM Price Movement, else the month before, else today's. */
    static double fxRateOn(Object cur0, Object dateStr, RefData ref) {
        String cur = Js.trim(nullish(cur0) ? "" : str(cur0)).toUpperCase(Locale.ROOT);
        if (cur.isEmpty() || cur.equals("INR")) return 1;
        Matcher m = YM.matcher(str(or(dateStr, "")));
        if (!m.find()) return fxRate(cur, ref);
        int want = Integer.parseInt(m.group(1)) * 100 + Integer.parseInt(m.group(2));
        try {
            JsonNode fx = ref.raw("rmt_forex_history");
            if (fx != null && truthy(JsV.of(fx)) && truthy(get(fx, "rows")) && truthy(get(fx, "monthLabels"))) {
                JsonNode rows = fx.get("rows"), labels = fx.get("monthLabels");
                if (!(rows instanceof ArrayNode ra)) throw new IllegalStateException("rows is not a list");
                JsonNode row = null;
                for (JsonNode r : ra) {
                    if (r == null || r.isNull()) throw new IllegalStateException("blank forex row");
                    String pair = str(or(get(r, "pair"), ""));
                    if (Js.trim(pair.split("/", -1)[0]).toUpperCase(Locale.ROOT).equals(cur)) { row = r; break; }
                }
                if (row != null) {
                    if (!(labels instanceof ArrayNode la)) throw new IllegalStateException("monthLabels is not a list");
                    Double exact = null;
                    double beforeK = 0, beforeV = 0;
                    boolean hasBefore = false;
                    Object values = get(row, "values");
                    for (int i = 0; i < la.size(); i++) {
                        Object v = truthy(values) ? indexOf(values, i) : null;
                        if (nullish(v) || isEmptyStr(v)) continue;
                        String[] pp = str(JsV.of(la.get(i))).split("-", -1);
                        int mi = MON.indexOf(pp[0]);
                        if (mi < 0) continue;
                        double y = parseInt10(pp.length > 1 ? pp[1] : "undefined");
                        if (y == 0 || Double.isNaN(y)) continue;
                        double k = y * 100 + (mi + 1);
                        if (k == want) exact = pf0(v);
                        else if (k < want && (!hasBefore || k > beforeK)) { hasBefore = true; beforeK = k; beforeV = pf0(v); }
                    }
                    if (exact != null) return exact;
                    if (hasBefore) return beforeV;
                }
            }
        } catch (RuntimeException e) {
            // the browser catches any error here and falls back to today's rate
        }
        return fxRate(cur, ref);
    }

    /** pctSheetRmDate(): the first last-approval date on the sheet's RM supplier lines. */
    static Object sheetRmDate(ObjectNode pc) {
        Object d = "";
        JsonNode rows = pc.get("rmRows");
        if (!(rows instanceof ArrayNode ra)) return d;
        for (JsonNode row : ra) {
            for (JsonNode sp : JsV.arr(row, "suppliers")) if (!truthy(d) && truthy(get(sp, "lastApprDate"))) d = get(sp, "lastApprDate");
            for (JsonNode mx : JsV.arr(row, "mixes")) {
                for (JsonNode sp : JsV.arr(mx, "suppliers")) if (!truthy(d) && truthy(get(sp, "lastApprDate"))) d = get(sp, "lastApprDate");
            }
        }
        return d;
    }

    /** bopApprovedSource(): approved part rates on the register, newest per supplier + part. */
    static Map<String, Double> approvedRates(RefData ref, String register) {
        Map<String, Double> out = new LinkedHashMap<>();
        approvedHits(ref, register).forEach((k, h) -> out.put(k, h.rate()));
        return out;
    }

    /** One line of bopApprovedSource(): the approval's id, part code and rate. */
    record Approved(Object id, Object partCode, double rate) {}

    /** The approval register the sheet's register reads (paRegister()). */
    static String approvalsKey(String register) {
        return REGISTER_APPROVALS.getOrDefault(register, "pct_part_approvals");
    }

    /** bopApprovedSource() by key: newest approval per supplier + part. */
    static Map<String, Approved> approvedHits(RefData ref, String register) {
        String key = approvalsKey(register);
        JsonNode raw = ref.raw(key);
        List<Object[]> rows = new ArrayList<>(); // [sortKey, key, rate]
        if (raw instanceof ArrayNode reg) {
            for (JsonNode x : reg) {
                noNull(x, "the approval register");
                if (!strictEq(get(x, "status"), "Approved")) continue;
                // paSnapPart(snap): a per-kg snapshot is turned into a per-part one
                Object sn = get(x, "snap");
                double rate;
                if (truthy(sn)) {
                    Object fc = get(sn instanceof JsonNode n ? n : F.objectNode(), "finalCost");
                    if (sn instanceof JsonNode snode && !strictEq(get(snode, "basis"), "part")) {
                        double wt = num(or(get(snode, "netWt"), 0.0));
                        if (wt > 0 && fc instanceof Double d) fc = d * wt;
                    }
                    rate = num(or(fc, 0.0));
                } else {
                    rate = num(or(get(x, "finalCost"), 0.0));
                }
                String k = String.join("~~", str(or(get(x, "supplierCode"), "")), str(or(get(x, "supplier"), "")),
                        str(or(get(x, "partCode"), "")), str(or(get(x, "partName"), "")));
                Object sort = or(or(get(x, "effectiveDate"), get(x, "approvedOn")), "");
                rows.add(new Object[]{str(sort), k, new Approved(get(x, "id"), or(get(x, "partCode"), ""), rate)});
            }
        }
        Collator c = Collator.getInstance(Locale.ROOT);
        rows.sort((a, b) -> c.compare((String) a[0], (String) b[0]));
        Map<String, Approved> byKey = new LinkedHashMap<>();
        for (Object[] r : rows) byKey.put((String) r[1], (Approved) r[2]); // newest wins
        return byKey;
    }

    // ===================================================================
    // Import BOP -- bopImportPushFx(), bopImportMigrate(), bopImportCalc()
    // ===================================================================

    private static String bopiCur(JsonNode r) {
        Object c = (r != null && truthy(JsV.of(r))) ? get(r, "currency") : UNDEF;
        return Js.trim(str(or(c, "USD"))).toUpperCase(Locale.ROOT);
    }

    /** bopImportPushFx(): every line of one currency follows the first line's forex date and rate. */
    static void pushFx(ArrayNode rows) {
        Map<String, Integer> lead = new LinkedHashMap<>();
        for (int k = 0; k < rows.size(); k++) {
            JsonNode r = rows.get(k);
            String c = bopiCur(r);
            if (!lead.containsKey(c)) { lead.put(c, k); continue; }
            noNull(r, "the import BOP lines");
            JsonNode lead0 = rows.get(lead.get(c));
            for (String f : List.of("fxDate", "fxRate")) {
                JsonNode v = lead0.get(f);
                ((ObjectNode) r).set(f, v == null ? F.textNode("") : v);
            }
            ((ObjectNode) r).remove("__fxOwn");
        }
    }

    static void importMigrate(ObjectNode row) {
        if (truthy(get(row, "__landv2"))) return;
        row.put("__landv2", true);
        if (get(row, "landMode") == UNDEF) row.put("landMode", "buildup");
        Object lf = get(row, "landFactor");
        if (lf == UNDEF || isEmptyStr(lf)) row.put("landFactor", 1);
        seed(row, "cif", "pct", 0);
        seed(row, "duty", "pct", pf0(get(row, "dutyPct")));
        seed(row, "freight", "fixed", pf0(get(row, "transport")));
        seed(row, "other", "fixed", pf0(get(row, "other")));
    }

    private static void seed(ObjectNode row, String key, String basis, double val) {
        if (get(row, key + "Basis") == UNDEF) row.put(key + "Basis", basis);
        Object v = get(row, key + "Val");
        if (v == UNDEF || isEmptyStr(v)) row.put(key + "Val", val);
    }

    /**
     * What the BOM table shows on each line, whatever the group (the table can be on
     * screen for a sheet whose group has no BOM head) and even on a sheet that cannot
     * be costed: the line cost, and on a wire line the grams of each material and the
     * cost per assembly. Display only -- a line that cannot be worked out shows a dash.
     */
    static ArrayNode bomDetail(ObjectNode pc, RefData ref) {
        ArrayNode out = F.arrayNode();
        JsonNode br = pc.get("bomRows");
        if (!(br instanceof ArrayNode brows)) return out;
        for (JsonNode r : brows) {
            ObjectNode d = F.objectNode();
            try {
                d.put("lineCost", bomLineCost(r, ref));
                if (strictEq(get(r, "kind"), "wire")) {
                    double per = 0;
                    for (String mat : List.of("cu", "tin", "pvc")) {
                        d.put(mat + "G", wireNetG(r, ref, mat));
                        per += wireMatNet(r, ref, mat);
                    }
                    d.put("wireCost", per);
                }
            } catch (RuntimeException e) {
                d.removeAll();
            }
            out.add(d);
        }
        return out;
    }

    /** bopImportCalc(row): landed rupee rate of one import BOP. */
    static ObjectNode importCalc(ObjectNode row, ObjectNode pc, RefData ref) {
        importMigrate(row);
        Object inco = or(get(row, "incoterm"), "FOB");
        Double price = bopPrice(get(row, "bopId"), "import", ref);
        double unit = price != null ? price : 0;
        Object fxDate = or(get(row, "fxDate"), sheetRmDate(pc));
        Object fxR = get(row, "fxRate");
        double rate = (isEmptyStr(fxR) || nullish(fxR)) ? fxRateOn(or(get(row, "currency"), "USD"), fxDate, ref) : pf0(fxR);
        double baseInr = unit * rate;
        ObjectNode out = F.objectNode();
        out.put("unit", unit);
        out.put("fxRate", rate);
        // Shown on the Import BOP table: the forex month, base rupee value and the charges.
        out.set("inco", JsV.toNode(inco));
        out.put("baseInr", baseInr);
        out.set("fxDate", JsV.toNode(fxDate));
        ObjectNode applic = F.objectNode();
        if (strictEq(get(row, "landMode"), "factor")) {
            Object lf = get(row, "landFactor");
            double f = (isEmptyStr(lf) || nullish(lf)) ? 1 : pf0(lf);
            out.put("mode", "factor");
            out.put("factor", f);
            out.put("cifAdd", 0); out.put("cifInr", baseInr);
            out.put("duty", 0); out.put("freight", 0); out.put("other", 0);
            applic.put("cif", false); applic.put("duty", false); applic.put("freight", false); applic.put("other", false);
            out.set("applic", applic);
            out.put("landed", unit * f * rate);
            return out;
        }
        boolean cif = !strictEq(inco, "CIF") && !strictEq(inco, "DDP");
        boolean duty = !strictEq(inco, "DDP");
        applic.put("cif", cif); applic.put("duty", duty); applic.put("freight", true); applic.put("other", true);
        out.set("applic", applic);
        out.putNull("factor");
        double cifAdd = amt(row, "cif", baseInr, cif);
        double cifInr = baseInr + cifAdd;
        double dutyAmt = amt(row, "duty", cifInr, duty);
        double freight = amt(row, "freight", cifInr, true);
        double other = amt(row, "other", cifInr, true);
        out.put("mode", "buildup");
        out.put("cifAdd", cifAdd);
        out.put("cifInr", cifInr);
        out.put("duty", dutyAmt);
        out.put("freight", freight);
        out.put("other", other);
        out.put("landed", cifInr + dutyAmt + freight + other);
        return out;
    }

    /** The Import BOP table's figures, line by line, on a sheet that cannot be costed (a line that fails shows dashes). */
    static ArrayNode importDisplay(ObjectNode pc, RefData ref) {
        ArrayNode out = F.arrayNode();
        JsonNode ir = pc.get("bopImportRows");
        if (!(ir instanceof ArrayNode rows)) return out;
        try { pushFx(rows); } catch (RuntimeException e) { return out; }
        for (JsonNode row : rows) {
            try {
                out.add(row instanceof ObjectNode o ? importCalc(o, pc, ref) : F.objectNode());
            } catch (RuntimeException e) {
                out.add(F.objectNode());
            }
        }
        return out;
    }

    private static double amt(JsonNode row, String key, double base, boolean applies) {
        if (!applies) return 0;
        double v = pf0(get(row, key + "Val"));
        return strictEq(get(row, key + "Basis"), "fixed") ? v : (base * v / 100);
    }

    // ===================================================================
    // Stage 2 totals, in calcAll()'s order: BOM, BOP (local, import, approved), Assembly
    // ===================================================================

    static ObjectNode calc(ObjectNode pc, String g, RefData ref, String register) {
        ObjectNode out = F.objectNode();

        double bomCost = 0;
        ArrayNode bomLines = F.arrayNode(), bomDetail = F.arrayNode();
        if (isBomGroup(g)) {
            if (!(pc.get("bomRows") instanceof ArrayNode)) pc.set("bomRows", F.arrayNode());
            for (JsonNode r : (ArrayNode) pc.get("bomRows")) {
                double line = bomLineCost(r, ref);
                bomCost += line;
                bomLines.add(line);
            }
        }
        bomDetail.addAll(bomDetail(pc, ref));

        double bopCost = 0, local = 0, imp = 0, appr = 0;
        ArrayNode localLines = F.arrayNode(), importLines = F.arrayNode(), apprLines = F.arrayNode();
        if (bopOn(g, pc)) {
            for (JsonNode row : mustArray(pc, "bopRows")) {
                noNull(row, "the BOP lines");
                Double price = bopPrice(get(row, "bopId"), "local", ref);
                double line = price != null ? (price * num(or(get(row, "qty"), 0.0)) * (sobPct(row) / 100)) : 0;
                local += line;
                localLines.add(line);
            }
            JsonNode ir = pc.get("bopImportRows");
            if (ir instanceof ArrayNode irows) {
                pushFx(irows);
                for (JsonNode row : irows) {
                    noNull(row, "the import BOP lines");
                    ObjectNode c = importCalc((ObjectNode) row, pc, ref);
                    double line = c.get("landed").doubleValue() * pf0(get(row, "qty")) * (sobPct(row) / 100);
                    imp += line;
                    c.put("cost", line);
                    importLines.add(c);
                }
            }
            JsonNode ar = pc.get("bopApprovedRows");
            if (ar instanceof ArrayNode arows) {
                Map<String, Double> rates = null;
                for (JsonNode row : arows) {
                    noNull(row, "the approved BOP lines");
                    Object key = get(row, "key");
                    Double rate = null;
                    if (truthy(key)) {
                        if (rates == null) rates = approvedRates(ref, register);
                        rate = (key instanceof String ks) ? rates.get(ks) : null;
                    }
                    double line = rate != null ? (pf0(rate) * pf0(get(row, "qty")) * (sobPct(row) / 100)) : 0;
                    appr += line;
                    apprLines.add(line);
                }
            }
            bopCost = local + imp + appr;
        }

        double componentCost = 0;
        ArrayNode asmLines = F.arrayNode();
        if (g.equals("5")) {
            JsonNode partsRaw = ref.raw("pct_parts");
            ArrayNode parts = partsRaw instanceof ArrayNode pa ? pa : F.arrayNode();
            for (JsonNode row : mustArray(pc, "asmRows")) {
                noNull(row, "the assembly lines");
                JsonNode p = null;
                for (JsonNode x : parts) {
                    noNull(x, "the parts list");
                    if (strictEq(get(x, "id"), get(row, "partId"))) { p = x; break; }
                }
                double line = p != null ? (num(get(p, "totalCost")) * num(or(get(row, "qty"), 0.0))) : 0;
                componentCost += line;
                asmLines.add(line);
            }
        }

        out.put("bomCost", bomCost);
        out.put("bopLocalCost", local);
        out.put("bopImportCost", imp);
        out.put("bopApprovedCost", appr);
        out.put("bopCost", bopCost);
        out.put("componentCost", componentCost);
        out.set("bomLines", bomLines);
        out.set("bomDetail", bomDetail);
        out.set("bopLocalLines", localLines);
        out.set("bopImportLines", importLines);
        out.set("bopApprovedLines", apprLines);
        out.set("assemblyLines", asmLines);
        return out;
    }
}
