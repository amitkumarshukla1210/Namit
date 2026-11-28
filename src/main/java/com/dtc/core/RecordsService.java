package com.dtc.core;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

import static com.dtc.core.Js.get;

/**
 * routes/records.js -- the record store for EVERYTHING the app saves
 * (table app_records). This is what the HTML's sync layer talks to.
 *
 *   GET /api/records                     every row of this company (deleted ones included)
 *   GET /api/records/:collection         [{ record_key, row_data, sort_order, deleted_at }]
 *   PUT /api/records/:collection/sync    { upserts:[{key,data}], deletedKeys:[key], order:[key] }
 */
public final class RecordsService {
    /** Any of the app's own list names, or '__doc__'. */
    private static final Pattern COLLECTION_NAME = Pattern.compile("__doc__|[a-z][A-Za-z0-9_]{0,79}");

    private final Db db;

    public RecordsService(Db db) {
        this.db = db;
    }

    private static String collectionOr404(String c) {
        if (c == null || !COLLECTION_NAME.matcher(c).matches()) throw new ApiError(404, "Not a valid list name: " + c);
        return c;
    }

    public ApiResult listAll(AuthUser me) {
        return ApiResult.ok(db.query(
                "SELECT collection, record_key, row_data, sort_order, deleted_at FROM app_records\n"
                        + "       WHERE company_id = $1\n"
                        + "       ORDER BY collection, sort_order NULLS LAST, record_key", me.companyId()).rows());
    }

    public ApiResult list(AuthUser me, String collection, String includeDeletedParam) {
        String c = collectionOr404(collection);
        boolean includeDeleted = "true".equals(includeDeletedParam);
        return ApiResult.ok(db.query(
                "SELECT record_key, row_data, sort_order, deleted_at FROM app_records\n"
                        + "       WHERE company_id = $1 AND collection = $2 " + (includeDeleted ? "" : "AND deleted_at IS NULL") + "\n"
                        + "       ORDER BY sort_order NULLS LAST, record_key", me.companyId(), c).rows());
    }

    private static boolean nonEmptyStrings(JsonNode arr) {
        for (JsonNode k : arr) if (!k.isTextual() || Js.trim(k.textValue()).isEmpty()) return false;
        return true;
    }

