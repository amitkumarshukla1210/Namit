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
 * STAGE 4 of the Part Cost engine: Packing & Freight (bag, bin, pallet,
 * trolley, transport, return trip, packing crew; one leg, or two legs when
 * the supplier ships through a warehouse), Rejection (cost of what is
 * scrapped less what the scrap fetches) and Tool Amortization.
 * Same rules as calcAll(), pkComputeLeg(), toolCostPerPart().
 */
final class PackRejToolEngine {
    private PackRejToolEngine() {}

    private static final JsonNodeFactory F = JsonNodeFactory.instance;

    private static void noNull(JsonNode x, String what) {
        if (x == null || x.isNull()) throw new PartCostEngine.CalcError("A blank row in " + what);
    }

    private static ArrayNode lsList(RefData ref, String key) {
        JsonNode v = ref.raw(key);
        if (v == null || v.isMissingNode()) return F.arrayNode();   // LS.get(key, []) when nothing is stored
        if (v instanceof ArrayNode a) return a;
        throw new PartCostEngine.CalcError(key + " is not a list");   // null / text / object: list.find() fails
    }

    private static JsonNode findById(ArrayNode list, Object id, String what) {
        for (JsonNode x : list) {
            noNull(x, what);
            if (strictEq(get(x, "id"), id)) return x;
        }
        return null;
    }

    /** pkUtil(v): the share of the packaging that comes back; blank / not positive = 100 %. */
    private static double pkUtil(Object v) {
        double n = pf(v);
        return (Double.isFinite(n) && n > 0) ? (n / 100) : 1;
    }

    /** a value or 1 when it is falsy: "x || 1" in arithmetic */
    private static double or1(Object v) {
        return num(or(v, 1.0));
    }

    /** pkMigrateTertiary(p): old single "tertiary" packing split into pallet / trolley. */
    static void migrateTertiary(ObjectNode p) {
        if (truthy(get(p, "__tertSplit"))) return;
        p.put("__tertSplit", true);
        if (!truthy(get(p, "useTertiary"))) return;
        boolean trolley = strictEq(get(p, "tertiaryType"), "trolley");
        String k = trolley ? "trolley" : "pallet";
        String K = trolley ? "Trolley" : "Pallet";
        p.put("use" + K, true);
        copy(p, "qtyPer" + K, "qtyPerTertiary");
        copy(p, k + "LifeOverride", "tertLifeOverride");
        copy(p, k + "ManualDesc", "tertManualDesc");
        copy(p, k + "ManualCost", "tertManualCost");
    }

    /** p[to] = p[from] (a missing value is copied as missing) */
    private static void copy(ObjectNode p, String to, String from) {
        JsonNode v = p.get(from);
        if (v == null) p.remove(to); else p.set(to, v);
    }

    /** one packing item (bag / bin): cost / life / pieces it holds / utilization */
    private static double itemCost(ObjectNode p, String k, RefData ref, String key, double per) {
        Object id = get(p, k + "Id");
        boolean manual = strictEq(id, "__manual__");
        JsonNode b = manual ? null : findById(lsList(ref, key), id, "the " + k + " list");
        Object cost = manual ? or(get(p, k + "ManualCost"), 0.0) : (b != null ? get(b, "cost") : (Object) 0.0);
        Object lo = get(p, k + "LifeOverride");
        Object life = (lo != null && lo != UNDEF) ? lo : (b != null ? get(b, "lifeCycles") : (Object) 1.0);
        if (!(manual || b != null)) return 0;
        return num(cost) / or1(life) / per / pkUtil(get(p, k + "UtilPct"));
    }

