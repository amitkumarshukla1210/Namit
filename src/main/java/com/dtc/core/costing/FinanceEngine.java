package com.dtc.core.costing;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;

import static com.dtc.core.costing.JsV.UNDEF;
import static com.dtc.core.costing.JsV.get;
import static com.dtc.core.costing.JsV.pf0;
import static com.dtc.core.costing.JsV.strictEq;
import static com.dtc.core.costing.JsV.truthy;

/**
 * STAGE 5 of the Part Cost engine: Finance & ICC, Overhead and Profit, then
 * the Subtotal and the Total Part Cost. Same rules as calcAll() / finMigrate():
 * every line is charged on the cost head it names ("Subtotal" = Material +
 * BOP + Process + Packing, before anything here is added), either as a % of
 * that head or as a fixed rupee amount.
 */
final class FinanceEngine {
    private FinanceEngine() {}

    private static final JsonNodeFactory F = JsonNodeFactory.instance;

    /**
     * finMigrate(f): a sheet saved before the line tables had one figure per
     * box; each becomes a line, in the app's order.
     */
    static void migrate(JsonNode f) {
        if (!(f instanceof ObjectNode o)) return;   // a list or plain value has nothing to convert
        if (truthy(get(o, "lines"))) return;
        ObjectNode lines = F.objectNode();
        ArrayNode fin = lines.putArray("finance"), oh = lines.putArray("overhead"), pr = lines.putArray("profit");
        o.set("lines", lines);
        if (truthy(get(o, "financeVal")))
            fin.add(line("subtotal", strictEq(get(o, "financeMode"), "pct") ? "pct" : "fixed", o.get("financeVal")));
        if (truthy(get(o, "iccPct")))             fin.add(line("subtotal", "pct", o.get("iccPct")));
        if (truthy(get(o, "ohPct")))              oh.add(line("subtotal", "pct", o.get("ohPct")));
        if (truthy(get(o, "rmProfitPct")))        pr.add(line("rm", "pct", o.get("rmProfitPct")));
        if (truthy(get(o, "componentProfitPct"))) pr.add(line("rm", "pct", o.get("componentProfitPct")));
        if (truthy(get(o, "bopProfitPct")))       pr.add(line("bop", "pct", o.get("bopProfitPct")));
        if (truthy(get(o, "processProfitPct")))   pr.add(line("process", "pct", o.get("processProfitPct")));
    }

    private static ObjectNode line(String head, String basis, JsonNode value) {
        ObjectNode l = F.objectNode();
        l.put("head", head);
        l.put("basis", basis);
        l.set("value", value);
        return l;
    }

    /** lineAmt(ln) */
    private static double lineAmt(JsonNode ln, PackRejToolEngine.Heads heads) {
        if (ln == null || ln.isNull()) throw new PartCostEngine.CalcError("A blank finance / overhead / profit line");
        double v = pf0(get(ln, "value"));
        if (strictEq(get(ln, "basis"), "fixed")) return v;
        return heads.of(get(ln, "head")) * v / 100;
    }

    /** f.lines[kind] when it is there, else none; a value that is not a list makes the app fail. */
    private static ArrayNode table(JsonNode f, String kind) {
        Object lines = get(f, "lines");
        if (!truthy(lines)) return F.arrayNode();
        Object arr = (lines instanceof JsonNode ln) ? get(ln, kind) : UNDEF;
        if (!truthy(arr)) return F.arrayNode();
        if (arr instanceof ArrayNode a) return a;
        throw new PartCostEngine.CalcError("The " + kind + " lines are not a list");
    }

    /**
     * Finance, Overhead, Profit and the totals.
     * rejectionNet and toolCost come from Stage 4; heads.subtotal() is the
     * pre-subtotal (Material + BOP + Process + Packing).
     */
    static ObjectNode calc(ObjectNode pc, PackRejToolEngine.Heads heads) {
        JsonNode f = pc.get("finance");
        // const f = PC.finance; ... f.lines -- a sheet with no finance section fails in the app.
        if (f == null || f.isNull()) throw new PartCostEngine.CalcError("The sheet has no finance section");
        migrate(f);
        // finLines(), when the sheet is drawn: PC.finance.lines[kind] -- a finance
        // section that is a plain value, or whose lines are a plain value, fails.
        if (!f.isContainerNode()) throw new PartCostEngine.CalcError("Finance is not a section");
        if (f.isObject()) {
            JsonNode lines = f.get("lines");
            if (lines == null || !lines.isContainerNode()) throw new PartCostEngine.CalcError("Finance lines are not a table");
        }
        ObjectNode out = F.objectNode();
        double financeCost = sum(f, "finance", heads, out);
        double ohCost = sum(f, "overhead", heads, out);
        double profitTotal = sum(f, "profit", heads, out);
        double rmProfit = profitOf(f, "rm", heads);
        double bopProfit = profitOf(f, "bop", heads) + profitOf(f, "bopLocal", heads)
                + profitOf(f, "bopImport", heads) + profitOf(f, "bopApproved", heads);
        double processProfit = profitTotal - rmProfit - bopProfit;
        out.put("financeCost", financeCost);
        out.put("iccCost", 0.0);   // folded into the Finance & ICC table
        out.put("ohCost", ohCost);
        out.put("profitTotal", profitTotal);
        out.put("rmProfit", rmProfit);
        out.put("bopProfit", bopProfit);
        out.put("processProfit", processProfit);
        return out;
    }

    private static double sum(JsonNode f, String kind, PackRejToolEngine.Heads heads, ObjectNode out) {
        ArrayNode lines = F.arrayNode();
        double t = 0;
        for (JsonNode ln : table(f, kind)) {
            double v = lineAmt(ln, heads);
            t += v;
            lines.add(v);
        }
        out.set(kind + "Lines", lines);
        return t;
    }

    /** profitOf(h): the profit lines charged on one head, added up in order. */
    private static double profitOf(JsonNode f, String h, PackRejToolEngine.Heads heads) {
        double a = 0;
        for (JsonNode ln : table(f, "profit")) {
            if (strictEq(get(ln, "head"), h)) a = a + lineAmt(ln, heads);
        }
        return a;
    }
}