    public ApiResult sync(AuthUser me, String collection, JsonNode b) {
        String c = collectionOr404(collection);
        if (SERVER_ONLY.contains(c)) throw new ApiError(403, "These rows are changed only through their own screen -- nothing was saved.", "workflow");
        JsonNode upserts = get(b, "upserts");
        JsonNode deletedKeys = get(b, "deletedKeys");
        JsonNode order = get(b, "order");
        boolean hasUpserts = Js.present(upserts), hasDeleted = Js.present(deletedKeys);
        boolean hasOrder = Js.present(order) && !order.isNull(); // order: null means "no order", like undefined
        if (hasUpserts && !upserts.isArray()) throw new ApiError(400, "upserts must be an array.");
        if (hasDeleted && (!deletedKeys.isArray() || !nonEmptyStrings(deletedKeys))) {
            throw new ApiError(400, "deletedKeys must be an array of non-empty strings.");
        }
        if (hasOrder && (!order.isArray() || !nonEmptyStrings(order))) {
            throw new ApiError(400, "order must be an array of non-empty strings.");
        }
        List<String> keys = new ArrayList<>();
        List<JsonNode> datas = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        if (hasUpserts) {
            for (JsonNode u : upserts) {
                JsonNode k = get(u, "key");
                String key = k.isTextual() ? Js.trim(k.textValue()) : "";
                if (key.isEmpty()) throw new ApiError(400, "Every upsert needs a non-empty key.");
                JsonNode data = get(u, "data");
                if (!Js.present(data)) throw new ApiError(400, "Record " + key + ": data is missing.");
                if (seen.contains(key)) throw new ApiError(400, "Key " + key + " appears twice in one sync.");
                seen.add(key);
                keys.add(key);
                datas.add(data);
            }
        }
        List<String> toDelete = new ArrayList<>();
        if (hasDeleted) {
            for (JsonNode k : deletedKeys) {
                String t = Js.trim(k.textValue());
                if (!seen.contains(t)) toDelete.add(t);
            }
        }
        List<String> orderKeys = new ArrayList<>();
        if (hasOrder) for (JsonNode k : order) orderKeys.add(Js.trim(k.textValue()));

        int deleted = db.tx(s -> {
            lockCompany(s, me);
            // Stage N: this older way of saving (used once, the first time a Stage K page opens) keeps
            // nothing from someone who may not edit, and removes nothing unless an Administrator asks
            WorkflowService.Perm perm = WorkflowService.perm(s, me);
            if (!perm.edit()) { keys.clear(); datas.clear(); toDelete.clear(); }
            if (!perm.admin()) toDelete.clear();
            if (!me.isAdmin() && WorkflowService.GUARDED.contains(c)) {
                // Stage L: an approval's status changes only through Approve / Reject -- this older
                // way of saving (used once, the first time the Stage K page opens) skips such changes
                java.util.Map<String, JsonNode> old = currentRows(s, me, c, keys);
                for (int i = keys.size() - 1; i >= 0; i--) {
                    if (WorkflowService.guardViolation(c, old.get(keys.get(i)), datas.get(i)) != null) { keys.remove(i); datas.remove(i); }
                }
                toDelete.clear();
            }
            for (int i = 0; i < keys.size(); i++) {
                s.query("INSERT INTO app_records (company_id, collection, record_key, row_data)\n"
                                + "           VALUES ($1, $2, $3, $4)\n"
                                + "           ON CONFLICT (company_id, collection, record_key) DO UPDATE SET\n"
                                + "             row_data = EXCLUDED.row_data, deleted_at = NULL",
                        me.companyId(), c, keys.get(i), Js.stringify(datas.get(i)));
            }
            int n = 0;
            if (!toDelete.isEmpty()) {
                n = s.query("UPDATE app_records SET deleted_at = now()\n"
                                + "           WHERE company_id = $1 AND collection = $2 AND record_key = ANY($3) AND deleted_at IS NULL",
                        me.companyId(), c, toDelete).rowCount();
            }
            if (hasOrder && perm.edit()) {
                s.query("UPDATE app_records AS a SET sort_order = o.pos\n"
                                + "           FROM unnest($3::text[]) WITH ORDINALITY AS o(key, pos)\n"
                                + "           WHERE a.company_id = $1 AND a.collection = $2 AND a.record_key = o.key\n"
                                + "             AND a.sort_order IS DISTINCT FROM o.pos",
                        me.companyId(), c, orderKeys);
            }
            return n;
        });
        ObjectNode out = Json.object();
        out.put("ok", true);
        out.put("upserted", hasUpserts ? upserts.size() : 0);
        out.put("deleted", deleted);
        return ApiResult.ok(out);
    }

    // =====================================================================
    // Stage K -- the database is the master copy
    //
    //   GET /api/records/state                 everything (live rows + keys of deleted ones), with versions and the change number
    //   GET /api/records/changes?since=N       rows changed after change number N (deleted ones included)
    //   PUT /api/records/:collection/commit    { upserts:[{key,data,base}], deletes:[{key,base}], order?, force?, replaceAll? }
    //        A save says which version of each record it was made from (base; 0 = a new record).
    //        If any of them has been changed (or deleted) by someone else since, nothing is saved
    //        and the answer is 409 with the current copies, so no change is silently overwritten.
    // =====================================================================

    /** Saves of one company are made one after another, so change numbers follow commit order. */
    private static JsonNode parseRow(Db.Row r) {
        Object d = r.get("row_data");
        try { return Json.parse(d instanceof Db.PgJson pj ? pj.text() : String.valueOf(d)); } catch (Exception e) { return null; }
    }

