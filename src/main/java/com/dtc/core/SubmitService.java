package com.dtc.core;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static com.dtc.core.Js.get;

/**
 * Stage M2 -- submitting a request is done by the server (2026-10-17).
 *
 *   POST /api/workflow/submit  { kind, sets: { <list or __doc__>: { upserts:[{key,data,base}], deletes:[{key,base}], order? } } }
 *
 * Everything one Submit / Price Change Request / Send for Approval button saves -- the request(s) and
 * whatever goes with them (a new Price Revision, the SAP rows now "Waiting for Approval", the
 * revision's "Pending Approval" chip, the cleared Reference Data list, ...) -- arrives in ONE request
 * and is saved in ONE transaction, or not at all. The server:
 *   - checks the person may edit (Admin > Level Permissions "Edit"; suppliers may),
 *   - checks nobody changed any of those records since this page loaded them (as every save does),
 *   - takes every new request as Pending at the first level, nothing signed, no number,
 *   - refuses a second request while one is already waiting for the same thing
 *     (the same Price Revision, monthly sheet, SAP row, provisional, or costing line),
 *   - writes who submitted it (from the login: submittedByLogin, and submittedBy of an RM request)
 *     and when (submittedOn of a Part request), itself.
 * A plain save can no longer submit a request (WorkflowService.guardViolation).
 */
public final class SubmitService {
    private final Db db;

    public SubmitService(Db db) {
        this.db = db;
    }

    private static String text(JsonNode v) {
        return v == null || v.isNull() || v.isMissingNode() ? "" : (v.isTextual() ? v.textValue() : Js.string(v));
    }

    private static JsonNode parse(Object rowData) {
        try { return Json.parse(rowData instanceof Db.PgJson pj ? pj.text() : String.valueOf(rowData)); } catch (Exception e) { return null; }
    }

    private record Up(String key, JsonNode data, long base) {}
    private record Del(String key, long base) {}
    private record Set1(String coll, List<Up> ups, List<Del> dels, List<String> order) {}

    public ApiResult submit(AuthUser me, JsonNode b) {
        return run(me, b, false);
    }

    /**
     * Stage N -- an Import from Excel, through the server (2026-10-17):
     *   POST /api/records/import  { kind, sets: { <list or __doc__>: { upserts, deletes, order? } } }
     * Everything one import saves, in one transaction: the person needs Upload Data (Admin > Level
     * Permissions), nobody may have changed those records since, and an import cannot submit or decide
     * an approval. An import replaces what its file covers, so it may also remove rows (Amit's choice).
     */
    public ApiResult importSets(AuthUser me, JsonNode b) {
        return run(me, b, true);
    }

