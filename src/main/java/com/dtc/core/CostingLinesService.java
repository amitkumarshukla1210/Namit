package com.dtc.core;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static com.dtc.core.Js.get;

/**
 * routes/costingLines.js -- costing_lines behind "Should/Running Costing",
 * "RFQ" and "Project Costing" (?register=), with nested cost_breakdowns.
 */
public final class CostingLinesService {
    private static final List<String> REGISTERS = List.of("shouldcost", "rfq", "project");
    private static final String[][] COLS = {
            {"materialId", "material_id"}, {"supplierId", "supplier_id"}, {"srNo", "sr_no"},
            {"groupLabel", "group_label"}, {"unit", "unit"}, {"density", "density"}, {"modelMix", "model_mix"},
            {"sob", "sob"}, {"qtyFrontLoader", "qty_front_loader"}, {"qtyTopLoader", "qty_top_loader"},
            {"qtyAirConditioner", "qty_air_conditioner"}, {"qtyRefrigerator", "qty_refrigerator"},
            {"qtyClothDryer", "qty_cloth_dryer"}, {"paymentTermType", "payment_term_type"},
            {"paymentTermDays", "payment_term_days"}, {"finalCost", "final_cost"}, {"lastPrice", "last_price"},
            {"lastPriceDate", "last_price_date"}, {"lastEffDate", "last_eff_date"}, {"nextCostRev", "next_cost_rev"},
            {"nextEffDate", "next_eff_date"}, {"rfqNumber", "rfq_number"}, {"rfqGroupId", "rfq_group_id"},
            {"rfqIssued", "rfq_issued"}, {"rfqReceived", "rfq_received"}, {"priceFreqLabel", "price_freq_label"},
            {"priceFreqDays", "price_freq_days"},
    };

    private final Db db;

    public CostingLinesService(Db db) {
        this.db = db;
    }

    public ApiResult list(AuthUser me, String register, String includeDeleted) {
        if (register != null && !register.isEmpty() && !REGISTERS.contains(register)) {
            throw new ApiError(400, "register must be one of: " + String.join(", ", REGISTERS));
        }
        List<String> cond = new ArrayList<>(List.of("company_id = $1"));
        List<Object> values = new ArrayList<>();
        values.add(me.companyId());
        if (register != null && !register.isEmpty()) {
            values.add(register);
            cond.add("register = $" + values.size());
        }
        if (!"true".equals(includeDeleted)) cond.add("deleted_at IS NULL");
        return ApiResult.ok(db.query("SELECT * FROM costing_lines WHERE " + String.join(" AND ", cond)
                + " ORDER BY sr_no NULLS LAST, created_at", values.toArray()).rows());
    }

    public ApiResult get1(AuthUser me, String id) {
        Db.Row line = db.query("SELECT * FROM costing_lines WHERE costing_line_id = $1 AND company_id = $2", id, me.companyId()).first();
        if (line == null) throw new ApiError(404, "Costing line not found.");
        List<Db.Row> breakdowns = db.query(
                "SELECT * FROM cost_breakdowns WHERE costing_line_id = $1 ORDER BY revision_number NULLS FIRST", id).rows();
        List<String> ids = new ArrayList<>();
        for (Db.Row b : breakdowns) ids.add(b.str("cost_breakdown_id"));
        List<Db.Row> items = ids.isEmpty() ? List.of() : db.query(
                "SELECT * FROM cost_breakdown_items WHERE cost_breakdown_id = ANY($1) ORDER BY sort_order", ids).rows();
        List<Db.Row> attachments = db.query(
                "SELECT attachment_id, field_key, file_name, file_size, mime_type, uploaded_on FROM attachments WHERE costing_line_id = $1",
                id).rows();
        Map<String, Object> out = new LinkedHashMap<>(line);
        List<Map<String, Object>> withItems = new ArrayList<>();
        for (Db.Row b : breakdowns) {
            Map<String, Object> m = new LinkedHashMap<>(b);
            List<Db.Row> mine = new ArrayList<>();
            for (Db.Row it : items) if (b.str("cost_breakdown_id").equals(it.str("cost_breakdown_id"))) mine.add(it);
            m.put("items", mine);
            withItems.add(m);
        }
        out.put("costBreakdowns", withItems);
        out.put("attachments", attachments);
        return ApiResult.ok(out);
    }