    private static java.util.Map<String, JsonNode> currentRows(Db.Session s, AuthUser me, String c, List<String> keys) throws java.sql.SQLException {
        java.util.Map<String, JsonNode> out = new java.util.HashMap<>();
        if (keys.isEmpty()) return out;
        for (Db.Row r : s.query("SELECT record_key, row_data FROM app_records\n"
                + "       WHERE company_id = $1 AND collection = $2 AND record_key = ANY($3) AND deleted_at IS NULL", me.companyId(), c, keys).rows()) {
            out.put(r.str("record_key"), parseRow(r));
        }
        return out;
    }

    public static void lockCompany(Db.Session s, AuthUser me) throws java.sql.SQLException {
        s.query("SELECT pg_advisory_xact_lock(hashtext('app_records:' || $1::text))", me.companyId());
    }

    private static final String COLS = "collection, record_key, row_data, sort_order, deleted_at, version::int AS version,\n"
            + "       updated_by, change_seq::float8 AS seq";

    private static double maxSeq(Db.Session s, AuthUser me) throws java.sql.SQLException {
        Db.Row r = s.query("SELECT COALESCE(MAX(change_seq), 0)::float8 AS seq FROM app_records WHERE company_id = $1", me.companyId()).first();
        return ((Number) r.get("seq")).doubleValue();
    }

    /** Stage P: lists the server keeps for itself (Project Management) -- never part of the page's sync. */
    private static final String NOT_SERVER_ONLY = " AND collection NOT IN ('dtc_pm_revisions', 'dtc_pm_projects', 'dtc_product_bom')";
    /** Lists only the server changes (Project Management, Product BOM Data) -- refused through /records. */
    public static final Set<String> SERVER_ONLY = Set.of("dtc_pm_revisions", "dtc_pm_projects", "dtc_product_bom");

    public ApiResult state(AuthUser me) {
        return db.tx(s -> {
            lockCompany(s, me);
            // Stage P: Project Management's data is kept here from the first load on
            com.dtc.core.costing.PmService.ensureSeed(s, me);
            java.util.Map<String, Object> out = new java.util.LinkedHashMap<>();
            out.put("seq", maxSeq(s, me));
            out.put("rows", s.query("SELECT " + COLS + " FROM app_records\n"
                    + "       WHERE company_id = $1 AND deleted_at IS NULL" + NOT_SERVER_ONLY + "\n"
                    + "       ORDER BY collection, sort_order NULLS LAST, record_key", me.companyId()).rows());
            // deleted records: only their key and version, so a browser knows not to bring them back
            out.put("deleted", s.query("SELECT collection, record_key, version::int AS version FROM app_records\n"
                    + "       WHERE company_id = $1 AND deleted_at IS NOT NULL" + NOT_SERVER_ONLY, me.companyId()).rows());
            return ApiResult.ok(out);
        });
    }

    public ApiResult changes(AuthUser me, String sinceParam) {
        double since;
        try { since = sinceParam == null ? 0 : Double.parseDouble(sinceParam); } catch (NumberFormatException e) { throw new ApiError(400, "since must be a number."); }
        return db.tx(s -> {
            lockCompany(s, me);
            java.util.Map<String, Object> out = new java.util.LinkedHashMap<>();
            out.put("seq", maxSeq(s, me));
            out.put("rows", s.query("SELECT " + COLS + " FROM app_records\n"
                    + "       WHERE company_id = $1 AND change_seq > $2" + NOT_SERVER_ONLY + "\n"
                    + "       ORDER BY change_seq", me.companyId(), since).rows());
            return ApiResult.ok(out);
        });
    }

    // =====================================================================
    // Stage N (Amit, 2026-10-17): a save needs Edit permission; only an Administrator deletes
    // =====================================================================
    public static final String DELETE_ADMIN_ONLY = "Only an administrator can delete records -- the deletion was not saved.";
    /** Items that are emptied as part of normal work (a staging list, a screen setting) -- not records. */
    static final Set<String> SHRINK_OK = Set.of("rmt_refdata_pending", "ifb_rmtRefdata_pending", "pct_cert_chart");
    /** Items stored whole whose entries are records by name (supplier logins, RFQ attachments). */
    static final Set<String> MAP_DOCS = Set.of("pct_users", "pct_rfq_attach_blobs");