    private ApiResult run(AuthUser me, JsonNode b, boolean imp) {
        String kind = text(get(b, "kind"));
        JsonNode sets = get(b, "sets");
        String nothing = imp ? " Nothing was imported." : " Nothing was submitted.";
        if (!(sets instanceof ObjectNode so) || so.size() == 0) throw new ApiError(400, imp ? "Nothing to import." : "Nothing to submit.");
        List<Set1> all = new ArrayList<>();
        for (java.util.Iterator<Map.Entry<String, JsonNode>> it = so.fields(); it.hasNext(); ) {
            Map.Entry<String, JsonNode> e = it.next();
            String coll = e.getKey();
            if (!coll.equals("__doc__") && !coll.matches("[a-z][A-Za-z0-9_]{0,79}")) throw new ApiError(400, "Not a valid list name: " + coll);
            List<Up> ups = new ArrayList<>();
            List<Del> dels = new ArrayList<>();
            List<String> order = null;
            Set<String> seen = new LinkedHashSet<>();
            JsonNode u = get(e.getValue(), "upserts"), d = get(e.getValue(), "deletes"), o = get(e.getValue(), "order");
            if (u != null && u.isArray()) for (JsonNode x : u) {
                String k = text(get(x, "key")).trim();
                if (k.isEmpty() || !seen.add(k)) throw new ApiError(400, "Every record needs one non-empty key.");
                if (!Js.present(get(x, "data"))) throw new ApiError(400, "Record " + k + ": data is missing.");
                ups.add(new Up(k, get(x, "data"), get(x, "base").asLong(0)));
            }
            if (d != null && d.isArray()) for (JsonNode x : d) {
                String k = text(get(x, "key")).trim();
                if (k.isEmpty() || !seen.add(k)) throw new ApiError(400, "Every record needs one non-empty key.");
                dels.add(new Del(k, get(x, "base").asLong(0)));
            }
            if (o != null && o.isArray()) { order = new ArrayList<>(); for (JsonNode k : o) order.add(text(k).trim()); }
            all.add(new Set1(coll, ups, dels, order));
        }
        String by = WorkflowService.loginOf(me);
        return db.tx(s -> {
            RecordsService.lockCompany(s, me);
            WorkflowService.Perm perm = WorkflowService.perm(s, me);
            if (imp ? !perm.uploadData() : !perm.edit()) {
                throw new ApiError(403, imp ? "You do not have Upload Data permission -- nothing was imported." : "You do not have Edit permission -- nothing was submitted.", "permission");
            }
            // ---- what the database holds now
            Map<String, Map<String, Db.Row>> cur = new LinkedHashMap<>();
            for (Set1 st : all) {
                List<String> keys = new ArrayList<>();
                st.ups.forEach(x -> keys.add(x.key));
                st.dels.forEach(x -> keys.add(x.key));
                Map<String, Db.Row> m = new LinkedHashMap<>();
                if (!keys.isEmpty()) for (Db.Row r : s.query("SELECT record_key, row_data, deleted_at, version::int AS version, updated_by FROM app_records\n"
                        + "       WHERE company_id = $1 AND collection = $2 AND record_key = ANY($3) FOR UPDATE", me.companyId(), st.coll, keys).rows()) {
                    m.put(r.str("record_key"), r);
                }
                cur.put(st.coll, m);
            }
            // ---- nobody changed them since this page loaded them
            List<Object> conflicts = new ArrayList<>();
            for (Set1 st : all) {
                Map<String, Db.Row> m = cur.get(st.coll);
                for (Up u : st.ups) {
                    Db.Row r = m.get(u.key);
                    boolean live = r != null && r.get("deleted_at") == null;
                    long have = live ? ((Number) r.get("version")).longValue() : 0;
                    if (have != u.base) conflicts.add(conflict(st.coll, u.key, r));
                }
                for (Del dl : st.dels) {
                    Db.Row r = m.get(dl.key);
                    if (r != null && r.get("deleted_at") == null && ((Number) r.get("version")).longValue() != dl.base) conflicts.add(conflict(st.coll, dl.key, r));
                }
            }
            if (!conflicts.isEmpty()) {
                Map<String, Object> out = new LinkedHashMap<>();
                out.put("error", imp ? "Someone else changed this since you loaded it -- nothing was imported. Refresh, then import again."
                        : "Someone else changed this since you loaded it -- nothing was submitted. Refresh to see their change, then submit again.");
                out.put("code", "conflict");
                out.put("conflicts", conflicts);
                return new ApiResult(409, out);
            }
            // ---- the requests: Pending at the first level, not a second one for the same thing, stamped
            Instant now = Instant.now();
            int requests = 0;
            for (Set1 st : all) {
                Map<String, Db.Row> m = cur.get(st.coll);
                Set<String> mine = new LinkedHashSet<>();
                st.ups.forEach(x -> mine.add(x.key));
                for (Up u : st.ups) {
                    Db.Row r = m.get(u.key);
                    JsonNode old = r != null && r.get("deleted_at") == null ? parse(r.get("row_data")) : null;
                    String v = WorkflowService.guardViolation(st.coll, old, u.data, !imp);
                    if (v != null && !perm.admin()) throw new ApiError(403, v + nothing, "workflow");
                    if (imp || !WorkflowService.isSubmission(st.coll, old, u.data)) continue;
                    requests++;
                    String dup = duplicate(s, me, st.coll, u.data, mine);
                    if (dup != null) throw new ApiError(409, dup + nothing, "duplicate");
                    ObjectNode o = (ObjectNode) u.data;
                    // who really pressed the button, from the login -- kept beside what the page shows
                    // (a Part request shows the revision's creator as "Submitted by")
                    o.put("submittedByLogin", by);
                    if (st.coll.equals("rmt_price_approvals")) o.put("submittedBy", by);
                    if (o.has("submittedOn")) o.put("submittedOn", Json.iso(now));
                }
                if (WorkflowService.GUARDED.contains(st.coll) && !st.dels.isEmpty() && !perm.admin()) {
                    for (Del dl : st.dels) {
                        Db.Row r = m.get(dl.key);
                        if (r != null && r.get("deleted_at") == null) throw new ApiError(403, "Only an administrator can delete approval records." + nothing, "workflow");
                    }
                }
                // Stage N: only an Administrator deletes. An import is the exception (Amit, 2026-10-17:
                // "export and import for data only by user, row should be deleted"): someone with
                // Upload Data may import a file that also removes the rows not in it.
                if (!imp && !perm.admin()) {
                    Map<String, JsonNode> live = new LinkedHashMap<>();
                    m.forEach((k, r) -> { if (r.get("deleted_at") == null) live.put(k, parse(r.get("row_data"))); });
                    List<String> ks = new ArrayList<>(); List<JsonNode> ds = new ArrayList<>(); List<String> dk = new ArrayList<>();
                    st.ups.forEach(x -> { ks.add(x.key); ds.add(x.data); });
                    st.dels.forEach(x -> dk.add(x.key));
                    if (!RecordsService.deleteViolations(st.coll, ks, ds, dk, live).isEmpty()) {
                        throw new ApiError(403, RecordsService.DELETE_ADMIN_ONLY + nothing, "workflow");
                    }
                }
            }
            // ---- save everything
            List<Object> changes = new ArrayList<>();
            for (Set1 st : all) {
                for (Up u : st.ups) {
                    String t = Js.stringify(u.data);
                    Db.Row r = s.query("INSERT INTO app_records (company_id, collection, record_key, row_data, updated_by)\n"
                            + "           VALUES ($1, $2, $3, $4, $5)\n"
                            + "           ON CONFLICT (company_id, collection, record_key) DO UPDATE SET\n"
                            + "             row_data = EXCLUDED.row_data, deleted_at = NULL, updated_by = EXCLUDED.updated_by\n"
                            + "           RETURNING version::int AS version", me.companyId(), st.coll, u.key, t, by).first();
                    Map<String, Object> c = new LinkedHashMap<>();
                    c.put("collection", st.coll); c.put("key", u.key); c.put("data", new Db.PgJson("json", t)); c.put("version", ((Number) r.get("version")).intValue());
                    changes.add(c);
                }
                if (!st.dels.isEmpty()) {
                    List<String> keys = new ArrayList<>();
                    st.dels.forEach(x -> keys.add(x.key));
                    s.query("UPDATE app_records SET deleted_at = now(), updated_by = $4 WHERE company_id = $1 AND collection = $2 AND record_key = ANY($3) AND deleted_at IS NULL",
                            me.companyId(), st.coll, keys, by);
                    for (String k : keys) {
                        Map<String, Object> c = new LinkedHashMap<>();
                        c.put("collection", st.coll); c.put("key", k); c.put("deleted", true); c.put("version", 0);
                        changes.add(c);
                    }
                }
                if (st.order != null && !st.order.isEmpty()) {
                    s.query("UPDATE app_records AS a SET sort_order = o.pos\n"
                                    + "           FROM unnest($3::text[]) WITH ORDINALITY AS o(key, pos)\n"
                                    + "           WHERE a.company_id = $1 AND a.collection = $2 AND a.record_key = o.key\n"
                                    + "             AND a.sort_order IS DISTINCT FROM o.pos",
                            me.companyId(), st.coll, st.order);
                }
            }
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("ok", true);
            out.put("kind", kind);
            if (imp) out.put("imported", true);
            out.put("requests", requests);
            out.put("by", by);
            out.put("changes", changes);
            return ApiResult.ok(out);
        });
    }

