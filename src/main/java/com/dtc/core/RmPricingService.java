package com.dtc.core;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.List;

import static com.dtc.core.Js.get;

/**
 * routes/rmPricing.js -- RM Base Rate module: master_costings, price_revisions,
 * live_rates (one approved rate per material per month), forex_history.
 */
public final class RmPricingService {
    private final Db db;

    public RmPricingService(Db db) {
        this.db = db;
    }

    private void materialOr404(AuthUser me, JsonNode materialId) {
        if (db.query("SELECT material_id FROM materials WHERE material_id = $1 AND company_id = $2",
                materialId, me.companyId()).first() == null) {
            throw new ApiError(404, "Material not found.");
        }
    }

    private ApiResult listByMaterial(AuthUser me, String materialId, String select, String alias, String extra, String orderBy) {
        List<String> cond = new ArrayList<>(List.of("m.company_id = $1"));
        List<Object> values = new ArrayList<>();
        values.add(me.companyId());
        if (materialId != null && !materialId.isEmpty()) {
            values.add(materialId);
            cond.add(alias + ".material_id = $" + values.size());
        }
        return ApiResult.ok(db.query(select + "\n       JOIN materials m ON m.material_id = " + alias + ".material_id\n"
                + "       WHERE " + String.join(" AND ", cond) + extra + "\n"
                + "       ORDER BY " + orderBy, values.toArray()).rows());
    }

    // --- master_costings ---

    public ApiResult listMasterCostings(AuthUser me, String materialId) {
        return listByMaterial(me, materialId, "SELECT mc.* FROM master_costings mc", "mc", " AND mc.deleted_at IS NULL",
                "mc.revision_number DESC");
    }

    public ApiResult createMasterCosting(AuthUser me, JsonNode b) {
        if (!Js.truthy(get(b, "materialId")) || !Js.present(get(b, "revisionNumber"))) {
            throw new ApiError(400, "materialId and revisionNumber are required.");
        }
        materialOr404(me, get(b, "materialId"));
        return ApiResult.created(db.query(
                "INSERT INTO master_costings (legacy_id, material_id, revision_number, tax_percent, structure_json)\n"
                        + "       VALUES ($1,$2,$3,$4,$5) RETURNING *",
                Js.or(get(b, "legacyId"), null), get(b, "materialId"), get(b, "revisionNumber"),
                Js.or(get(b, "taxPercent"), null), Js.or(get(b, "structureJson"), null)).first());
    }

    // --- price_revisions ---

    public ApiResult listPriceRevisions(AuthUser me, String materialId) {
        return listByMaterial(me, materialId, "SELECT pr.* FROM price_revisions pr", "pr", "", "pr.price_revision_number DESC");
    }

    public ApiResult createPriceRevision(AuthUser me, JsonNode b) {
        if (!Js.truthy(get(b, "materialId")) || !Js.present(get(b, "priceRevisionNumber"))) {
            throw new ApiError(400, "materialId and priceRevisionNumber are required.");
        }
        materialOr404(me, get(b, "materialId"));
        return ApiResult.created(db.query(
                "INSERT INTO price_revisions (legacy_id, material_id, price_revision_number, rm_rate, forex_rate, effective_date)\n"
                        + "       VALUES ($1,$2,$3,$4,$5,$6) RETURNING *",
                Js.or(get(b, "legacyId"), null), get(b, "materialId"), get(b, "priceRevisionNumber"),
                Js.or(get(b, "rmRate"), null), Js.or(get(b, "forexRate"), null), Js.or(get(b, "effectiveDate"), null)).first());
    }

    // --- live_rates ---

    public ApiResult listLiveRates(AuthUser me, String materialId) {
        return listByMaterial(me, materialId, "SELECT lr.* FROM live_rates lr", "lr", "", "lr.rate_month DESC");
    }

    public ApiResult putLiveRate(AuthUser me, JsonNode b) {
        if (!Js.truthy(get(b, "materialId")) || !Js.truthy(get(b, "rateMonth")) || !Js.present(get(b, "rate"))) {
            throw new ApiError(400, "materialId, rateMonth, and rate are required.");
        }
        materialOr404(me, get(b, "materialId"));
        return ApiResult.ok(db.query(
                "INSERT INTO live_rates (material_id, rate_month, rate)\n"
                        + "       VALUES ($1,$2,$3)\n"
                        + "       ON CONFLICT (material_id, rate_month) DO UPDATE SET rate = EXCLUDED.rate\n"
                        + "       RETURNING *", get(b, "materialId"), get(b, "rateMonth"), get(b, "rate")).first());
    }

    // --- forex_history ---

    public ApiResult listForex(AuthUser me, String currencyPair) {
        List<String> cond = new ArrayList<>(List.of("company_id = $1"));
        List<Object> values = new ArrayList<>();
        values.add(me.companyId());
        if (currencyPair != null && !currencyPair.isEmpty()) {
            values.add(currencyPair);
            cond.add("currency_pair = $" + values.size());
        }
        return ApiResult.ok(db.query("SELECT * FROM forex_history WHERE " + String.join(" AND ", cond) + " ORDER BY rate_month DESC",
                values.toArray()).rows());
    }

    public ApiResult putForex(AuthUser me, JsonNode b) {
        if (!Js.truthy(get(b, "currencyPair")) || !Js.truthy(get(b, "rateMonth")) || !Js.present(get(b, "rate"))) {
            throw new ApiError(400, "currencyPair, rateMonth, and rate are required.");
        }
        return ApiResult.ok(db.query(
                "INSERT INTO forex_history (company_id, currency_pair, rate_month, rate)\n"
                        + "       VALUES ($1,$2,$3,$4)\n"
                        + "       ON CONFLICT (company_id, currency_pair, rate_month) DO UPDATE SET rate = EXCLUDED.rate\n"
                        + "       RETURNING *", me.companyId(), get(b, "currencyPair"), get(b, "rateMonth"), get(b, "rate")).first());
    }
}
