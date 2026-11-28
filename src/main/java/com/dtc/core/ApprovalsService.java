package com.dtc.core;

import com.fasterxml.jackson.databind.JsonNode;

import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import static com.dtc.core.Js.get;

/**
 * routes/approvals.js ("Part Price Approval": approval_requests +
 * approval_decisions) and routes/priceApprovals.js ("RM Price Approval":
 * price_approvals + price_approval_decisions). Every level's decision is
 * kept permanently.
 */
public final class ApprovalsService {
    private static final List<String> DECISIONS = List.of("Approved", "Rejected", "Sent Back for Revision");

    private final Db db;

    public ApprovalsService(Db db) {
        this.db = db;
    }

    private static String checkDecision(JsonNode b) {
        JsonNode decision = get(b, "decision");
        if (!decision.isTextual() || !DECISIONS.contains(decision.textValue())) {
            throw new ApiError(400, "decision must be one of: " + String.join(", ", DECISIONS));
        }
        String d = decision.textValue();
        if (!d.equals("Approved") && !Js.truthy(get(b, "comment"))) {
            throw new ApiError(400, "A " + d.toLowerCase(Locale.ROOT) + " needs a comment explaining why.");
        }
        return d;
    }

    // ======================= Part Price Approval ===========================

    public ApiResult list(AuthUser me, String costingLineId, String status) {
        List<String> cond = new ArrayList<>(List.of("cl.company_id = $1"));
        List<Object> values = new ArrayList<>();
        values.add(me.companyId());
        if (costingLineId != null && !costingLineId.isEmpty()) {
            values.add(costingLineId);
            cond.add("ar.costing_line_id = $" + values.size());
        }
        if (status != null && !status.isEmpty()) {
            values.add(status);
            cond.add("ar.status = $" + values.size());
        }
        return ApiResult.ok(db.query("SELECT ar.* FROM approval_requests ar\n"
                + "       JOIN costing_lines cl ON cl.costing_line_id = ar.costing_line_id\n"
                + "       WHERE " + String.join(" AND ", cond) + "\n"
                + "       ORDER BY ar.submitted_on DESC", values.toArray()).rows());
    }

    public ApiResult get1(AuthUser me, String id) {
        Db.Row r = db.query("SELECT ar.* FROM approval_requests ar\n"
                + "       JOIN costing_lines cl ON cl.costing_line_id = ar.costing_line_id\n"
                + "       WHERE ar.approval_request_id = $1 AND cl.company_id = $2", id, me.companyId()).first();
        if (r == null) throw new ApiError(404, "Approval request not found.");
        Map<String, Object> out = new LinkedHashMap<>(r);
        out.put("decisions", db.query("SELECT * FROM approval_decisions WHERE approval_request_id = $1 ORDER BY level", id).rows());
        return ApiResult.ok(out);
    }

    public ApiResult create(AuthUser me, JsonNode b) {
        if (!Js.truthy(get(b, "costingLineId")) || !Js.truthy(get(b, "kind")) || !Js.truthy(get(b, "chainLength"))) {
            throw new ApiError(400, "costingLineId, kind, and chainLength are required.");
        }
        if (db.query("SELECT costing_line_id FROM costing_lines WHERE costing_line_id = $1 AND company_id = $2",
                get(b, "costingLineId"), me.companyId()).first() == null) {
            throw new ApiError(404, "Costing line not found.");
        }
        Db.Row r = db.query("INSERT INTO approval_requests\n"
                        + "         (legacy_id, costing_line_id, cost_breakdown_id, kind, revision_label, chain_length,\n"
                        + "          batch_id, batch_supplier, final_cost, effective_date, submitted_by, submitted_by_user_id, snapshot)\n"
                        + "       VALUES ($1,$2,$3,$4,$5,$6,$7,$8,$9,$10,$11,$12,$13)\n"
                        + "       RETURNING *",
                Js.or(get(b, "legacyId"), null), get(b, "costingLineId"), Js.or(get(b, "costBreakdownId"), null), get(b, "kind"),
                Js.or(get(b, "revisionLabel"), null), get(b, "chainLength"), Js.or(get(b, "batchId"), null),
                Js.or(get(b, "batchSupplier"), null), Js.or(get(b, "finalCost"), null), Js.or(get(b, "effectiveDate"), null),
                me.who(), me.userId(), Js.or(get(b, "snapshot"), null)).first();
        return ApiResult.created(r);
    }