    /** How many records an item stored whole holds: a list's rows, an object's lists' rows (and a map's entries). */
    static int docCount(String key, JsonNode raw) {
        if (raw == null || raw.isNull()) return 0;
        if (raw.isArray()) return raw.size();
        if (!raw.isObject()) return 0;
        int n = MAP_DOCS.contains(key) ? raw.size() : 0;
        for (java.util.Iterator<JsonNode> it = raw.elements(); it.hasNext(); ) { JsonNode v = it.next(); if (v.isArray()) n += v.size(); }
        return n;
    }

    private static JsonNode docRaw(JsonNode rowData) {
        JsonNode raw = rowData == null ? null : rowData.get("raw");
        if (raw == null || !raw.isTextual()) return null;
        try { return Json.parse(raw.textValue()); } catch (Exception e) { return null; }
    }

    /**
     * The keys of a save (not by an Administrator) that delete records, or none: rows taken out of a list
     * (more rows removed than added -- a row whose key changes is removed and added, which is an edit),
     * an item stored whole that now holds fewer records, or an item removed altogether.
     * oldLive: the live records the database holds for these keys (key -> data).
     */
    public static List<String> deleteViolations(String coll, List<String> keys, List<JsonNode> datas, List<String> delKeys, java.util.Map<String, JsonNode> oldLive) {
        List<String> out = new ArrayList<>();
        if (coll.equals("__doc__")) {
            for (int i = 0; i < keys.size(); i++) {
                String k = keys.get(i);
                if (SHRINK_OK.contains(k) || !oldLive.containsKey(k)) continue;
                if (docCount(k, docRaw(datas.get(i))) < docCount(k, docRaw(oldLive.get(k)))) out.add(k);
            }
            for (String k : delKeys) if (oldLive.containsKey(k) && !SHRINK_OK.contains(k) && docCount(k, docRaw(oldLive.get(k))) > 0) out.add(k);
            return out;
        }
        int added = 0;
        for (String k : keys) if (!oldLive.containsKey(k)) added++;
        List<String> removed = new ArrayList<>();
        for (String k : delKeys) if (oldLive.containsKey(k)) removed.add(k);
        if (removed.size() > added) out.addAll(removed);
        return out;
    }

