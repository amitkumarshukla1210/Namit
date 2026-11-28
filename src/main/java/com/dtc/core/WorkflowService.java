package com.dtc.core;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import static com.dtc.core.Js.get;
import static com.dtc.core.Js.truthy;

/**
 * Stage L -- the approval decisions are taken on the server (2026-10-17).
 *
 * The page used to approve / reject by changing its own copy of the lists and saving them.
 * Now the decision is one request: the server checks who is asking (from the login token,
 * not from the browser), that the request is still waiting at the level the person saw, and
 * then makes every change the decision brings with it -- the approval record, the revision,
 * the costing, the SAP register, the reference data -- in ONE database transaction. The page
 * then loads exactly what was saved.
 *
 *   POST /api/workflow/rm/decide      RM Price Approval (cost + price, multi-line, provisional,
 *                                     reference data change, new SAP RM code, older sheet price)
 *   POST /api/workflow/rmcode/decide  RM Code Development (approve / reject / send for correction)
 *   POST /api/workflow/part/decide    Part Price Approval (Should / Running and Project Costing)
 *
 * The rules are the page's own (the same fields, in the same order). Who may sign is unchanged:
 * anyone with the approval right ("Approval - Raw Material Costing" / "Approval - Part Costing"
 * in Admin > Level Permissions). Certificate numbers are issued once, on final approval, and
 * kept on the record.
 */
public final class WorkflowService {
    private static final JsonNodeFactory F = JsonNodeFactory.instance;
    private static final String DOC = "__doc__";
    private static final int RM_LEVELS = 4, PART_LEVELS = 4;
    private static final Pattern PRICE_CERT = Pattern.compile("PRICE_RM[0-9]+(-[0-9]+)?_[0-9]{4}[0-9]{5,}");
    private static final Pattern COST_CERT = Pattern.compile("COST_RM[0-9]+(-[0-9]+)?_[0-9]{4}[0-9]{4,}");
    private static final Map<String, String[]> PART_REGS = Map.of(
            "shouldcost", new String[]{"pct_should_cost", "pct_part_approvals"},
            "rfq", new String[]{"pct_rfq_cost", "pct_rfq_approvals"},
            "project", new String[]{"pct_project_cost", "pct_project_approvals"});
    /** Admin > Level Permissions as the page starts them (DEFAULT_RULES). */
    private static final Map<String, String[]> DEFAULT_RULES = Map.of(
            "1", new String[]{"view"},
            "2", new String[]{"view", "edit"},
            "3", new String[]{"view", "edit", "uploadData"},
            "4", new String[]{"view", "edit", "uploadData", "approvalPart", "approvalRM"});

    private final Db db;

    public WorkflowService(Db db) {
        this.db = db;
    }

    // ===================================================================================
    // One transaction: records read for change are locked, everything written is returned
    // ===================================================================================
    private static final class Tx {
        final Db.Session s;
        final AuthUser me;
        final String by;
        final Map<String, ObjectNode> written = new LinkedHashMap<>(); // "coll\u0001key" -> data
        final Map<String, JsonNode> cache = new LinkedHashMap<>();

        Tx(Db.Session s, AuthUser me) {
            this.s = s;
            this.me = me;
            JsonNode id = me.loginId();
            this.by = id == null || id.isNull() ? "Unknown" : (id.isTextual() ? id.textValue() : Js.string(id));
        }

        /** A live record (null if there is none). The same object is handed out again within the transaction. */
        JsonNode rec(String coll, String key) throws java.sql.SQLException {
            String ck = coll + "\u0001" + key;
            if (cache.containsKey(ck)) return cache.get(ck);
            Db.Row r = s.query("SELECT row_data FROM app_records WHERE company_id = $1 AND collection = $2 AND record_key = $3"
                    + " AND deleted_at IS NULL FOR UPDATE", me.companyId(), coll, key).first();
            JsonNode v = r == null ? null : parse(((Db.PgJson) r.get("row_data")).text());
            cache.put(ck, v);
            return v;
        }

        /** Every live record of a list, in the list's order, as [key, data]. */
        List<Object[]> list(String coll) throws java.sql.SQLException {
            List<Object[]> out = new ArrayList<>();
            for (Db.Row r : s.query("SELECT record_key, row_data FROM app_records WHERE company_id = $1 AND collection = $2"
                    + " AND deleted_at IS NULL ORDER BY sort_order NULLS LAST, record_key FOR UPDATE", me.companyId(), coll).rows()) {
                String key = r.str("record_key"), ck = coll + "\u0001" + key;
                JsonNode v = cache.containsKey(ck) ? cache.get(ck) : parse(((Db.PgJson) r.get("row_data")).text());
                cache.put(ck, v);
                out.add(new Object[]{key, v});
            }
            return out;
        }

        /** The first live record of a list whose field equals the value (JS ===). */
        Object[] find(String coll, String field, JsonNode value) throws java.sql.SQLException {
            if (value == null) return null;
            for (Object[] kv : list(coll)) {
                JsonNode v = get((JsonNode) kv[1], field);
                if (strictEq(v, value)) return kv;
            }
            return null;
        }

        /** An item stored whole: its saved text, parsed (null when there is none). */
        JsonNode doc(String key) throws java.sql.SQLException {
            JsonNode d = rec(DOC, key);
            if (d == null) return null;
            JsonNode raw = d.get("raw");
            return raw != null && raw.isTextual() ? parse(raw.textValue()) : null;
        }

        void put(String coll, String key, JsonNode data) {
            if (!(data instanceof ObjectNode o)) throw new ApiError(500, "Record " + key + " is not an object.");
            written.put(coll + "\u0001" + key, o);
            cache.put(coll + "\u0001" + key, o);
        }