    /** pkComputeLeg(p): one packing & freight leg, rupees per part. */
    static ObjectNode leg(ObjectNode p, RefData ref, List<ProcessEngine.Labour> lib) {
        ObjectNode out = F.objectNode();
        if (strictEq(get(p, "mode"), "fixed")) {
            double dv = pf0(get(p, "modeValue"));
            out.put("mode", "fixed");
            out.put("oneWay", dv); out.put("ret", 0); out.put("man", 0); out.put("total", dv);
            return out;
        }
        ArrayNode transp = lsList(ref, "pct_transport");
        Object partsPerBag = truthy(get(p, "useBag")) ? or(get(p, "qtyPerBag"), 1.0) : (Object) 1.0;
        double partsPerBin = num(partsPerBag) * (truthy(get(p, "useBin")) ? or1(get(p, "qtyPerBin")) : 1);
        migrateTertiary(p);
        double partsPerPallet = partsPerBin * (truthy(get(p, "usePallet")) ? or1(get(p, "qtyPerPallet")) : 1);
        double partsPerTrolley = partsPerPallet * (truthy(get(p, "useTrolley")) ? or1(get(p, "qtyPerTrolley")) : 1);
        double partsPerTruck = partsPerTrolley * or1(get(p, "unitsPerTruck"));

        double bag = truthy(get(p, "useBag")) ? itemCost(p, "bag", ref, "pct_bag", num(partsPerBag)) : 0;
        double bin = truthy(get(p, "useBin")) ? itemCost(p, "bin", ref, "pct_bin", partsPerBin) : 0;

        // pltRows(): pallets then trolleys, each tagged with its kind
        JsonNode palV = ref.raw("pct_pallet"), troV = ref.raw("pct_trolley");
        ArrayNode pal = palV instanceof ArrayNode a ? a : F.arrayNode(), tro = troV instanceof ArrayNode t ? t : F.arrayNode();
        if (palV != null && truthy(JsV.of(palV)) && !(palV instanceof ArrayNode)) throw new PartCostEngine.CalcError("pallet list is not a list");
        if (troV != null && truthy(JsV.of(troV)) && !(troV instanceof ArrayNode)) throw new PartCostEngine.CalcError("trolley list is not a list");
        for (JsonNode r : pal) noNull(r, "the pallet list");
        for (JsonNode r : tro) noNull(r, "the trolley list");
        double pallet = tert(p, "pallet", truthy(get(p, "usePallet")), pal, partsPerPallet);
        double trolley = tert(p, "trolley", truthy(get(p, "useTrolley")), tro, partsPerTrolley);
        double tertCost = pallet + trolley;

        JsonNode trip = findById(transp, get(p, "transportId"), "the transport list");
        double transport = trip != null ? (num(get(trip, "rate")) / orNum1(partsPerTruck)) : 0;
        double oneWay = bag + bin + tertCost + transport;

        double ret = 0;
        if (truthy(get(p, "returnActive"))) {
            JsonNode rTrip = findById(transp, get(p, "returnTransportId"), "the transport list");
            ret = rTrip != null ? (num(get(rTrip, "rate")) / orNum1(partsPerTruck)) : 0;
        }

        // Packing / loading crew: Rate/hr x Operators x Utilization % / Qty per hour.
        if (!(p.get("manpower") instanceof ArrayNode)) p.set("manpower", F.arrayNode());
        double man = 0;
        ArrayNode manLines = F.arrayNode();
        for (JsonNode op : (ArrayNode) p.get("manpower")) {
            if (op == null || op.isNull()) throw new PartCostEngine.CalcError("A blank packing crew line");
            double rate = ProcessEngine.opRate(op, lib);
            Object n = get(op, "operatorNumber");
            Object nOps = (n == UNDEF || n == null || num(n) <= 0) ? (Object) 1.0 : n;
            Object uV = get(op, "utilizationPct");
            Object util = nullish(uV) ? (Object) 100.0 : uV;
            double qph = pf0(get(op, "qtyPerHr"));
            double c = (qph > 0) ? (rate * num(nOps) * (num(util) / 100)) / qph : 0;
            man += c;
            manLines.add(c);
        }
        out.put("bag", bag); out.put("bin", bin); out.put("pallet", pallet); out.put("trolley", trolley);
        out.put("transport", transport);
        out.put("oneWay", oneWay); out.put("ret", ret); out.put("man", man);
        out.put("total", oneWay + ret + man);
        out.put("partsPerTruck", partsPerTruck);
        out.set("manLines", manLines);
        return out;
    }

    /** "x || 1" for a number (0 and NaN become 1) */
    private static double orNum1(double v) {
        return (v != 0 && !Double.isNaN(v)) ? v : 1;
    }

    /** tertLine(...) for a pallet / trolley */
    private static double tert(ObjectNode p, String k, boolean on, ArrayNode lib, double per) {
        if (!on) return 0;
        Object id = get(p, k + "Id");
        boolean manual = strictEq(id, "__manual__");
        JsonNode item = null;
        if (!manual) for (JsonNode x : lib) if (strictEq(get(x, "id"), id)) { item = x; break; }
        Object cost = manual ? or(get(p, k + "ManualCost"), 0.0) : (item != null ? get(item, "cost") : (Object) 0.0);
        Object lo = get(p, k + "LifeOverride");
        Object life = (lo != null && lo != UNDEF) ? lo : (item != null ? get(item, "lifeCycles") : (Object) 1.0);
        return (manual || item != null) ? (num(cost) / or1(life) / orNum1(per) / pkUtil(get(p, k + "UtilPct"))) : 0;
    }