    /** Approve / reject / send back one level (and the whole batch, when the submission is part of one). */
    public ApiResult decide(AuthUser me, String id, JsonNode b) {
        String decision = checkDecision(b);
        JsonNode comment = get(b, "comment");
        List<Db.Row> decided = db.tx(s -> {
            Db.Row rec = s.query("SELECT ar.* FROM approval_requests ar\n"
                    + "         JOIN costing_lines cl ON cl.costing_line_id = ar.costing_line_id\n"
                    + "         WHERE ar.approval_request_id = $1 AND cl.company_id = $2\n"
                    + "         FOR UPDATE OF ar", id, me.companyId()).first();
            if (rec == null) throw new ApiError(404, "Approval request not found.");
            if (!"Pending".equals(rec.str("status"))) {
                throw new ApiError(409, "This submission is already " + rec.str("status") + " -- nothing left to decide.");
            }
            if (!rec.bool("enabled")) throw new ApiError(409, "This submission is disabled. Enable it before deciding.");
            List<Db.Row> targets = rec.get("batch_id") != null
                    ? s.query("SELECT ar.* FROM approval_requests ar\n"
                    + "             JOIN costing_lines cl ON cl.costing_line_id = ar.costing_line_id\n"
                    + "             WHERE ar.batch_id = $1 AND cl.company_id = $2\n"
                    + "             FOR UPDATE OF ar", rec.get("batch_id"), me.companyId()).rows()
                    : List.of(rec);
            List<Db.Row> out = new ArrayList<>();
            for (Db.Row t : targets) {
                int level = t.integer("current_level") + 1;
                int newLevel = t.integer("current_level");
                Object newStatus = t.get("status");
                Object approvedOn = t.get("approved_on");
                if (decision.equals("Approved")) {
                    newLevel = level;
                    if (newLevel >= t.integer("chain_length")) {
                        newStatus = "Approved";
                        approvedOn = OffsetDateTime.now().truncatedTo(ChronoUnit.MILLIS); // JS new Date(): millisecond precision
                    }
                } else {
                    newStatus = decision;
                }
                Db.Row updated = s.query("UPDATE approval_requests SET current_level = $1, status = $2, approved_on = $3\n"
                        + "           WHERE approval_request_id = $4 RETURNING *", newLevel, newStatus, approvedOn,
                        t.get("approval_request_id")).first();
                s.query("INSERT INTO approval_decisions (approval_request_id, level, decision, decided_by, decided_by_user_id, comment)\n"
                        + "           VALUES ($1,$2,$3,$4,$5,$6)", t.get("approval_request_id"), level, decision, me.who(), me.userId(),
                        Js.or(comment, null));
                out.add(updated);
            }
            return out;
        });
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("decided", decided);
        return ApiResult.ok(out);
    }

    public ApiResult setEnabled(AuthUser me, String id, JsonNode b) {
        Db.Row r = db.query("UPDATE approval_requests ar SET enabled = $1\n"
                + "       FROM costing_lines cl\n"
                + "       WHERE ar.approval_request_id = $2 AND ar.costing_line_id = cl.costing_line_id AND cl.company_id = $3\n"
                + "       RETURNING ar.*", Js.truthy(get(b, "enabled")), id, me.companyId()).first();
        if (r == null) throw new ApiError(404, "Approval request not found.");
        return ApiResult.ok(r);
    }

    // ======================= RM Price Approval =============================

    public ApiResult listPrice(AuthUser me, String materialId, String status) {
        List<String> cond = new ArrayList<>(List.of("m.company_id = $1"));
        List<Object> values = new ArrayList<>();
        values.add(me.companyId());
        if (materialId != null && !materialId.isEmpty()) {
            values.add(materialId);
            cond.add("pa.material_id = $" + values.size());
        }
        if (status != null && !status.isEmpty()) {
            values.add(status);
            cond.add("pa.status = $" + values.size());
        }
        return ApiResult.ok(db.query("SELECT pa.* FROM price_approvals pa\n"
                + "       JOIN materials m ON m.material_id = pa.material_id\n"
                + "       WHERE " + String.join(" AND ", cond) + "\n"
                + "       ORDER BY pa.submitted_on DESC", values.toArray()).rows());
    }

    public ApiResult getPrice(AuthUser me, String id) {
        Db.Row r = db.query("SELECT pa.* FROM price_approvals pa\n"
                + "       JOIN materials m ON m.material_id = pa.material_id\n"
                + "       WHERE pa.price_approval_id = $1 AND m.company_id = $2", id, me.companyId()).first();
        if (r == null) throw new ApiError(404, "Price approval not found.");
        Map<String, Object> out = new LinkedHashMap<>(r);
        out.put("decisions", db.query("SELECT * FROM price_approval_decisions WHERE price_approval_id = $1 ORDER BY level", id).rows());
        return ApiResult.ok(out);
    }