        void putDoc(String key, JsonNode value) {
            ObjectNode d = F.objectNode();
            d.put("raw", Js.stringify(value));
            written.put(DOC + "\u0001" + key, d);
            cache.put(DOC + "\u0001" + key, d);
        }

        /** Writes everything and answers with the saved copies and their versions. */
        Map<String, Object> commit(Map<String, Object> out) throws java.sql.SQLException {
            List<Object> changes = new ArrayList<>();
            for (Map.Entry<String, ObjectNode> e : written.entrySet()) {
                String[] ck = e.getKey().split("\u0001", 2);
                s.query("INSERT INTO app_records (company_id, collection, record_key, row_data, updated_by)\n"
                                + "           VALUES ($1, $2, $3, $4, $5)\n"
                                + "           ON CONFLICT (company_id, collection, record_key) DO UPDATE SET\n"
                                + "             row_data = EXCLUDED.row_data, deleted_at = NULL, updated_by = EXCLUDED.updated_by",
                        me.companyId(), ck[0], ck[1], Js.stringify(e.getValue()), by);
                Db.Row v = s.query("SELECT version::int AS version FROM app_records WHERE company_id = $1 AND collection = $2 AND record_key = $3",
                        me.companyId(), ck[0], ck[1]).first();
                Map<String, Object> c = new LinkedHashMap<>();
                c.put("collection", ck[0]);
                c.put("key", ck[1]);
                c.put("data", new Db.PgJson("json", Js.stringify(e.getValue())));
                c.put("version", ((Number) v.get("version")).intValue());
                changes.add(c);
            }
            out.put("ok", true);
            out.put("by", by);
            out.put("changes", changes);
            return out;
        }
    }

    private static JsonNode parse(String text) {
        try {
            return Json.parse(text);
        } catch (Exception e) {
            throw new ApiError(500, "A saved record could not be read.");
        }
    }

    private static boolean strictEq(JsonNode a, JsonNode b) {
        if (a == null || b == null || a.isMissingNode() || b.isMissingNode()) return false;
        if (a.isNumber() && b.isNumber()) return a.doubleValue() == b.doubleValue();
        if (a.isTextual() && b.isTextual()) return a.textValue().equals(b.textValue());
        if (a.isBoolean() && b.isBoolean()) return a.booleanValue() == b.booleanValue();
        if (a.isNull() && b.isNull()) return true;
        return false; // objects / arrays: never === across two parsed copies
    }

    private static String text(JsonNode v) {
        return v == null || v.isNull() || v.isMissingNode() ? "" : (v.isTextual() ? v.textValue() : Js.string(v));
    }

    private static ObjectNode obj(JsonNode v, String what) {
        if (v instanceof ObjectNode o) return o;
        throw new ApiError(404, what + " was not found -- it may have been deleted. Refresh to see the latest.");
    }

    /** o[field] = v, the way JavaScript does it: setting undefined keeps the key but JSON drops it. */
    private static void set(ObjectNode o, String field, JsonNode v) {
        if (v == null || v.isMissingNode()) o.remove(field); else o.set(field, v);
    }

    private static ArrayNode arrayField(ObjectNode o, String field) {
        JsonNode a = o.get(field);
        if (a instanceof ArrayNode arr) return arr;
        ArrayNode n = F.arrayNode();
        o.set(field, n); // if (!a.x) a.x = []
        return n;
    }

    // ===================================================================================
    // Who may decide
    // ===================================================================================
    /** hasPermission(key) of the page, worked out from the login token and the saved users / level rules. */
    private static void requirePermission(Tx t, String key, String message) throws java.sql.SQLException {
        AuthUser me = t.me;
        if (me.isAdmin()) return;
        if ("supplier".equals(text(get(me.claims(), "userType")))) throw new ApiError(403, message);
        JsonNode users = t.doc("dtc_dashboard_users");
        JsonNode user = null;
        if (users != null && users.isArray()) for (JsonNode u : users) if (strictEq(get(u, "id"), me.loginId())) { user = u; break; }
        if (user == null) throw new ApiError(403, message);
        if (truthy(get(user, "isAdmin"))) return;
        if ("supplier".equals(text(get(user, "userType")))) throw new ApiError(403, message);
        String level = text(get(user, "level"));
        JsonNode rules = t.doc("dtc_dashboard_level_rules");
        boolean ok;
        if (rules != null && rules.isObject()) {
            ok = truthy(get(get(rules, level), key));
        } else {
            String[] keys = DEFAULT_RULES.get(level);
            ok = keys != null && java.util.Arrays.asList(keys).contains(key);
        }
        if (!ok) throw new ApiError(403, message);
    }

    /** Stage M/N: what the signed-in person may do (Admin > Level Permissions, as the page's hasPermission). */
    public record Perm(String id, boolean admin, boolean supplier, boolean edit, boolean uploadData, boolean approvalRM, boolean approvalPart) {}

    /** The login name a save is recorded under. */
    public static String loginOf(AuthUser me) {
        JsonNode id = me.loginId();
        return id == null || id.isNull() ? "Unknown" : (id.isTextual() ? id.textValue() : Js.string(id));
    }