    public ApiResult create(AuthUser me, JsonNode b) {
        JsonNode register = get(b, "register");
        if (!register.isTextual() || !REGISTERS.contains(register.textValue())) {
            throw new ApiError(400, "register is required and must be one of: " + String.join(", ", REGISTERS));
        }
        List<String> cols = new ArrayList<>(List.of("company_id", "legacy_id", "register"));
        List<Object> values = new ArrayList<>();
        values.add(me.companyId());
        values.add(Js.or(get(b, "legacyId"), null));
        values.add(register);
        for (String[] kc : COLS) {
            JsonNode v = get(b, kc[0]);
            if (Js.present(v)) {
                values.add(v);
                cols.add(kc[1]);
            }
        }
        List<String> ph = new ArrayList<>();
        for (int i = 1; i <= cols.size(); i++) ph.add("$" + i);
        Db.Row r = db.query("INSERT INTO costing_lines (" + String.join(", ", cols) + ") VALUES (" + String.join(", ", ph)
                + ") RETURNING *", values.toArray()).first();
        return ApiResult.created(r);
    }

    public ApiResult update(AuthUser me, String id, JsonNode b) {
        List<String> sets = new ArrayList<>();
        List<Object> values = new ArrayList<>();
        for (String[] kc : COLS) {
            JsonNode v = get(b, kc[0]);
            if (Js.present(v)) {
                values.add(v);
                sets.add(kc[1] + " = $" + values.size());
            }
        }
        if (sets.isEmpty()) throw new ApiError(400, "No fields to update.");
        values.add(id);
        values.add(me.companyId());
        Db.Row r = db.query("UPDATE costing_lines SET " + String.join(", ", sets) + " WHERE costing_line_id = $" + (values.size() - 1)
                + " AND company_id = $" + values.size() + " RETURNING *", values.toArray()).first();
        if (r == null) throw new ApiError(404, "Costing line not found.");
        return ApiResult.ok(r);
    }

    public ApiResult delete(AuthUser me, String id) {
        Db.Row r = db.query("UPDATE costing_lines SET deleted_at = now() WHERE costing_line_id = $1 AND company_id = $2 RETURNING costing_line_id",
                id, me.companyId()).first();
        if (r == null) throw new ApiError(404, "Costing line not found.");
        ObjectNode out = Json.object();
        out.put("ok", true);
        return ApiResult.ok(out);
    }

    /** One breakdown (Cost Rev.00, .01, ... or a Should be Cost estimate) plus all its items, in one transaction. */
    public ApiResult createBreakdown(AuthUser me, String id, JsonNode b) {
        if (db.query("SELECT costing_line_id FROM costing_lines WHERE costing_line_id = $1 AND company_id = $2", id, me.companyId()).first() == null) {
            throw new ApiError(404, "Costing line not found.");
        }
        JsonNode itemsIn = get(b, "items");
        List<JsonNode> items = new ArrayList<>();
        if (itemsIn.isArray()) itemsIn.forEach(items::add);
        Map<String, Object> out = db.tx(s -> {
            Db.Row breakdown = s.query(
                    "INSERT INTO cost_breakdowns (legacy_id, costing_line_id, is_should_cost, revision_number, gross_wt, net_wt, rm_rate, net_rm_cost, total, saved_by)\n"
                            + "         VALUES ($1,$2,$3,$4,$5,$6,$7,$8,$9,$10) RETURNING *",
                    Js.or(get(b, "legacyId"), null), id, Js.truthy(get(b, "isShouldCost")), Js.coalesce(get(b, "revisionNumber"), null),
                    get(b, "grossWt"), get(b, "netWt"), get(b, "rmRate"), get(b, "netRmCost"), get(b, "total"), me.userId()).first();
            List<Db.Row> inserted = new ArrayList<>();
            for (int i = 0; i < items.size(); i++) {
                JsonNode it = items.get(i);
                inserted.add(s.query("INSERT INTO cost_breakdown_items (cost_breakdown_id, label, value, sort_order)\n"
                                + "           VALUES ($1,$2,$3,$4) RETURNING *",
                        breakdown.get("cost_breakdown_id"), get(it, "label"), get(it, "value"),
                        Js.coalesce(get(it, "sortOrder"), i)).first());
            }
            Map<String, Object> m = new LinkedHashMap<>(breakdown);
            m.put("items", inserted);
            return m;
        });
        return ApiResult.created(out);
    }

    public ApiResult listBreakdowns(AuthUser me, String id) {
        return ApiResult.ok(db.query(
                "SELECT cb.* FROM cost_breakdowns cb\n"
                        + "       JOIN costing_lines cl ON cl.costing_line_id = cb.costing_line_id\n"
                        + "       WHERE cb.costing_line_id = $1 AND cl.company_id = $2\n"
                        + "       ORDER BY cb.revision_number NULLS FIRST", id, me.companyId()).rows());
    }
}