    private static Map<String, Object> conflict(String coll, String key, Db.Row r) {
        Map<String, Object> c = new LinkedHashMap<>();
        c.put("coll", coll);
        c.put("key", key);
        boolean live = r != null && r.get("deleted_at") == null;
        c.put("version", live ? ((Number) r.get("version")).intValue() : 0);
        c.put("deleted", r != null && !live);
        c.put("updatedBy", r == null ? null : r.get("updated_by"));
        c.put("data", live ? r.get("row_data") : null);
        return c;
    }

    /** A request already waiting for the same thing, or null. */
    private static String duplicate(Db.Session s, AuthUser me, String coll, JsonNode d, Set<String> mine) throws java.sql.SQLException {
        for (Db.Row r : s.query("SELECT record_key, row_data FROM app_records WHERE company_id = $1 AND collection = $2 AND deleted_at IS NULL",
                me.companyId(), coll).rows()) {
            if (mine.contains(r.str("record_key"))) continue;
            JsonNode x = parse(r.get("row_data"));
            if (x == null || !"Pending".equals(text(x.get("status")))) continue;
            if (coll.equals("rmt_price_approvals")) {
                if (Js.truthy(d.get("priceRevisionId")) && same(d.get("priceRevisionId"), x.get("priceRevisionId"))) {
                    return "A request for this Price Revision is already waiting for approval (submitted by " + text(x.get("submittedBy")) + ").";
                }
                if (Js.truthy(d.get("provisionalFor")) && Js.truthy(x.get("provisionalFor"))
                        && same(d.get("provisionalFor").get("approvalId"), x.get("provisionalFor").get("approvalId"))
                        && same(d.get("provisionalFor").get("seq"), x.get("provisionalFor").get("seq"))) {
                    return "This provisional certificate is already waiting for approval.";
                }
                if (Js.truthy(d.get("sheetId")) && !Js.truthy(d.get("priceRevisionId")) && same(d.get("sheetId"), x.get("sheetId"))
                        && same(d.get("monthLabel"), x.get("monthLabel"))) {
                    return "This costing sheet's price for " + text(d.get("monthLabel")) + " is already waiting for approval.";
                }
                Set<String> want = sapIds(d), have = sapIds(x);
                for (String id : want) if (have.contains(id)) return "This SAP RM row is already waiting for approval.";
            } else {
                // a costing line: one request at a time (any of its revisions)
                if (Js.present(d.get("rowIndex")) && same(d.get("rowIndex"), x.get("rowIndex"))) {
                    return text(x.get("revLabel")) + " of this line is already waiting for approval (submitted by " + text(x.get("submittedBy")) + ").";
                }
            }
        }
        return null;
    }

    private static boolean same(JsonNode a, JsonNode b) {
        if (a == null || b == null || a.isNull() || b.isNull() || a.isMissingNode() || b.isMissingNode()) return false;
        if (a.isNumber() && b.isNumber()) return a.doubleValue() == b.doubleValue();
        return a.isTextual() && b.isTextual() && a.textValue().equals(b.textValue());
    }

    private static Set<String> sapIds(JsonNode a) {
        Set<String> out = new LinkedHashSet<>();
        if (Js.truthy(a.get("sapRmFor")) && a.get("sapRmFor").get("id") != null) out.add(text(a.get("sapRmFor").get("id")));
        JsonNode b = a.get("sapRmBatch");
        if (Js.truthy(b) && b.get("ids") instanceof ArrayNode ids) for (JsonNode id : ids) out.add(text(id));
        return out;
    }
}