    /** hasPermission() of the page for every key, from the users and level rules the database holds. */
    public static Perm perm(Db.Session s, AuthUser me) throws java.sql.SQLException {
        String id = loginOf(me);
        JsonNode users = rawDoc(s, me, "dtc_dashboard_users"), rules = rawDoc(s, me, "dtc_dashboard_level_rules");
        JsonNode u = null;
        if (users != null && users.isArray()) for (JsonNode x : users) if (strictEq(get(x, "id"), me.loginId())) { u = x; break; }
        boolean admin = me.isAdmin() || (u != null && truthy(get(u, "isAdmin")));
        if (admin) return new Perm(id, true, false, true, true, true, true);
        boolean supplier = "supplier".equals(text(get(me.claims(), "userType"))) || (u != null && "supplier".equals(text(get(u, "userType"))));
        // SUPPLIER_PERMS of the page: view + edit, no upload, no approvals
        if (supplier) return new Perm(id, false, true, true, false, false, false);
        if (u == null) return new Perm(id, false, false, false, false, false, false);
        String level = text(get(u, "level"));
        java.util.function.Function<String, Boolean> has = (k) -> {
            if (rules != null && rules.isObject()) return truthy(get(get(rules, level), k));
            String[] keys = DEFAULT_RULES.get(level);
            return keys != null && java.util.Arrays.asList(keys).contains(k);
        };
        return new Perm(id, false, false, has.apply("edit"), has.apply("uploadData"), has.apply("approvalRM"), has.apply("approvalPart"));
    }

    private static JsonNode rawDoc(Db.Session s, AuthUser me, String key) throws java.sql.SQLException {
        Db.Row r = s.query("SELECT row_data->>'raw' AS raw FROM app_records WHERE company_id = $1 AND collection = '__doc__' AND record_key = $2 AND deleted_at IS NULL",
                me.companyId(), key).first();
        if (r == null || r.get("raw") == null) return null;
        try { return Json.parse(r.str("raw")); } catch (Exception e) { return null; }
    }

    /** Admin: from the login token, or the user's Admin tick in the saved users. */
    private static boolean isAdmin(Tx t) throws java.sql.SQLException {
        if (t.me.isAdmin()) return true;
        JsonNode users = t.doc("dtc_dashboard_users");
        if (users != null && users.isArray()) for (JsonNode u : users) if (strictEq(get(u, "id"), t.me.loginId())) return truthy(get(u, "isAdmin"));
        return false;
    }

    /**
     * A different person at each level (Amit's choice, 2026-10-17): whoever submitted a request, or
     * approved an earlier level of it, may not approve it. Admin may, after confirming (override).
     * Returns true when an Admin went ahead anyway -- the signature is then marked adminOverride.
     */
    private static boolean differentPerson(Tx t, boolean admin, JsonNode submittedBy, JsonNode submittedByLogin, List<String> signed, boolean override)
            throws java.sql.SQLException {
        boolean own = strictEq(submittedBy, F.textNode(t.by)) || strictEq(submittedByLogin, F.textNode(t.by));
        boolean again = signed.contains(t.by);
        if (!own && !again) return false;
        String why = own ? "You submitted this request" : "You already approved an earlier level of this request";
        if (!admin) throw new ApiError(403, why + ". A different person has to approve each level.", "samePerson");
        if (!override) throw new ApiError(409, why + ". A different person should approve each level.\n\nApprove anyway as Admin?", "confirmOverride");
        return true;
    }

    // ===================================================================================
    // RM Price Approval
    // ===================================================================================
    /**
     * { ids:[approval id...], action:"approve"|"reject", comment, today, expect:{id:level},
     *   certs:{id:{price,cost}}, fullMonth:{id:"Month-yyyy"} }
     * A multi-line request sends every line still waiting; they are decided together.
     */
    public ApiResult rmDecide(AuthUser me, JsonNode b) {
        boolean approve = "approve".equals(text(get(b, "action")));
        if (!approve && !"reject".equals(text(get(b, "action")))) throw new ApiError(400, "action must be approve or reject.");
        JsonNode ids = get(b, "ids");
        if (!(ids instanceof ArrayNode) || ids.size() == 0) throw new ApiError(400, "Which request? ids is missing.");
        String today = text(get(b, "today"));
        if (today.isEmpty()) throw new ApiError(400, "today is missing.");
        JsonNode comment = get(b, "comment");
        return db.tx(s -> {
            RecordsService.lockCompany(s, me);
            Tx t = new Tx(s, me);
            requirePermission(t, "approvalRM", "You do not have Raw Material approval permission.");
            boolean admin = isAdmin(t), override = truthy(get(b, "override"));
            Map<String, Object> out = new LinkedHashMap<>();
            List<Object> decided = new ArrayList<>();
            for (JsonNode idN : ids) {
                String id = text(idN);
                ObjectNode a = obj(t.rec("rmt_price_approvals", id), "This request");
                if (!"Pending".equals(text(get(a, "status")))) {
                    return stale(a, "This request is no longer waiting for approval (now " + text(get(a, "status")) + ").");
                }
                if (get(a, "enabled").isBoolean() && !a.get("enabled").booleanValue()) {
                    throw new ApiError(400, "This request is Disabled. Set it back to Enabled before deciding.");
                }
                double level = truthy(get(a, "currentLevel")) ? Js.toNumber(a.get("currentLevel")) : 1;
                JsonNode exp = get(get(b, "expect"), id);
                if (Js.present(exp) && Js.toNumber(exp) != level) {
                    return stale(a, "Someone else has already decided this request at L" + Js.numberToString(Js.toNumber(exp)) + ".");
                }
                boolean overridden = false;
                if (approve) {
                    List<String> signed = new ArrayList<>();
                    if (get(a, "levelHistory") instanceof ArrayNode lh) for (JsonNode e : lh) if ("Approved".equals(text(get(e, "action")))) signed.add(text(get(e, "by")));
                    overridden = differentPerson(t, admin, get(a, "submittedBy"), get(a, "submittedByLogin"), signed, override);
                }
                if (approve) rmApprove(t, id, a, level, comment, today, b, overridden);
                else rmReject(t, a, level, comment, today);
                t.put("rmt_price_approvals", id, a);
                decided.add(id);
            }
            out.put("decided", decided);
            return ApiResult.ok(t.commit(out));
        });
    }