    public ApiResult createPrice(AuthUser me, JsonNode b) {
        if (!Js.truthy(get(b, "materialId")) || !Js.truthy(get(b, "proposedRate"))) {
            throw new ApiError(400, "materialId and proposedRate are required.");
        }
        if (db.query("SELECT material_id FROM materials WHERE material_id = $1 AND company_id = $2",
                get(b, "materialId"), me.companyId()).first() == null) {
            throw new ApiError(404, "Material not found.");
        }
        Db.Row r = db.query("INSERT INTO price_approvals\n"
                        + "         (legacy_id, material_id, cost_revision_id, price_revision_id, costing_month, proposed_rate,\n"
                        + "          chain_length, prior_rejection_reason, prior_rejection_level, submitted_by, submitted_by_user_id, breakdown_snapshot)\n"
                        + "       VALUES ($1,$2,$3,$4,$5,$6,$7,$8,$9,$10,$11,$12)\n"
                        + "       RETURNING *",
                Js.or(get(b, "legacyId"), null), get(b, "materialId"), Js.or(get(b, "costRevisionId"), null),
                Js.or(get(b, "priceRevisionId"), null), Js.or(get(b, "costingMonth"), null), get(b, "proposedRate"),
                Js.or(get(b, "chainLength"), 4), Js.or(get(b, "priorRejectionReason"), null),
                Js.or(get(b, "priorRejectionLevel"), null), me.who(), me.userId(),
                Js.or(get(b, "breakdownSnapshot"), null)).first();
        return ApiResult.created(r);
    }

    public ApiResult decidePrice(AuthUser me, String id, JsonNode b) {
        String decision = checkDecision(b);
        JsonNode comment = get(b, "comment");
        Db.Row updated = db.tx(s -> {
            Db.Row rec = s.query("SELECT pa.* FROM price_approvals pa\n"
                    + "         JOIN materials m ON m.material_id = pa.material_id\n"
                    + "         WHERE pa.price_approval_id = $1 AND m.company_id = $2\n"
                    + "         FOR UPDATE OF pa", id, me.companyId()).first();
            if (rec == null) throw new ApiError(404, "Price approval not found.");
            if (!"Pending".equals(rec.str("status"))) {
                throw new ApiError(409, "This submission is already " + rec.str("status") + " -- nothing left to decide.");
            }
            int level = rec.integer("current_level");
            int newLevel = level;
            Object newStatus = rec.get("status");
            Object priorReason = rec.get("prior_rejection_reason");
            Object priorLevel = rec.get("prior_rejection_level");
            if (decision.equals("Approved")) {
                if (level >= rec.integer("chain_length")) newStatus = "Approved";
                else newLevel = level + 1;
            } else {
                newStatus = decision;
                priorReason = comment;
                priorLevel = level;
            }
            Db.Row u = s.query("UPDATE price_approvals SET current_level = $1, status = $2, prior_rejection_reason = $3, prior_rejection_level = $4\n"
                    + "         WHERE price_approval_id = $5 RETURNING *", newLevel, newStatus, priorReason, priorLevel,
                    rec.get("price_approval_id")).first();
            s.query("INSERT INTO price_approval_decisions (price_approval_id, level, decision, decided_by, decided_by_user_id, comment)\n"
                    + "         VALUES ($1,$2,$3,$4,$5,$6)", rec.get("price_approval_id"), level, decision, me.who(), me.userId(),
                    Js.or(comment, null));
            return u;
        });
        return ApiResult.ok(updated);
    }

    /** After a rejection: a NEW row that carries the previous rejection's reason/level forward. */
    public ApiResult resubmitPrice(AuthUser me, String id, JsonNode b) {
        Db.Row prior = db.query("SELECT pa.* FROM price_approvals pa\n"
                + "       JOIN materials m ON m.material_id = pa.material_id\n"
                + "       WHERE pa.price_approval_id = $1 AND m.company_id = $2", id, me.companyId()).first();
        if (prior == null) throw new ApiError(404, "Price approval not found.");
        String st = prior.str("status");
        if (!"Rejected".equals(st) && !"Sent Back for Revision".equals(st)) {
            throw new ApiError(409, "Only a rejected or sent-back submission can be resubmitted.");
        }
        Db.Row r = db.query("INSERT INTO price_approvals\n"
                        + "         (material_id, cost_revision_id, price_revision_id, costing_month, proposed_rate,\n"
                        + "          chain_length, prior_rejection_reason, prior_rejection_level, submitted_by, submitted_by_user_id, breakdown_snapshot)\n"
                        + "       VALUES ($1,$2,$3,$4,$5,$6,$7,$8,$9,$10,$11)\n"
                        + "       RETURNING *",
                prior.get("material_id"), prior.get("cost_revision_id"), prior.get("price_revision_id"),
                Js.or(get(b, "costingMonth"), prior.get("costing_month")), Js.coalesce(get(b, "proposedRate"), prior.get("proposed_rate")),
                prior.get("chain_length"), prior.get("prior_rejection_reason"), prior.get("prior_rejection_level"),
                me.who(), me.userId(), Js.or(get(b, "breakdownSnapshot"), prior.get("breakdown_snapshot"))).first();
        return ApiResult.created(r);
    }
}
