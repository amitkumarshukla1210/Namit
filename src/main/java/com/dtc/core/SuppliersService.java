package com.dtc.core;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.List;

import static com.dtc.core.Js.get;

/** routes/suppliers.js -- Supplier DATA Base, company-scoped, soft delete. */
public final class SuppliersService {
    private static final String[][] COLS = {
            {"supplierCode", "supplier_code"}, {"supplierName", "supplier_name"}, {"gstNo", "gst_no"},
            {"address", "address"}, {"city", "city"}, {"state", "state"}, {"country", "country"},
            {"pincode", "pincode"}, {"contactPerson", "contact_person"}, {"phone", "phone"}, {"email", "email"},
    };

    private final Db db;

    public SuppliersService(Db db) {
        this.db = db;
    }

    public ApiResult list(AuthUser me, String includeDeletedParam) {
        boolean includeDeleted = "true".equals(includeDeletedParam);
        return ApiResult.ok(db.query(
                "SELECT * FROM suppliers WHERE company_id = $1 " + (includeDeleted ? "" : "AND deleted_at IS NULL") + "\n"
                        + "       ORDER BY supplier_code", me.companyId()).rows());
    }

    public ApiResult get1(AuthUser me, String id) {
        Db.Row r = db.query("SELECT * FROM suppliers WHERE supplier_id = $1 AND company_id = $2", id, me.companyId()).first();
        if (r == null) throw new ApiError(404, "Supplier not found.");
        return ApiResult.ok(r);
    }

    public ApiResult create(AuthUser me, JsonNode b) {
        if (!Js.truthy(get(b, "supplierCode"))) throw new ApiError(400, "supplierCode is required.");
        Db.Row r = db.query(
                "INSERT INTO suppliers (company_id, legacy_id, supplier_code, supplier_name, gst_no, address, city, state, country, pincode, contact_person, phone, email)\n"
                        + "       VALUES ($1,$2,$3,$4,$5,$6,$7,$8,$9,$10,$11,$12,$13)\n"
                        + "       RETURNING *",
                me.companyId(), Js.or(get(b, "legacyId"), null), get(b, "supplierCode"), get(b, "supplierName"), get(b, "gstNo"),
                get(b, "address"), get(b, "city"), get(b, "state"), get(b, "country"), get(b, "pincode"),
                get(b, "contactPerson"), get(b, "phone"), get(b, "email")).first();
        return ApiResult.created(r);
    }

    /** Upsert by supplier_code (the app's real key). Refuses to bring back a soft-deleted supplier. */
    public ApiResult upsertByCode(AuthUser me, String code, JsonNode b) {
        Db.Row r = db.query(
                "INSERT INTO suppliers (company_id, legacy_id, supplier_code, supplier_name, gst_no, address, city, state, country, pincode, contact_person, phone, email)\n"
                        + "       VALUES ($1,$2,$3,$4,$5,$6,$7,$8,$9,$10,$11,$12,$13)\n"
                        + "       ON CONFLICT (company_id, supplier_code) DO UPDATE SET\n"
                        + "         supplier_name = EXCLUDED.supplier_name, gst_no = EXCLUDED.gst_no, address = EXCLUDED.address,\n"
                        + "         city = EXCLUDED.city, state = EXCLUDED.state, country = EXCLUDED.country, pincode = EXCLUDED.pincode,\n"
                        + "         contact_person = EXCLUDED.contact_person, phone = EXCLUDED.phone, email = EXCLUDED.email,\n"
                        + "         deleted_at = NULL\n"
                        + "       WHERE suppliers.deleted_at IS NULL\n"
                        + "       RETURNING *",
                me.companyId(), Js.or(get(b, "legacyId"), null), code, get(b, "supplierName"), get(b, "gstNo"),
                get(b, "address"), get(b, "city"), get(b, "state"), get(b, "country"), get(b, "pincode"),
                get(b, "contactPerson"), get(b, "phone"), get(b, "email")).first();
        if (r == null) {
            throw new ApiError(409, "A supplier with this code was previously deleted. Restore it explicitly before syncing new data onto it.");
        }
        return ApiResult.ok(r);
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
        Db.Row r = db.query("UPDATE suppliers SET " + String.join(", ", sets) + " WHERE supplier_id = $" + (values.size() - 1)
                + " AND company_id = $" + values.size() + " RETURNING *", values.toArray()).first();
        if (r == null) throw new ApiError(404, "Supplier not found.");
        return ApiResult.ok(r);
    }

    public ApiResult delete(AuthUser me, String id, String hard) {
        ObjectNode out = Json.object();
        if ("true".equals(hard)) {
            int n = db.query("DELETE FROM suppliers WHERE supplier_id = $1 AND company_id = $2", id, me.companyId()).rowCount();
            if (n == 0) throw new ApiError(404, "Supplier not found.");
            out.put("ok", true);
            out.put("hardDeleted", true);
            return ApiResult.ok(out);
        }
        Db.Row r = db.query("UPDATE suppliers SET deleted_at = now() WHERE supplier_id = $1 AND company_id = $2 RETURNING supplier_id",
                id, me.companyId()).first();
        if (r == null) throw new ApiError(404, "Supplier not found.");
        out.put("ok", true);
        out.put("hardDeleted", false);
        return ApiResult.ok(out);
    }
}