    /** packingTotal: leg 1, plus leg 2 when the route is indirect (supplier -> warehouse -> factory) */
    static ObjectNode packing(ObjectNode pc, RefData ref, List<ProcessEngine.Labour> lib) {
        JsonNode pk = pc.get("packing");
        migrateMode(pc, pk);
        ObjectNode p1 = section(pk, "The sheet has no packing section");
        ObjectNode l1 = leg(p1, ref, lib);
        boolean indirect = strictEq(get(pk, "route"), "indirect");
        ObjectNode l2;
        if (indirect) {
            if (!truthy(get(pc, "packing2"))) pc.set("packing2", blankLeg());
            l2 = leg(section(pc.get("packing2"), "Second packing leg is not a section"), ref, lib);
        } else {
            l2 = F.objectNode();
            l2.put("total", 0);
        }
        ObjectNode out = F.objectNode();
        out.put("packingTotal", l1.get("total").doubleValue() + l2.get("total").doubleValue());
        out.put("route", indirect ? "indirect" : "direct");
        out.set("leg1", l1);
        out.set("leg2", l2);
        return out;
    }

    /**
     * A packing leg as pkComputeLeg() can read it. A list ([]) reads as a leg
     * with nothing filled in; null, text, a number or true / false make the
     * app fail (its crew list cannot be set on them), so the sheet is refused.
     */
    private static ObjectNode section(JsonNode v, String what) {
        if (v instanceof ObjectNode o) return o;
        if (v instanceof ArrayNode) return F.objectNode();
        throw new PartCostEngine.CalcError(what);
    }

    /**
     * pkMigrateMode(), run when the sheet is drawn: a sheet saved when the whole
     * section had one mode ("Direct value" = the section total, second leg not
     * charged) gets its second leg put on a direct value of nil.
     */
    static void migrateMode(ObjectNode pc, JsonNode pk) {
        if (!truthy(JsV.of(pk)) || truthy(get(pk, "modeMigrated"))) return;
        if (strictEq(get(pk, "mode"), "fixed") && strictEq(get(pk, "route"), "indirect")) {
            if (!truthy(get(pc, "packing2"))) pc.set("packing2", blankLeg());
            JsonNode l2 = pc.get("packing2");
            if (l2 instanceof ArrayNode) {          // a list takes the two fields like an empty leg would
                l2 = F.objectNode();
                pc.set("packing2", l2);
            }
            if (l2 instanceof ObjectNode o && !o.has("mode")) {
                o.put("mode", "fixed");
                o.put("modeValue", 0);
            }
        }
        if (pk instanceof ObjectNode o) o.put("modeMigrated", true);
    }

    /** pkBlankLeg() */
    private static ObjectNode blankLeg() {
        ObjectNode l = F.objectNode();
        l.put("useBag", false); l.put("bagId", ""); l.put("qtyPerBag", 1); l.putNull("bagLifeOverride"); l.put("bagManualCost", 0); l.put("bagManualDesc", "");
        l.put("useBin", true); l.put("binId", ""); l.put("qtyPerBin", 1); l.putNull("binLifeOverride"); l.put("binManualCost", 0); l.put("binManualDesc", "");
        l.put("bagUtilPct", 100); l.put("binUtilPct", 100); l.put("palletUtilPct", 100); l.put("trolleyUtilPct", 100); l.set("manpower", F.arrayNode());
        l.put("usePallet", false); l.put("useTrolley", false); l.put("qtyPerPallet", 1); l.put("qtyPerTrolley", 1);
        l.put("palletId", ""); l.put("trolleyId", ""); l.putNull("palletLifeOverride"); l.putNull("trolleyLifeOverride");
        l.put("palletManualCost", 0); l.put("palletManualDesc", ""); l.put("trolleyManualCost", 0); l.put("trolleyManualDesc", "");
        l.put("transportId", ""); l.put("unitsPerTruck", 1); l.put("returnActive", false); l.put("returnTransportId", ""); l.put("__tertSplit", true);
        return l;
    }

    // ===================================================================
    // Rejection
    // ===================================================================

    /** the cost heads a % line can be charged on (headBase(h) in calcAll, "|| 0") */
    record Heads(double rm, double bop, double bopLocal, double bopImport, double bopApproved,
                 double process, double packing, double subtotal) {
        double of(Object h) {
            if (!(h instanceof String s)) return 0;
            Double v = switch (s) {
                case "rm" -> rm;
                case "bop" -> bop;
                case "bopLocal" -> bopLocal;
                case "bopImport" -> bopImport;
                case "bopApproved" -> bopApproved;
                case "process" -> process;
                case "packing" -> packing;
                case "subtotal" -> subtotal;
                default -> null;
            };
            return (v == null || v == 0 || v.isNaN()) ? 0 : v;
        }
    }