    public ApiResult commit(AuthUser me, String collection, JsonNode b) {
        String c = collectionOr404(collection);
        if (SERVER_ONLY.contains(c)) throw new ApiError(403, "These rows are changed only through their own screen -- nothing was saved.", "workflow");
        JsonNode upserts = get(b, "upserts"), deletes = get(b, "deletes"), order = get(b, "order");
        boolean force = Js.truthy(get(b, "force"));
        boolean replaceAll = Js.truthy(get(b, "replaceAll")); // restore from backup: rows not sent are removed
        if ((force || replaceAll) && !me.isAdmin()) throw new ApiError(403, "Only an administrator can replace the database copy.");
        if (replaceAll && !force) throw new ApiError(400, "replaceAll needs force.");
        if (Js.present(upserts) && !upserts.isArray()) throw new ApiError(400, "upserts must be an array.");
        if (Js.present(deletes) && !deletes.isArray()) throw new ApiError(400, "deletes must be an array.");
        boolean hasOrder = Js.present(order) && !order.isNull();
        if (hasOrder && (!order.isArray() || !nonEmptyStrings(order))) throw new ApiError(400, "order must be an array of non-empty strings.");
        List<String> keys = new ArrayList<>();
        List<JsonNode> datas = new ArrayList<>();
        List<Long> bases = new ArrayList<>();
        List<String> delKeys = new ArrayList<>();
        List<Long> delBases = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        if (Js.present(upserts)) for (JsonNode u : upserts) {
            JsonNode k = get(u, "key");
            String key = k.isTextual() ? Js.trim(k.textValue()) : "";
            if (key.isEmpty()) throw new ApiError(400, "Every upsert needs a non-empty key.");
            JsonNode data = get(u, "data");
            if (!Js.present(data)) throw new ApiError(400, "Record " + key + ": data is missing.");
            if (!seen.add(key)) throw new ApiError(400, "Key " + key + " appears twice in one save.");
            keys.add(key); datas.add(data); bases.add(get(u, "base").asLong(0));
        }
        if (Js.present(deletes)) for (JsonNode d : deletes) {
            JsonNode k = get(d, "key");
            String key = k.isTextual() ? Js.trim(k.textValue()) : "";
            if (key.isEmpty()) throw new ApiError(400, "Every delete needs a non-empty key.");
            if (!seen.add(key)) throw new ApiError(400, "Key " + key + " appears twice in one save.");
            delKeys.add(key); delBases.add(get(d, "base").asLong(0));
        }
        List<String> orderKeys = new ArrayList<>();
        if (hasOrder) for (JsonNode k : order) orderKeys.add(Js.trim(k.textValue()));
        Object who = me.who();
        String by = who == null ? null : (who instanceof JsonNode jn ? (jn.isTextual() ? jn.textValue() : jn.toString()) : who.toString());

        return db.tx(s -> {
            lockCompany(s, me);
            List<String> all = new ArrayList<>(keys);
            all.addAll(delKeys);
            java.util.Map<String, Db.Row> cur = new java.util.HashMap<>();
            if (!all.isEmpty()) {
                for (Db.Row r : s.query("SELECT record_key, row_data, deleted_at, version::int AS version, updated_by FROM app_records\n"
                        + "       WHERE company_id = $1 AND collection = $2 AND record_key = ANY($3) FOR UPDATE", me.companyId(), c, all).rows()) {
                    cur.put(r.str("record_key"), r);
                }
            }
            // Stage N: a save needs Edit permission (Admin > Level Permissions); only an Administrator deletes
            WorkflowService.Perm perm = WorkflowService.perm(s, me);
            if (!perm.edit()) {
                java.util.Map<String, Object> out = new java.util.LinkedHashMap<>();
                out.put("error", "You can look at the data but not change it (no Edit permission in Admin > Level Permissions) -- nothing was saved.");
                out.put("code", "permission");
                return new ApiResult(403, out);
            }
            if (!perm.admin()) {
                java.util.Map<String, JsonNode> live = new java.util.HashMap<>();
                cur.forEach((k, r) -> { if (r.get("deleted_at") == null) live.put(k, parseRow(r)); });
                List<String> del = deleteViolations(c, keys, datas, delKeys, live);
                if (!del.isEmpty()) {
                    java.util.Map<String, Object> out = new java.util.LinkedHashMap<>();
                    out.put("error", DELETE_ADMIN_ONLY);
                    out.put("code", "workflow");
                    out.put("refused", del);
                    return new ApiResult(403, out);
                }
            }
            // Stage L: only Approve / Reject (or Admin) may change an approval's status, level or signatures,
            // and only Admin may delete approval records
            if (!me.isAdmin() && WorkflowService.GUARDED.contains(c)) {
                List<String> refused = new ArrayList<>();
                String why = null;
                for (int i = 0; i < keys.size(); i++) {
                    Db.Row r = cur.get(keys.get(i));
                    JsonNode old = r != null && r.get("deleted_at") == null ? parseRow(r) : null;
                    String v = WorkflowService.guardViolation(c, old, datas.get(i));
                    if (v != null) { refused.add(keys.get(i)); if (why == null) why = v; }
                }
                for (String k : delKeys) {
                    Db.Row r = cur.get(k);
                    if (r != null && r.get("deleted_at") == null) { refused.add(k); if (why == null) why = "Only an administrator can delete approval records."; }
                }
                if (!refused.isEmpty()) {
                    java.util.Map<String, Object> out = new java.util.LinkedHashMap<>();
                    out.put("error", why);
                    out.put("code", "workflow");
                    out.put("refused", refused);
                    return new ApiResult(403, out);
                }
            }
            List<Object> conflicts = new ArrayList<>();
            if (!force) {
                for (int i = 0; i < keys.size(); i++) {
                    Db.Row r = cur.get(keys.get(i));
                    boolean live = r != null && r.get("deleted_at") == null;
                    long have = live ? ((Number) r.get("version")).longValue() : 0;
                    if (have != bases.get(i)) conflicts.add(conflict(keys.get(i), r));
                }
                for (int i = 0; i < delKeys.size(); i++) {
                    Db.Row r = cur.get(delKeys.get(i));
                    boolean live = r != null && r.get("deleted_at") == null;
                    if (live && ((Number) r.get("version")).longValue() != delBases.get(i)) conflicts.add(conflict(delKeys.get(i), r));
                }
            }
            if (!conflicts.isEmpty()) {
                java.util.Map<String, Object> out = new java.util.LinkedHashMap<>();
                out.put("error", "Someone else changed this since you loaded it. Refresh to see their change, then make yours again.");
                out.put("conflicts", conflicts);
                // nothing is written; the transaction ends without changes
                return new ApiResult(409, out);
            }
            for (int i = 0; i < keys.size(); i++) {
                s.query("INSERT INTO app_records (company_id, collection, record_key, row_data, updated_by)\n"
                                + "           VALUES ($1, $2, $3, $4, $5)\n"
                                + "           ON CONFLICT (company_id, collection, record_key) DO UPDATE SET\n"
                                + "             row_data = EXCLUDED.row_data, deleted_at = NULL, updated_by = EXCLUDED.updated_by",
                        me.companyId(), c, keys.get(i), Js.stringify(datas.get(i)), by);
            }
            if (!delKeys.isEmpty()) {
                s.query("UPDATE app_records SET deleted_at = now(), updated_by = $4\n"
                        + "           WHERE company_id = $1 AND collection = $2 AND record_key = ANY($3) AND deleted_at IS NULL",
                        me.companyId(), c, delKeys, by);
            }
            if (replaceAll) {
                s.query("UPDATE app_records SET deleted_at = now(), updated_by = $4\n"
                        + "           WHERE company_id = $1 AND collection = $2 AND deleted_at IS NULL AND NOT (record_key = ANY($3))",
                        me.companyId(), c, keys, by);
            }
            if (hasOrder) {
                s.query("UPDATE app_records AS a SET sort_order = o.pos\n"
                                + "           FROM unnest($3::text[]) WITH ORDINALITY AS o(key, pos)\n"
                                + "           WHERE a.company_id = $1 AND a.collection = $2 AND a.record_key = o.key\n"
                                + "             AND a.sort_order IS DISTINCT FROM o.pos",
                        me.companyId(), c, orderKeys);
            }
            ObjectNode versions = Json.object();
            if (!all.isEmpty()) {
                for (Db.Row r : s.query("SELECT record_key, version::int AS version, deleted_at FROM app_records\n"
                        + "       WHERE company_id = $1 AND collection = $2 AND record_key = ANY($3)", me.companyId(), c, all).rows()) {
                    versions.put(r.str("record_key"), r.get("deleted_at") == null ? ((Number) r.get("version")).longValue() : 0);
                }
            }
            ObjectNode out = Json.object();
            out.put("ok", true);
            out.set("versions", versions);
            out.put("seq", maxSeq(s, me));
            return ApiResult.ok(out);
        });
    }

    private static java.util.Map<String, Object> conflict(String key, Db.Row r) {
        java.util.Map<String, Object> o = new java.util.LinkedHashMap<>();
        o.put("key", key);
        boolean live = r != null && r.get("deleted_at") == null;
        o.put("version", live ? ((Number) r.get("version")).intValue() : 0);
        o.put("deleted", !live);
        o.put("updatedBy", r == null ? null : r.str("updated_by"));
        o.put("data", live ? r.get("row_data") : null);
        return o;
    }
}
