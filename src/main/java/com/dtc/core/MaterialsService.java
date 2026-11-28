package com.dtc.core;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import static com.dtc.core.Js.get;

/** routes/materials.js -- Material Master, company-scoped, soft delete, whole-list sync. */
public final class MaterialsService {
    private static final String[][] COLS = {
            {"rmCode", "rm_code"}, {"description", "description"}, {"category", "category"},
            {"typeOfMaterial", "type_of_material"}, {"typeCode", "type_code"}, {"coreMaterial", "core_material"},
            {"coreCode", "core_code"}, {"groupCode", "group_code"}, {"dispatchCondition", "dispatch_condition"},
            {"dispatchCode", "dispatch_code"}, {"rmName", "rm_name"}, {"subGroupCode", "sub_group_code"},
            {"numberCode", "number_code"}, {"uom", "uom"}, {"density", "density"}, {"ghgFactor", "ghg_factor"},
    };

    private final Db db;

    public MaterialsService(Db db) {
        this.db = db;
    }

    public ApiResult list(AuthUser me, String includeDeletedParam) {
        boolean includeDeleted = "true".equals(includeDeletedParam);
        return ApiResult.ok(db.query(
                "SELECT * FROM materials WHERE company_id = $1 " + (includeDeleted ? "" : "AND deleted_at IS NULL") + "\n"
                        + "       ORDER BY sort_order NULLS LAST, rm_code", me.companyId()).rows());
    }

    // The typed columns are a reporting copy; row_data is the real record. A
    // value that doesn't fit its column becomes NULL there instead of failing.

    /** numOrNull(v, maxAbs) */
    static Double numOrNull(JsonNode v, double maxAbs) {
        if (Js.nullish(v) || (v.isTextual() && v.textValue().isEmpty())) return null;
        double n = Js.toNumber(v);
        return Double.isFinite(n) && Math.abs(n) < maxAbs ? n : null;
    }

    static Double numOrNull(JsonNode v) {
        return numOrNull(v, 1e8);
    }

    /** intOrNull(v) */
    static Double intOrNull(JsonNode v) {
        Double n = numOrNull(v, 2147483648.0);
        if (n == null) return null;
        double t = n < 0 ? Math.ceil(n) : Math.floor(n);
        return t == 0 ? 0.0 : t;
    }

    /** textOrNull(v) */
    static String textOrNull(JsonNode v) {
        if (Js.nullish(v)) return null;
        String s = Js.string(v);
        return s.isEmpty() ? null : s;
    }