    private static ApiResult stale(JsonNode a, String msg) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("error", msg + " Refresh to see the latest, then decide again if it is still needed.");
        out.put("stale", true);
        return new ApiResult(409, out);
    }

    private static int levelsFor(JsonNode a) {
        double n = truthy(get(a, "approvalLevels")) ? Js.toNumber(a.get("approvalLevels")) : RM_LEVELS;
        double v = Math.max(1, Math.min(n, RM_LEVELS));
        return Double.isNaN(v) ? RM_LEVELS : (int) v; // Math.max(1, NaN) is NaN in JS; a NaN level count never clears
    }

    private static ObjectNode historyEntry(double level, String action, String by, String date, JsonNode reason) {
        ObjectNode h = F.objectNode();
        h.put("level", level);
        h.put("action", action);
        h.put("by", by);
        h.put("date", date);
        if (reason == null || reason.isMissingNode()) h.put("reason", "");
        else h.set("reason", reason);
        return h;
    }

    private static void numLevel(ObjectNode h, double level) {
        if (level == Math.rint(level) && Math.abs(level) < 1e15) h.put("level", (long) level);
    }

    private static void reviewed(ObjectNode a, String by, String today) {
        a.put("status", "Approved");
        a.put("reviewedBy", by);
        a.put("reviewedDate", today);
    }

    private void rmApprove(Tx t, String id, ObjectNode a, double levelNum, JsonNode comment, String today, JsonNode b, boolean overridden)
            throws java.sql.SQLException {
        JsonNode reason = truthy(comment) ? comment : F.textNode("");
        ObjectNode h = historyEntry(levelNum, "Approved", t.by, today, reason);
        numLevel(h, levelNum);
        if (overridden) h.put("adminOverride", true);
        arrayField(a, "levelHistory").add(h);
        if (levelNum < levelsFor(a) || Double.isNaN(levelNum)) {
            setLevel(a, "currentLevel", levelNum + 1); // advance to the next level, still Pending
            return;
        }
        // ---- final level cleared ----
        if (truthy(get(a, "provisionalFor"))) {
            JsonNode pf = a.get("provisionalFor");
            ObjectNode pTarget = null;
            Object[] tHit = t.find("rmt_price_approvals", "id", get(pf, "approvalId"));
            if (tHit != null) pTarget = (ObjectNode) tHit[1];
            Object[] rHit = t.find("rmt_price_revisions", "id", get(pf, "priceRevisionId"));
            ObjectNode entry = null;
            if (pTarget != null && truthy(get(pTarget, "provisionals")) && pTarget.get("provisionals").isArray()) {
                for (JsonNode q : pTarget.get("provisionals")) if (strictEq(get(q, "seq"), get(pf, "seq"))) { entry = (ObjectNode) q; break; }
                if (entry != null) {
                    entry.put("status", "Approved");
                    entry.put("approvedOn", today);
                    entry.put("approvedBy", t.by);
                }
            }
            if (rHit != null) {
                ObjectNode pRev = (ObjectNode) rHit[1];
                if (entry != null) {
                    set(pRev, "rmPrice", entry.get("rmPriceNow"));
                    set(pRev, "forexRate", entry.get("forexRateNow"));
                    set(pRev, "supersededByProvisional", pf.get("seq"));
                    t.put("rmt_price_revisions", (String) rHit[0], pRev);
                }
                Object[] mHit = t.find("rmt_master_costings", "id", get(pRev, "masterRevId"));
                if (mHit != null) {
                    ObjectNode m = (ObjectNode) mHit[1];
                    JsonNode snap = m.get("approvedSnapshot");
                    if (truthy(snap) && snap instanceof ObjectNode so && strictEq(get(so, "label"), get(pRev, "revisionLabel"))) {
                        set(so, "finalCost", a.get("proposedRate"));
                        t.put("rmt_master_costings", (String) mHit[0], m);
                    }
                }
            }
            if (pTarget != null && tHit != null) t.put("rmt_price_approvals", (String) tHit[0], pTarget);
            reviewed(a, t.by, today);
            return;
        }
        if (truthy(get(a, "sapRmBatch"))) {
            sapSetStatus(t, a, "Approved");
            reviewed(a, t.by, today);
            return;
        }
        if (truthy(get(a, "sapRmFor"))) {
            Object[] hit = t.find("rmt_sap_approved_rm", "id", get(get(a, "sapRmFor"), "id"));
            if (hit != null) {
                ((ObjectNode) hit[1]).put("status", "Approved");
                t.put("rmt_sap_approved_rm", (String) hit[0], (JsonNode) hit[1]);
            }
            reviewed(a, t.by, today);
            return;
        }
        if (truthy(get(a, "refDataChange"))) {
            applyRefDataChange(t, a);
            reviewed(a, t.by, today);
            return;
        }
        if (!truthy(get(a, "costRevisionId"))) {
            // an older monthly sheet's price: straight into Live / Current for that month
            JsonNode all = t.doc("rmt_liverate_values");
            ObjectNode allO = all instanceof ObjectNode o ? o : F.objectNode();
            String rm = text(get(a, "rmCode"));
            if (!truthy(allO.get(rm))) allO.set(rm, F.objectNode());
            String month = text(get(get(b, "fullMonth"), id));
            if (month.isEmpty()) month = text(get(a, "monthLabel"));
            if (allO.get(rm) instanceof ObjectNode mo) set(mo, month, a.get("proposedRate"));
            t.putDoc("rmt_liverate_values", allO);
        }
        reviewed(a, t.by, today);
        if (truthy(get(a, "priceRevisionId"))) {
            Object[] rHit = t.find("rmt_price_revisions", "id", a.get("priceRevisionId"));
            if (rHit != null) {
                ObjectNode pRev = (ObjectNode) rHit[1];
                Object[] mHit = t.find("rmt_master_costings", "id", get(pRev, "masterRevId"));
                if (mHit != null) {
                    ObjectNode snap = F.objectNode();
                    set(snap, "label", pRev.get("revisionLabel"));
                    set(snap, "effectiveDate", pRev.get("effectiveDate"));
                    set(snap, "finalCost", a.get("proposedRate"));
                    ((ObjectNode) mHit[1]).set("approvedSnapshot", snap);
                    t.put("rmt_master_costings", (String) mHit[0], (JsonNode) mHit[1]);
                }
            }
        }
        if (truthy(get(a, "costRevisionId")) && !truthy(get(a, "priceRevisionId"))) {
            Object[] mHit = t.find("rmt_master_costings", "id", a.get("costRevisionId"));
            if (mHit != null && !truthy(get((JsonNode) mHit[1], "approvedSnapshot"))) {
                JsonNode snapLegacy = truthy(get(a, "breakdownSnapshot")) ? a.get("breakdownSnapshot") : F.objectNode();
                JsonNode pm = get(snapLegacy, "pmLines");
                JsonNode pm0 = pm != null && pm.isArray() && pm.size() > 0 ? pm.get(0) : null;
                ObjectNode snap = F.objectNode();
                snap.put("label", "Price Rev.00");
                if (truthy(pm0)) set(snap, "effectiveDate", pm0.get("wefDate")); else snap.putNull("effectiveDate");
                set(snap, "finalCost", a.get("proposedRate"));
                ((ObjectNode) mHit[1]).set("approvedSnapshot", snap);
                t.put("rmt_master_costings", (String) mHit[0], (JsonNode) mHit[1]);
            }
        }
        // the certificate numbers, issued now and kept (worked out by the page from the same rule it displays)
        JsonNode certs = get(get(b, "certs"), id);
        String price = text(get(certs, "price")), cost = text(get(certs, "cost"));
        if (!price.isEmpty() && PRICE_CERT.matcher(price).matches()) a.put("certNo", price);
        if (!cost.isEmpty() && COST_CERT.matcher(cost).matches()) a.put("costCertNo", cost);
    }

    private static void setLevel(ObjectNode o, String field, double v) {
        if (v == Math.rint(v) && Math.abs(v) < 1e15) o.put(field, (long) v); else o.put(field, v);
    }

    private void rmReject(Tx t, ObjectNode a, double levelNum, JsonNode comment, String today) throws java.sql.SQLException {
        JsonNode reason = comment == null || comment.isMissingNode() || comment.isNull() ? F.textNode("") : comment;
        if (truthy(get(a, "sapRmBatch"))) sapSetStatus(t, a, "Reject");
        else if (truthy(get(a, "sapRmFor"))) {
            Object[] hit = t.find("rmt_sap_approved_rm", "id", get(get(a, "sapRmFor"), "id"));
            if (hit != null) {
                ((ObjectNode) hit[1]).put("status", "Reject");
                t.put("rmt_sap_approved_rm", (String) hit[0], (JsonNode) hit[1]);
            }
        }
        ObjectNode h = historyEntry(levelNum, "Rejected", t.by, today, reason);
        numLevel(h, levelNum);
        arrayField(a, "levelHistory").add(h);
        a.put("status", "Rejected");
        a.put("reviewedBy", t.by);
        a.put("reviewedDate", today);
        a.set("reviewReason", reason);
    }

    private static void sapSetStatus(Tx t, ObjectNode a, String st) throws java.sql.SQLException {
        JsonNode ids = get(get(a, "sapRmBatch"), "ids");
        if (ids == null || !ids.isArray()) return;
        for (JsonNode id : ids) {
            Object[] hit = t.find("rmt_sap_approved_rm", "id", id);
            if (hit != null) {
                ((ObjectNode) hit[1]).put("status", st);
                t.put("rmt_sap_approved_rm", (String) hit[0], (JsonNode) hit[1]);
            }
        }
    }

    /** rmtApplyRefDataChange: the approved forex / base material figures go into the live stores. */
    private static void applyRefDataChange(Tx t, ObjectNode a) throws java.sql.SQLException {
        JsonNode items = get(get(a, "refDataChange"), "items");
        if (items == null || !items.isArray() || items.size() == 0) return;
        JsonNode fx = t.doc("rmt_forex_history");
        JsonNode daily = t.doc("rmt_daily_rates");
        if (!(daily instanceof ObjectNode)) {
            ObjectNode d = F.objectNode();
            d.set("materials", F.arrayNode());
            d.set("rows", F.arrayNode());
            daily = d;
        }
        boolean touchedFx = false, touchedMat = false;
        for (JsonNode p : items) {
            if ("fx".equals(text(get(p, "kind")))) {
                JsonNode rows = get(fx, "rows");
                JsonNode row = rows != null && rows.isArray() ? index(rows, get(p, "rowIdx")) : null;
                if (truthy(row) && get(row, "values") instanceof ArrayNode vals) {
                    setIndex(vals, get(p, "monthIdx"), p.get("newValue"));
                    touchedFx = true;
                }
            } else {
                ArrayNode rows = (ArrayNode) (daily.get("rows") instanceof ArrayNode r ? r : ((ObjectNode) daily).putArray("rows"));
                ObjectNode row = null;
                for (JsonNode r : rows) {
                    if ("Market".equals(text(get(r, "type"))) && strictEq(get(r, "date"), get(p, "date"))) { row = (ObjectNode) r; break; }
                }
                if (row == null) {
                    row = F.objectNode();
                    set(row, "date", p.get("date"));
                    row.put("type", "Market");
                    ArrayNode vals = row.putArray("values");
                    JsonNode mats = daily.get("materials");
                    int n = mats != null && mats.isArray() ? mats.size() : 0;
                    for (int i = 0; i < n; i++) vals.addNull();
                    rows.add(row);
                }
                if (row.get("values") instanceof ArrayNode vals) setIndex(vals, get(p, "matIdx"), p.get("newValue"));
                touchedMat = true;
            }
        }
        if (touchedFx) t.putDoc("rmt_forex_history", fx);
        if (touchedMat) t.putDoc("rmt_daily_rates", daily);
    }

    private static JsonNode index(JsonNode arr, JsonNode idx) {
        if (idx == null || !idx.isNumber()) {
            if (idx != null && idx.isTextual()) {
                try { int i = Integer.parseInt(idx.textValue()); return i >= 0 && i < arr.size() ? arr.get(i) : null; }
                catch (NumberFormatException e) { return null; }
            }
            return null;
        }
        double d = idx.doubleValue();
        if (d != Math.rint(d) || d < 0 || d >= arr.size()) return null;
        return arr.get((int) d);
    }

    /** arr[i] = v (JS grows the array with holes, which JSON writes as null). */
    private static void setIndex(ArrayNode arr, JsonNode idx, JsonNode v) {
        double d = idx == null ? Double.NaN : (idx.isNumber() ? idx.doubleValue() : Js.toNumber(idx));
        if (Double.isNaN(d) || d != Math.rint(d) || d < 0 || d > 100000) return;
        int i = (int) d;
        while (arr.size() <= i) arr.addNull();
        arr.set(i, v == null || v.isMissingNode() ? F.nullNode() : v);
    }

    // ===================================================================================
    // RM Code Development (decided on "4. Approved RM List")
    // ===================================================================================
    /** { key, action:"approve"|"reject"|"correction", reason, expectStatus } */
    public ApiResult rmCodeDecide(AuthUser me, JsonNode b) {
        String action = text(get(b, "action"));
        if (!List.of("approve", "reject", "correction").contains(action)) throw new ApiError(400, "action must be approve, reject or correction.");
        String key = text(get(b, "key"));
        if (key.isEmpty()) throw new ApiError(400, "Which RM code? key is missing.");
        return db.tx(s -> {
            RecordsService.lockCompany(s, me);
            Tx t = new Tx(s, me);
            requirePermission(t, "approvalRM", "You do not have Raw Material approval permission.");
            ObjectNode m = obj(t.rec("rmt_material_master", key), "This RM code");
            JsonNode exp = get(b, "expectStatus");
            if (Js.present(exp) && !text(exp).equals(text(get(m, "status")))) {
                return stale(m, "This RM code has already been decided by someone else.");
            }
            if (action.equals("approve")) {
                m.put("status", "Approved");
                m.put("correctionReason", "");
                m.put("reviewOutcome", "");
            } else {
                JsonNode reason = get(b, "reason");
                m.put("status", "CorrectionRequired");
                m.put("reviewOutcome", action.equals("reject") ? "Rejected" : "CorrectionRequired");
                if (Js.present(reason) && !reason.isNull()) m.set("correctionReason", reason); else m.put("correctionReason", "");
                m.put("_editing", false);
            }
            t.put("rmt_material_master", key, m);
            return ApiResult.ok(t.commit(new LinkedHashMap<>()));
        });
    }

    // ===================================================================================
    // Part Price Approval
    // ===================================================================================
    /** { register:"shouldcost"|"project"|"rfq", id, ok, comment, expectLevel } */
    public ApiResult partDecide(AuthUser me, JsonNode b) {
        String[] reg = PART_REGS.get(text(get(b, "register")));
        if (reg == null) throw new ApiError(400, "register must be shouldcost, rfq or project.");
        String id = text(get(b, "id"));
        if (id.isEmpty()) throw new ApiError(400, "Which submission? id is missing.");
        boolean ok = truthy(get(b, "ok"));
        String cmt = Js.trim(text(get(b, "comment")));
        return db.tx(s -> {
            RecordsService.lockCompany(s, me);
            Tx t = new Tx(s, me);
            requirePermission(t, "approvalPart", "You do not have Part Costing approval permission.");
            List<Object[]> register = t.list(reg[1]);
            Object[] recHit = null;
            for (Object[] kv : register) if (strictEq(get((JsonNode) kv[1], "id"), F.textNode(id))) { recHit = kv; break; }
            ObjectNode rec = obj(recHit == null ? null : (JsonNode) recHit[1], "This submission");
            if (get(rec, "enabled").isBoolean() && !rec.get("enabled").booleanValue()) {
                throw new ApiError(400, "This submission is Disabled. Set it back to Enabled before approving.");
            }
            if (!"Pending".equals(text(get(rec, "status")))) {
                return stale(rec, "This submission is no longer waiting for approval (now " + text(get(rec, "status")) + ").");
            }
            double level = truthy(get(rec, "level")) ? Js.toNumber(rec.get("level")) : 0;
            JsonNode exp = get(b, "expectLevel");
            if (Js.present(exp) && Js.toNumber(exp) != level) {
                return stale(rec, "Someone else has already decided this submission at L" + Js.numberToString(level) + ".");
            }
            double lvl = level + 1;
            boolean overridden = false;
            if (ok) {
                List<String> signed = new ArrayList<>();
                if (get(rec, "history") instanceof ArrayNode hh) for (JsonNode e : hh) if (truthy(get(e, "ok"))) signed.add(text(get(e, "by")));
                overridden = differentPerson(t, isAdmin(t), get(rec, "submittedBy"), get(rec, "submittedByLogin"), signed, truthy(get(b, "override")));
            }
            if (!ok && cmt.isEmpty()) {
                throw new ApiError(400, "A rejection needs a remark. Write the reason in the Comment box for L" + Js.numberToString(lvl) + " first.");
            }
            Instant now = Instant.now();
            if (ok) {
                setLevel(rec, "level", level + 1);
                if (level + 1 >= PART_LEVELS) {
                    rec.put("status", "Approved");
                    rec.put("approvedOn", Json.iso(now));
                }
            } else {
                rec.put("status", "Rejected");
            }
            arrayField(rec, "history").add(partHistory(lvl, now, t.by, ok, cmt, overridden));
            List<Object[]> group = new ArrayList<>();
            if (truthy(get(rec, "batchId"))) {
                for (Object[] kv : register) {
                    JsonNode x = (JsonNode) kv[1];
                    if (strictEq(get(x, "batchId"), rec.get("batchId")) && !strictEq(get(x, "id"), rec.get("id"))) group.add(kv);
                }
            }
            for (Object[] kv : group) {
                ObjectNode x = (ObjectNode) kv[1];
                set(x, "level", rec.get("level"));
                set(x, "status", rec.get("status"));
                if (truthy(get(rec, "approvedOn"))) x.set("approvedOn", rec.get("approvedOn"));
                arrayField(x, "history").add(partHistory(lvl, now, t.by, ok, cmt, overridden));
            }
            // the outcome goes back onto each revision, so the sheet chip agrees
            List<Object[]> rows = t.list(reg[0]);
            List<Object[]> all = new ArrayList<>();
            all.add(recHit);
            all.addAll(group);
            for (Object[] kv : all) {
                ObjectNode x = (ObjectNode) kv[1];
                JsonNode ri = get(x, "rowIndex");
                Object[] rowHit = null;
                if (ri != null && ri.isNumber() && ri.doubleValue() == Math.rint(ri.doubleValue()) && ri.doubleValue() >= 0 && ri.doubleValue() < rows.size()) {
                    rowHit = rows.get((int) ri.doubleValue());
                }
                if (rowHit != null && rowHit[1] instanceof ObjectNode r) {
                    ObjectNode m = revMeta(r, text(get(x, "kind")), get(x, "ri"), t.by, now);
                    String st = text(get(x, "status"));
                    m.put("status", st.equals("Approved") ? "Approved" : st.equals("Rejected") ? "Rejected" : "Pending Approval");
                    if (st.equals("Approved")) {
                        JsonNode fc = x.get("finalCost");
                        if (fc != null && !fc.isNull()) r.put("lastPrice", toFixed2(Js.toNumber(fc)));
                        r.put("lastPriceDate", Json.iso(now).substring(0, 10));
                        if (truthy(get(x, "effectiveDate"))) r.set("lastEffDate", x.get("effectiveDate"));
                        m.put("lastApprDate", enIn(now));
                    }
                    t.put(reg[0], (String) rowHit[0], r);
                }
            }
            if ("Approved".equals(text(get(rec, "status")))) partCertNo(t, rec, group, now);
            t.put(reg[1], (String) recHit[0], rec);
            for (Object[] kv : group) t.put(reg[1], (String) kv[0], (JsonNode) kv[1]);
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("certNo", text(get(rec, "certNo")));
            return ApiResult.ok(t.commit(out));
        });
    }

    private static ObjectNode partHistory(double lvl, Instant now, String by, boolean ok, String cmt, boolean overridden) {
        ObjectNode h = F.objectNode();
        setLevel(h, "level", lvl);
        h.put("on", Json.iso(now));
        h.put("by", by);
        h.put("ok", ok);
        h.put("comment", cmt);
        if (overridden) h.put("adminOverride", true);
        return h;
    }

    /** scRevMeta(r, kind, ri): the revision's own status block, made when missing. */
    private static ObjectNode revMeta(ObjectNode r, String kind, JsonNode riN, String by, Instant now) {
        String key = kind.equals("cost") ? "costRevs" : "priceRevs";
        if (!truthy(get(r, "revMeta")) || !(r.get("revMeta") instanceof ObjectNode)) r.set("revMeta", F.objectNode());
        ObjectNode rm = (ObjectNode) r.get("revMeta");
        if (!truthy(get(rm, key)) || !(rm.get(key) instanceof ArrayNode)) rm.set(key, F.arrayNode());
        ArrayNode arr = (ArrayNode) rm.get(key);
        double d = riN != null && riN.isNumber() ? riN.doubleValue() : Js.toNumber(riN);
        int ri = Double.isNaN(d) || d < 0 || d != Math.rint(d) ? 0 : (int) d;
        while (arr.size() <= ri) arr.addNull();
        if (!truthy(arr.get(ri))) {
            ObjectNode m = F.objectNode();
            m.put("ref1", ""); m.put("ref2", ""); m.put("freq", "3 Months"); m.put("freqDays", "90");
            m.put("effDate", ""); m.put("lastApprDate", "");
            m.put("createdBy", by); m.put("createdOn", enIn(now)); m.put("status", ""); m.put("group", "1");
            m.put("ref1_set", false); m.put("ref2_set", false); m.put("freq_set", false); m.put("group_set", false); m.put("effDate_set", false);
            arr.set(ri, m);
        }
        return (ObjectNode) arr.get(ri);
    }

    /**
     * PART_<part code, or GROUP>_<yyyy><nnnnn>, issued on final approval and kept. One running
     * number across the Should / Running, RFQ and Project registers, so no two certificates share one.
     */
    private static void partCertNo(Tx t, ObjectNode rec, List<Object[]> group, Instant now) throws java.sql.SQLException {
        if (truthy(get(rec, "certNo"))) return;
        for (Object[] kv : group) {
            JsonNode x = (JsonNode) kv[1];
            if (truthy(get(x, "certNo"))) {
                for (Object[] g : group) { ((ObjectNode) g[1]).set("certNo", x.get("certNo")); set((ObjectNode) g[1], "certSeq", x.get("certSeq")); }
                rec.set("certNo", x.get("certNo"));
                set(rec, "certSeq", x.get("certSeq"));
                return;
            }
        }
        double seq = 0;
        for (String[] reg : PART_REGS.values()) {
            for (Object[] kv : t.list(reg[1])) {
                JsonNode cs = get((JsonNode) kv[1], "certSeq");
                if (truthy(cs)) seq = Math.max(seq, Js.toNumber(cs));
            }
        }
        long next = (long) seq + 1;
        int yr = LocalDate.ofInstant(Instant.parse(text(get(rec, "approvedOn")).isEmpty() ? Json.iso(now) : text(rec.get("approvedOn"))),
                ZoneId.systemDefault()).getYear();
        String who = truthy(get(rec, "batchId")) ? "GROUP" : (truthy(get(rec, "partCode")) ? text(rec.get("partCode")) : "PART");
        String no = "PART_" + who + "_" + yr + String.valueOf(100000 + next).substring(1);
        rec.put("certSeq", next);
        rec.put("certNo", no);
        for (Object[] kv : group) { ((ObjectNode) kv[1]).put("certNo", no); ((ObjectNode) kv[1]).put("certSeq", next); }
    }

    // ===================================================================================
    // Plain saves may not change an approval's status (Stage L)
    // ===================================================================================
    /** Approval lists whose status, level and signatures only Approve / Reject (or Admin) may change. */
    public static final java.util.Set<String> GUARDED = java.util.Set.of("rmt_price_approvals", "pct_part_approvals", "pct_rfq_approvals", "pct_project_approvals");
    private static final String[] RM_FLOW = {"status", "currentLevel", "levelHistory", "reviewedBy", "reviewedDate", "reviewReason"};
    private static final String[] PART_FLOW = {"status", "level", "history", "approvedOn"};
    private static final String[] RM_NUMBERS = {"certNo", "costCertNo"};
    private static final String[] PART_NUMBERS = {"certNo", "certSeq"};

    /** A request as it is first submitted: Pending at the first level, nothing signed, no number. */
    private static boolean fresh(boolean rm, JsonNode d) {
        if (!(d instanceof ObjectNode o) || !"Pending".equals(text(o.get("status")))) return false;
        JsonNode lv = o.get(rm ? "currentLevel" : "level");
        if (Js.present(lv) && !lv.isNull() && Js.toNumber(lv) != (rm ? 1 : 0)) return false;
        JsonNode h = o.get(rm ? "levelHistory" : "history");
        if (h != null && h.isArray() && h.size() > 0) return false;
        for (String f : rm ? RM_NUMBERS : PART_NUMBERS) if (truthy(o.get(f))) return false;
        return true;
    }

    /**
     * Why a plain save (not by an Admin) of one approval record must be refused, or null when it may go:
     * a new request starts as Pending at the first level; an existing one keeps its status, level and
     * signatures (only Approve / Reject changes them; a Rejected one may be submitted again from the
     * first level). A certificate number, once kept, never changes -- an approved request that has none
     * yet may get the number it already shows (requests approved before Stage L).
     */
    public static String guardViolation(String coll, JsonNode old, JsonNode data) {
        return guardViolation(coll, old, data, false);
    }

    /** True when this save submits a request: a new one (or a Rejected one again), Pending at the first level. */
    public static boolean isSubmission(String coll, JsonNode old, JsonNode data) {
        if (!GUARDED.contains(coll)) return false;
        boolean rm = coll.equals("rmt_price_approvals");
        return fresh(rm, data) && (old == null || "Rejected".equals(text(old.get("status"))));
    }

    /**
     * viaSubmit: the save comes through POST /api/workflow/submit (Stage M2). A plain save may no longer
     * submit a request -- requests are submitted only through the server, which stamps who and when.
     */
    public static String guardViolation(String coll, JsonNode old, JsonNode data, boolean viaSubmit) {
        if (!GUARDED.contains(coll)) return null;
        boolean rm = coll.equals("rmt_price_approvals");
        if (isSubmission(coll, old, data) && !viaSubmit) return "Requests are submitted with the Submit / Send for Approval buttons (through the server).";
        if (old == null) return fresh(rm, data) ? null : "A new approval request has to start as Pending at the first level.";
        boolean same = true;
        for (String f : rm ? RM_FLOW : PART_FLOW) {
            JsonNode a = old.get(f), c = data == null ? null : data.get(f);
            if (a == null ? c != null : !a.equals(c)) { same = false; break; }
        }
        if (!same) {
            if ("Rejected".equals(text(old.get("status"))) && fresh(rm, data)) return null;
            return "An approval's status, level and signatures change only through Approve / Reject.";
        }
        for (String f : rm ? RM_NUMBERS : PART_NUMBERS) {
            JsonNode a = old.get(f), c = data == null ? null : data.get(f);
            if (a == null ? c == null : a.equals(c)) continue;
            if (a == null && "Approved".equals(text(old.get("status")))) continue; // keeping the number it already shows
            return "A certificate number, once issued, cannot be changed.";
        }
        return null;
    }

    /** Number(x).toFixed(2) */
    static String toFixed2(double x) {
        if (Double.isNaN(x)) return "NaN";
        if (Double.isInfinite(x) || Math.abs(x) >= 1e21) return Js.numberToString(x);
        BigDecimal bd = new BigDecimal(x).setScale(2, RoundingMode.HALF_UP);
        String s = bd.toPlainString();
        if (x < 0 && bd.signum() == 0) s = "-" + s;
        return s;
    }

    /** new Date().toLocaleDateString('en-IN') -- d/m/yyyy, this computer's time zone. */
    static String enIn(Instant now) {
        LocalDate d = LocalDate.ofInstant(now, ZoneId.systemDefault());
        return d.getDayOfMonth() + "/" + d.getMonthValue() + "/" + d.getYear();
    }

    @SuppressWarnings("unused")
    private static final ZoneOffset UTC = ZoneOffset.UTC;
}