    static ObjectNode rejection(ObjectNode pc, Heads heads, double rejScrapRate, double rejNetWt) {
        JsonNode rej = pc.get("rejection");
        // rejLines(), when the sheet is drawn: a missing table is created; a
        // rejection section (or its lines) that is plain text / a number / true
        // cannot take a table, and the app fails on it.
        if (truthy(JsV.of(rej)) && !rej.isContainerNode()) throw new PartCostEngine.CalcError("Rejection is not a section");
        Object rl = get(rej, "lines");
        if (truthy(rl) && !(rl instanceof JsonNode n && n.isContainerNode())) throw new PartCostEngine.CalcError("Rejection lines are not a table");
        ArrayNode costLines = F.arrayNode(), recLines = F.arrayNode();
        double cost = sumRej(rej, "cost", false, heads, rejScrapRate, rejNetWt, costLines);
        double recovery = sumRej(rej, "recovery", true, heads, rejScrapRate, rejNetWt, recLines);
        ObjectNode out = F.objectNode();
        out.put("rejectionCost", cost);
        out.put("rejectionRecovery", recovery);
        out.put("rejectionNet", cost - recovery);
        out.put("rejScrapRate", rejScrapRate);
        out.put("rejNetWt", rejNetWt);
        out.set("costLines", costLines);
        out.set("recoveryLines", recLines);
        return out;
    }

    /** sumRej(kind): every line of one table (Rejection cost or Scrap recovery), each kept for the print check. */
    private static double sumRej(JsonNode rej, String kind, boolean recovery, Heads heads, double srAll, double netWt, ArrayNode out) {
        if (!truthy(JsV.of(rej))) return 0;
        Object lines = get(rej, "lines");
        if (!truthy(lines)) return 0;
        Object arr0 = lines instanceof JsonNode ln ? get(ln, kind) : UNDEF;
        if (!truthy(arr0)) return 0;
        if (!(arr0 instanceof ArrayNode arr)) throw new PartCostEngine.CalcError("rejection lines are not a list");
        double t = 0;
        for (JsonNode ln : arr) {
            noNull(ln, "the rejection lines");
            double v = pf0(get(ln, "value"));
            double line;
            if (strictEq(get(ln, "basis"), "fixed")) line = v;
            else if (recovery) {
                Object sr = get(ln, "scrapRate");
                double rate = (sr != UNDEF && sr != null && !isEmptyStr(sr)) ? pf0(sr) : srAll;
                line = (v / 100) * netWt * rate;
            } else line = heads.of(get(ln, "head")) * v / 100;
            t += line;
            out.add(line);
        }
        return t;
    }

    // ===================================================================
    // Tool amortization
    // ===================================================================

    /** toolCostPerPart(t) */
    static double toolCost(JsonNode t) {
        if (t == null || !truthy(JsV.of(t))) return 0;
        double cost = pf0(get(t, "cost"));
        if (cost == 0) return 0;
        if (strictEq(get(t, "lifeMode"), "year")) {
            double yrs = pf0(get(t, "years"));
            double rate = pf0(get(t, "interestPct")) / 100;
            double vol = pf0(get(t, "yearlyVol"));
            if (vol <= 0) return 0;
            return (cost * rate * yrs + cost) / vol;
        }
        double life = pf0(get(t, "lifeQty"));
        return life > 0 ? (cost / life) : 0;
    }

    static ObjectNode tools(ObjectNode pc) {
        if (!(pc.get("tools") instanceof ArrayNode)) pc.set("tools", F.arrayNode());
        double total = 0;
        ArrayNode lines = F.arrayNode();
        for (JsonNode t : (ArrayNode) pc.get("tools")) {
            // renderToolSection() reads t.lifeMode on every line: a blank line fails.
            if (t == null || t.isNull()) throw new PartCostEngine.CalcError("A blank tool line");
            double c = toolCost(t);
            total += c;
            lines.add(c);
        }
        ObjectNode out = F.objectNode();
        out.put("toolCost", total);
        out.set("toolLines", lines);
        return out;
    }

    static List<ProcessEngine.Labour> labour(RefData ref) {
        return new ArrayList<>(ProcessEngine.labourSource(ref));
    }
}