    public ApiResult sync(AuthUser me, JsonNode b) {
        JsonNode rows = get(b, "rows");
        if (!rows.isArray()) throw new ApiError(400, "rows must be an array.");
        List<String> deletedCodes = new ArrayList<>();
        JsonNode dc = get(b, "deletedCodes");
        if (dc.isArray()) {
            for (JsonNode c : dc) {
                String t = Js.trim(Js.string(c));
                if (!t.isEmpty()) deletedCodes.add(t);
            }
        }
        Set<String> seen = new LinkedHashSet<>();
        for (JsonNode r : rows) {
            JsonNode rc = get(r, "rmCode");
            String code = rc.isTextual() ? Js.trim(rc.textValue()) : "";
            if (code.isEmpty()) throw new ApiError(400, "Every row needs a non-empty rmCode.");
            JsonNode data = get(r, "data");
            if (!data.isObject()) throw new ApiError(400, "Row " + code + ": data must be an object.");
            if (seen.contains(code)) throw new ApiError(400, "RM Code " + code + " appears twice in one sync.");
            seen.add(code);
        }
        int deleted = db.tx(s -> {
            for (JsonNode r : rows) {
                JsonNode d = get(r, "data");
                JsonNode densityVal = get(d, "densityVal");
                JsonNode density = Js.present(densityVal) && !(densityVal.isTextual() && densityVal.textValue().isEmpty())
                        ? densityVal : get(d, "density");
                JsonNode uom = Js.truthy(get(d, "uom")) ? get(d, "uom") : get(d, "unit");
                s.query("INSERT INTO materials (company_id, rm_code, description, category, type_of_material, type_code,\n"
                                + "             core_material, core_code, group_code, dispatch_condition, dispatch_code, rm_name, sub_group_code,\n"
                                + "             number_code, uom, density, ghg_factor, row_data, sort_order)\n"
                                + "           VALUES ($1,$2,$3,$4,$5,$6,$7,$8,$9,$10,$11,$12,$13,$14,$15,$16,$17,$18,$19)\n"
                                + "           ON CONFLICT (company_id, rm_code) DO UPDATE SET\n"
                                + "             description = EXCLUDED.description, category = EXCLUDED.category,\n"
                                + "             type_of_material = EXCLUDED.type_of_material, type_code = EXCLUDED.type_code,\n"
                                + "             core_material = EXCLUDED.core_material, core_code = EXCLUDED.core_code,\n"
                                + "             group_code = EXCLUDED.group_code, dispatch_condition = EXCLUDED.dispatch_condition,\n"
                                + "             dispatch_code = EXCLUDED.dispatch_code, rm_name = EXCLUDED.rm_name,\n"
                                + "             sub_group_code = EXCLUDED.sub_group_code, number_code = EXCLUDED.number_code,\n"
                                + "             uom = EXCLUDED.uom, density = EXCLUDED.density, ghg_factor = EXCLUDED.ghg_factor,\n"
                                + "             row_data = EXCLUDED.row_data, sort_order = EXCLUDED.sort_order, deleted_at = NULL",
                        me.companyId(), Js.trim(get(r, "rmCode").textValue()),
                        textOrNull(get(d, "description")), textOrNull(get(d, "category")), textOrNull(get(d, "typeOfMaterial")),
                        textOrNull(get(d, "typeCode")), textOrNull(get(d, "coreMaterial")), textOrNull(get(d, "coreCode")),
                        textOrNull(get(d, "groupCode")), textOrNull(get(d, "dispatchCondition")), textOrNull(get(d, "dispatchCode")),
                        textOrNull(get(d, "rmName")), textOrNull(get(d, "subGroupCode")), intOrNull(get(d, "numberCode")),
                        textOrNull(uom), numOrNull(density), numOrNull(get(d, "ghgFactor")), Js.stringify(d),
                        intOrNull(get(r, "sortOrder")));
            }
            List<String> toDelete = new ArrayList<>();
            for (String c : deletedCodes) if (!seen.contains(c)) toDelete.add(c);
            if (toDelete.isEmpty()) return 0;
            return s.query("UPDATE materials SET deleted_at = now()\n"
                    + "           WHERE company_id = $1 AND rm_code = ANY($2) AND deleted_at IS NULL", me.companyId(), toDelete).rowCount();
        });
        ObjectNode out = Json.object();
        out.put("ok", true);
        out.put("upserted", rows.size());
        out.put("deleted", deleted);
        return ApiResult.ok(out);
    }

    public ApiResult get1(AuthUser me, String id) {
        Db.Row r = db.query("SELECT * FROM materials WHERE material_id = $1 AND company_id = $2", id, me.companyId()).first();
        if (r == null) throw new ApiError(404, "Material not found.");
        return ApiResult.ok(r);
    }

    public ApiResult create(AuthUser me, JsonNode b) {
        if (!Js.truthy(get(b, "rmCode"))) throw new ApiError(400, "rmCode is required.");
        List<String> cols = new ArrayList<>(List.of("company_id", "legacy_id"));
        List<String> ph = new ArrayList<>(List.of("$1", "$2"));
        List<Object> values = new ArrayList<>();
        values.add(me.companyId());
        values.add(Js.or(get(b, "legacyId"), null));
        for (String[] kc : COLS) {
            JsonNode v = get(b, kc[0]);
            if (Js.present(v)) {
                values.add(v);
                cols.add(kc[1]);
                ph.add("$" + values.size());
            }
        }
        Db.Row r = db.query("INSERT INTO materials (" + String.join(", ", cols) + ") VALUES (" + String.join(", ", ph)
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
        Db.Row r = db.query("UPDATE materials SET " + String.join(", ", sets) + " WHERE material_id = $" + (values.size() - 1)
                + " AND company_id = $" + values.size() + " RETURNING *", values.toArray()).first();
        if (r == null) throw new ApiError(404, "Material not found.");
        return ApiResult.ok(r);
    }

    public ApiResult delete(AuthUser me, String id, String hard) {
        ObjectNode out = Json.object();
        if ("true".equals(hard)) {
            int n = db.query("DELETE FROM materials WHERE material_id = $1 AND company_id = $2", id, me.companyId()).rowCount();
            if (n == 0) throw new ApiError(404, "Material not found.");
            out.put("ok", true);
            out.put("hardDeleted", true);
            return ApiResult.ok(out);
        }
        Db.Row r = db.query("UPDATE materials SET deleted_at = now() WHERE material_id = $1 AND company_id = $2 RETURNING material_id",
                id, me.companyId()).first();
        if (r == null) throw new ApiError(404, "Material not found.");
        out.put("ok", true);
        out.put("hardDeleted", false);
        return ApiResult.ok(out);
    }
}
