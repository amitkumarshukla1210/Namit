package com.dtc.core.costing;

import com.dtc.core.ApiError;
import com.dtc.core.ApiResult;
import com.dtc.core.AuthUser;
import com.dtc.core.Db;
import com.dtc.core.Js;
import com.dtc.core.Json;
import com.dtc.core.RecordsService;
import com.dtc.core.WorkflowService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.time.temporal.TemporalAdjusters;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;
import java.util.regex.Pattern;

import static com.dtc.core.costing.JsV.UNDEF;
import static com.dtc.core.costing.JsV.get;
import static com.dtc.core.costing.JsV.nullish;
import static com.dtc.core.costing.JsV.num;
import static com.dtc.core.costing.JsV.strictEq;
import static com.dtc.core.costing.JsV.truthy;
import static com.dtc.core.costing.RmImpactEngine.toNum;

/**
 * Stage M3 -- "Check Data Changes" is decided on the server (2026-10-17).
 *
 *   POST /api/workflow/provisionals  { today: "yyyy-mm-dd", certs: { approvalId: certNo } }
 *     -> { ok, issued: [{ rmCode, label, seq, from, to }], changes }
 *
 * The page used to scan every approved RM price itself (rmtScanAndIssueProvisionals): re-cost it on
 * today's Reference Data and, where the final landed cost has moved, raise a provisional certificate
 * for 4-level approval. The server now does that scan -- the same rules, the same costing engine the
 * page already used (RmSheetEngine) -- on the database's copy, under the company lock, so two people
 * pressing the button at once never raise the same provisional twice, and nobody can raise one the
 * data does not call for. Nothing is saved unless it all is.
 *
 * "today" is the page's own date (it can be set back for testing: Admin > simulated today); "certs"
 * carries the certificate number the page shows for an approved request that has none kept yet
 * (requests approved before Stage L) -- the provisional quotes it.
 */
public final class ProvisionalScan {
    private static final JsonNodeFactory F = JsonNodeFactory.instance;
    private static final Pattern DAY = Pattern.compile("^\\d{4}-\\d{2}-\\d{2}$");
    private static final int PRICE_LEVELS = 4; // RMT_PRICE_APPROVAL_LEVELS.length
    private final Db db;

    public ProvisionalScan(Db db) {
        this.db = db;
    }

    private static final class Fail extends RuntimeException {
        Fail(String m) { super(m, null, false, false); }
    }

    public ApiResult scan(AuthUser me, JsonNode b) {
        String today = text(b == null ? null : b.get("today"));
        if (!DAY.matcher(today).matches()) throw new ApiError(400, "today must be a date (yyyy-mm-dd).");
        try { LocalDate.parse(today); } catch (DateTimeParseException e) { throw new ApiError(400, "today must be a date (yyyy-mm-dd)."); }
        JsonNode certs = b.get("certs");
        String by = WorkflowService.loginOf(me);
        return db.tx(s -> {
            RecordsService.lockCompany(s, me);
            WorkflowService.Perm perm = WorkflowService.perm(s, me);
            if (!perm.edit()) throw new ApiError(403, "You do not have Edit permission -- nothing was checked.", "permission");
            List<String> apKeys = new ArrayList<>();
            ArrayNode approvals = list(s, me, "rmt_price_approvals", apKeys);
            ArrayNode priceRevs = list(s, me, "rmt_price_revisions", null);
            ArrayNode masters = list(s, me, "rmt_master_costings", null);
            ArrayNode materials = list(s, me, "rmt_material_master", null);
            // the page's costing calls carry only the RM sheet's Reference Data (RMT_SHEET_KEYS)
            Map<String, JsonNode> lists = new HashMap<>();
            for (String k : RefData.KEYS) lists.put(k, null);
            for (String k : List.of("rmt_daily_rates", "rmt_material_rate_history", "rmt_forex_history")) lists.put(k, doc(s, me, k));
            RmSheetEngine.Ref ref = new RmSheetEngine.Ref(new RefData(lists));

            List<ObjectNode> changedParents = new ArrayList<>();
            List<ObjectNode> made = new ArrayList<>();
            ArrayNode issued = F.arrayNode();
            try {
                for (JsonNode an : approvals) {
                    if (!(an instanceof ObjectNode a)) continue;
                    if (!strictEq(get(a, "status"), "Approved") || !truthy(get(a, "priceRevisionId"))) continue;
                    // a provisional for this certificate already waiting: never a second one on top
                    boolean open = false;
                    for (JsonNode x : approvals) {
                        JsonNode pf = x == null ? null : x.get("provisionalFor");
                        if (pf != null && truthy(JsV.of(pf)) && strictEq(get(pf, "approvalId"), get(a, "id")) && strictEq(get(x, "status"), "Pending")) { open = true; break; }
                    }
                    if (open) continue;
                    JsonNode pr = find(priceRevs, "id", get(a, "priceRevisionId"));
                    if (pr == null) continue;
                    JsonNode rev = find(masters, "id", get(pr, "masterRevId"));
                    if (rev == null) continue;
                    if (!referenceDerived(rev)) continue;
                    Object[] now = ratesNow(rev, pr, ref);
                    Object[] base = baseline(a, pr);
                    boolean headline = differs(now[0], base[0]) || differs(now[1], base[1]);

                    JsonNode snap = truthy(get(a, "breakdownSnapshot")) ? a.get("breakdownSnapshot") : F.objectNode();
                    ObjectNode probe = (ObjectNode) rev.deepCopy();
                    for (String k : List.of("rmLines", "processLines", "otherLines", "landedLines", "pmLines", "importGroups")) {
                        if (truthy(get(snap, k))) probe.set(k, snap.get(k).deepCopy());
                    }
                    if (!nullish(get(snap, "unitFactor"))) probe.set("unitFactor", snap.get("unitFactor").deepCopy());
                    if (truthy(get(snap, "currency"))) probe.set("currency", snap.get("currency").deepCopy());
                    if (!nullish(get(snap, "discPremKind"))) probe.set("discPremKind", snap.get("discPremKind").deepCopy());
                    if (!nullish(get(snap, "discPremValue"))) probe.set("discPremValue", snap.get("discPremValue").deepCopy());
                    JsonNode groups = probe.get("importGroups");
                    if (groups != null && truthy(JsV.of(groups)) && groups.isArray() && groups.size() > 0) {
                        for (JsonNode g : groups) refreshGroup(g, ref);
                        JsonNode rl = probe.get("rmLines"), pl = probe.get("pmLines");
                        if (rl != null && rl.isArray()) for (JsonNode l : rl) {
                            JsonNode pmL = null;
                            if (pl != null && pl.isArray()) for (JsonNode p : pl) { if (toNum(get(p, "lineNo")) == toNum(get(l, "lineNo"))) { pmL = p; break; } }
                            if (pmL == null) continue;
                            Double priceL = RmImpactEngine.computeRange(RmSheetEngine.rmSeries(get(pmL, "material"), ref), get(pmL, "startDate"), get(pmL, "endDate"));
                            if (priceL != null) ((ObjectNode) l).put("rate", (double) priceL);
                        }
                    } else {
                        JsonNode rl = probe.get("rmLines");
                        JsonNode first = rl != null && rl.isArray() && rl.size() > 0 ? rl.get(0) : null;
                        if (first != null && truthy(JsV.of(first)) && !nullish(now[0])) ((ObjectNode) first).set("rate", jsonOf(now[0]));
                    }
                    ObjectNode recalc = computeSheet(probe, ref, today);

                    JsonNode provs = a.get("provisionals");
                    boolean hasProvs = provs != null && provs.isArray() && provs.size() > 0;
                    Object prior = hasProvs ? get(provs.get(provs.size() - 1), "finalCostNow") : get(a, "proposedRate");
                    boolean costDrifted = recalc != null && differs(restored(recalc.get("finalCost")), prior);
                    if (!costDrifted && !(recalc == null && headline)) continue;

                    if (!truthy(get(a, "provisionals"))) a.putArray("provisionals");
                    ArrayNode plist = (ArrayNode) a.get("provisionals");
                    int seq = plist.size() + 1;
                    ObjectNode prov = F.objectNode();
                    prov.put("seq", seq);
                    prov.put("detectedOn", today);
                    ObjectNode win = prov.putObject("window");
                    copy(win, "startDate", pr); copy(win, "endDate", pr);
                    copyAs(prov, "rmPriceOriginal", pr, "rmPrice");
                    copyAs(prov, "forexRateOriginal", pr, "forexRate");
                    copyAs(prov, "finalCostOriginal", a, "proposedRate");
                    putVal(prov, "rmPriceNow", now[0]);
                    putVal(prov, "forexRateNow", now[1]);
                    if (recalc != null) putVal(prov, "finalCostNow", restored(recalc.get("finalCost"))); else prov.putNull("finalCostNow");
                    prov.put("status", "Pending");
                    plist.add(prov);
                    if (!changedParents.contains(a)) changedParents.add(a);

                    JsonNode mat = find(materials, "rmCode", get(a, "rmCode"));
                    String certNo = certNumber(a, pr, certs);
                    ObjectNode n = F.objectNode();
                    n.put("id", uid());
                    n.putNull("sheetId"); n.putNull("priceRevisionId"); n.putNull("costRevisionId");
                    ObjectNode pf = n.putObject("provisionalFor");
                    copyAs(pf, "approvalId", a, "id");
                    copyAs(pf, "priceRevisionId", pr, "id");
                    pf.put("seq", seq);
                    pf.put("certNo", certNo);
                    n.put("approvalLevels", PRICE_LEVELS);
                    n.put("sheetName", certNo + "_P" + (seq < 10 ? "0" : "") + seq + " — revised landed cost");
                    copy(n, "rmCode", a);
                    if (mat != null) copyAs(n, "materialName", mat, "rmNameDesign"); else n.put("materialName", "");
                    n.put("monthLabel", "");
                    if (prov.has("finalCostNow")) n.set("proposedRate", prov.get("finalCostNow").deepCopy());
                    if (prov.has("finalCostOriginal")) n.set("priorApprovedRate", prov.get("finalCostOriginal").deepCopy());
                    if (recalc != null) n.set("breakdownSnapshot", snapshot(recalc, probe)); else n.putNull("breakdownSnapshot");
                    if (mat != null) { Object u = get(mat, "unit"); putVal(n, "unit", truthy(u) ? u : ""); } else n.put("unit", "");
                    n.put("submittedBy", by);
                    n.put("submittedByLogin", by);
                    n.put("submittedDate", today);
                    n.put("status", "Pending");
                    n.put("currentLevel", 1);
                    n.putArray("levelHistory");
                    n.put("priorRejectionReason", ""); n.putNull("priorRejectionLevel");
                    n.put("reviewedBy", ""); n.put("reviewedDate", ""); n.put("reviewReason", "");
                    made.add(n);
                    ObjectNode is = issued.addObject();
                    copy(is, "rmCode", a);
                    copyAs(is, "label", pr, "revisionLabel");
                    is.put("seq", seq);
                    if (prov.has("finalCostOriginal")) is.set("from", prov.get("finalCostOriginal")); else is.putNull("from");
                    is.set("to", prov.get("finalCostNow"));
                }
            } catch (RuntimeException e) {
                if (e instanceof ApiError) throw e;
                throw new ApiError(422, "The reference data could not be checked -- an approved costing cannot be worked out from this data. Nothing was raised.");
            }

            // ---- save: the parents (their provisional noted) and the new requests, after the rest of the list
            List<Object> changes = new ArrayList<>();
            if (!made.isEmpty()) {
                for (ObjectNode a : changedParents) changes.add(save(s, me, by, text(a.get("id")), a, null));
                Db.Row mx = s.query("SELECT COALESCE(MAX(sort_order), 0)::float8 AS m FROM app_records WHERE company_id = $1 AND collection = 'rmt_price_approvals'", me.companyId()).first();
                long pos = (long) ((Number) mx.get("m")).doubleValue();
                for (ObjectNode n : made) changes.add(save(s, me, by, text(n.get("id")), n, ++pos));
            }
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("ok", true);
            out.put("issued", issued);
            out.put("changes", changes);
            return ApiResult.ok(out);
        });
    }

    private static Map<String, Object> save(Db.Session s, AuthUser me, String by, String key, ObjectNode data, Long pos) throws java.sql.SQLException {
        String t = Js.stringify(data);
        Db.Row r = pos == null
                ? s.query("INSERT INTO app_records (company_id, collection, record_key, row_data, updated_by)\n"
                        + "           VALUES ($1, 'rmt_price_approvals', $2, $3, $4)\n"
                        + "           ON CONFLICT (company_id, collection, record_key) DO UPDATE SET\n"
                        + "             row_data = EXCLUDED.row_data, deleted_at = NULL, updated_by = EXCLUDED.updated_by\n"
                        + "           RETURNING version::int AS version", me.companyId(), key, t, by).first()
                : s.query("INSERT INTO app_records (company_id, collection, record_key, row_data, updated_by, sort_order)\n"
                        + "           VALUES ($1, 'rmt_price_approvals', $2, $3, $4, $5)\n"
                        + "           ON CONFLICT (company_id, collection, record_key) DO UPDATE SET\n"
                        + "             row_data = EXCLUDED.row_data, deleted_at = NULL, updated_by = EXCLUDED.updated_by, sort_order = EXCLUDED.sort_order\n"
                        + "           RETURNING version::int AS version", me.companyId(), key, t, by, pos).first();
        Map<String, Object> c = new LinkedHashMap<>();
        c.put("collection", "rmt_price_approvals");
        c.put("key", key);
        c.put("data", new Db.PgJson("json", t));
        c.put("version", ((Number) r.get("version")).intValue());
        return c;
    }

    // ---------------------------------------------------------------- the database's copy
    private static ArrayNode list(Db.Session s, AuthUser me, String coll, List<String> keys) throws java.sql.SQLException {
        ArrayNode out = F.arrayNode();
        for (Db.Row r : s.query("SELECT record_key, row_data::text AS d FROM app_records WHERE company_id = $1 AND collection = $2 AND deleted_at IS NULL\n"
                + "       ORDER BY sort_order NULLS LAST, record_key", me.companyId(), coll).rows()) {
            JsonNode d;
            try { d = Json.parse(r.str("d")); } catch (Exception e) { d = F.nullNode(); }
            out.add(d);
            if (keys != null) keys.add(r.str("record_key"));
        }
        return out;
    }

    private static JsonNode doc(Db.Session s, AuthUser me, String key) throws java.sql.SQLException {
        Db.Row r = s.query("SELECT row_data->>'raw' AS raw FROM app_records WHERE company_id = $1 AND collection = '__doc__' AND record_key = $2 AND deleted_at IS NULL",
                me.companyId(), key).first();
        if (r == null || r.get("raw") == null) return null;
        try { return Json.parse(r.str("raw")); } catch (Exception e) { return null; }
    }

    // ---------------------------------------------------------------- the page's helpers
    /** list.find(x => x[field] === value) */
    private static JsonNode find(ArrayNode list, String field, Object value) {
        for (JsonNode x : list) {
            if (x == null || x.isNull()) throw new Fail("null in a list");
            if (strictEq(get(x, field), value)) return x;
        }
        return null;
    }

    /** rmtRevIsReferenceDerived(rev) */
    private static boolean referenceDerived(JsonNode rev) {
        if (pmDriven(rev.get("rmLines"))) return true;
        JsonNode g = rev.get("importGroups");
        if (g != null && g.isArray()) for (JsonNode x : g) if (pmDriven(x == null ? null : x.get("rmLines"))) return true;
        return false;
    }

    private static boolean pmDriven(JsonNode lines) {
        if (lines == null || !lines.isArray()) return false;
        for (JsonNode l : lines) if (!strictEq(get(l, "pricingMode"), "direct")) return true;
        return false;
    }

    /** rmtRatesNow(rev, priceRev): [rmPrice, forexRate] */
    private static Object[] ratesNow(JsonNode rev, JsonNode pr, RmSheetEngine.Ref ref) {
        JsonNode groups = rev.get("importGroups");
        if (groups != null && groups.isArray() && groups.size() > 0) {
            JsonNode g0 = groups.get(0);
            JsonNode gpms = g0 == null ? null : g0.get("pmLines");
            JsonNode gpm = gpms != null && truthy(JsV.of(gpms)) && gpms.isArray() && gpms.size() > 0 && truthy(JsV.of(gpms.get(0))) ? gpms.get(0) : null;
            Object gMaterial = gpm != null ? get(gpm, "material") : null;
            Object rm = truthy(gMaterial) ? range(RmSheetEngine.rmSeries(gMaterial, ref), pr) : null;
            Object ccy = get(g0, "currency");
            Object fx = range(RmImpactEngine.fxSeries(truthy(ccy) ? ccy : "INR", ref.d), pr);
            return new Object[]{rm, fx};
        }
        JsonNode pms = rev.get("pmLines");
        JsonNode pm = pms != null && pms.isArray() && pms.size() > 0 && truthy(JsV.of(pms.get(0))) ? pms.get(0) : null;
        Object material = truthy(get(pr, "material")) ? get(pr, "material") : (pm != null ? get(pm, "material") : null);
        if (pm != null) {
            JsonNode rl = rev.get("rmLines");
            JsonNode rlNow = null;
            if (rl != null && truthy(JsV.of(rl))) for (JsonNode l : rl) if (toNum(get(l, "lineNo")) == toNum(get(pm, "lineNo"))) { rlNow = l; break; }
            if (rlNow != null && strictEq(get(rlNow, "pricingMode"), "direct")) return new Object[]{RmImpactEngine.lineRate(rlNow), null};
        }
        Object rm = truthy(material) ? range(RmSheetEngine.rmSeries(material, ref), pr) : null;
        return new Object[]{rm, null};
    }

    private static Object range(List<Object[]> series, JsonNode pr) {
        Double v = RmImpactEngine.computeRange(series, get(pr, "startDate"), get(pr, "endDate"));
        return v; // null when none
    }

    /** rmtProvisionalBaseline(approval, priceRev) */
    private static Object[] baseline(JsonNode a, JsonNode pr) {
        JsonNode list = a.get("provisionals");
        if (list != null && list.isArray() && list.size() > 0) {
            JsonNode last = list.get(list.size() - 1);
            return new Object[]{get(last, "rmPriceNow"), get(last, "forexRateNow")};
        }
        return new Object[]{get(pr, "rmPrice"), get(pr, "forexRate")};
    }

    /** rmtNumDiffers(a, b) */
    private static boolean differs(Object a, Object b) {
        if (nullish(a) && nullish(b)) return false;
        if (nullish(a) || nullish(b)) return true;
        return Math.abs(num(a) - num(b)) > 0.00005;
    }

    /** refreshGroupRmLineRatesFromPriceMaster(g): the rate pull, applied to the group's own lines */
    private static void refreshGroup(JsonNode g, RmSheetEngine.Ref ref) {
        if (!(g instanceof ObjectNode go)) throw new Fail("group is not an object");
        ObjectNode container = F.objectNode();
        if (go.has("rmLines")) container.set("rmLines", go.get("rmLines").deepCopy());
        if (go.has("pmLines")) container.set("pmLines", go.get("pmLines").deepCopy());
        ArrayNode changes = RmSheetEngine.refreshRates(container, true, ref);
        applyRateChanges(go, changes);
    }

    /** rmtApplyRateChanges(container, changes) with the page's restore of the server's answer */
    private static void applyRateChanges(ObjectNode container, ArrayNode changes) {
        for (JsonNode c : changes) {
            JsonNode rl = container.get("rmLines");
            JsonNode l = rl == null ? null : rl.get(c.get("li").asInt());
            if (!(l instanceof ObjectNode lo)) throw new Fail("RM line missing");
            setRestored(lo, "materialCode", c.get("materialCode"));
            setRestored(lo, "unit", c.get("unit"));
            if (c.has("rate")) setRestored(lo, "rate", c.get("rate"));
        }
    }

    /** o[k] = rmtSheetRestore(v): an unset value drops the key (as JSON.stringify does), NaN is null */
    private static void setRestored(ObjectNode o, String k, JsonNode v) {
        Object r = restored(v);
        if (r == UNDEF) o.remove(k); else o.set(k, jsonOf(r));
    }

    /** rmtSheetRestore(v) of one value: UNDEF, null, Double (NaN kept), String, Boolean or a node */
    private static Object restored(JsonNode v) {
        if (v == null || v.isMissingNode()) return UNDEF;
        if (v.isObject() && v.size() == 1) {
            if (v.has("__n") && v.get("__n").isTextual()) return Js.stringToNumber(v.get("__n").textValue());
            if (v.has("__u") && v.get("__u").isNumber() && v.get("__u").asInt() == 1) return UNDEF;
        }
        if (v.isObject() || v.isArray()) return restoreTree(v);
        return JsV.of(v);
    }

    /** the stored (JSON.stringify) form of a restored tree */
    private static JsonNode restoreTree(JsonNode v) {
        if (v.isArray()) {
            ArrayNode out = F.arrayNode();
            for (JsonNode x : v) { Object r = restored(x); out.add(r == UNDEF ? F.nullNode() : jsonOf(r)); }
            return out;
        }
        if (v.isObject()) {
            if (v.size() == 1 && (v.has("__n") || v.has("__u"))) { Object r = restored(v); return r == UNDEF ? F.nullNode() : jsonOf(r); }
            ObjectNode out = F.objectNode();
            v.fields().forEachRemaining(e -> { Object r = restored(e.getValue()); if (r != UNDEF) out.set(e.getKey(), jsonOf(r)); });
            return out;
        }
        return v.deepCopy();
    }

    /** a value as JSON.stringify writes it (NaN / Infinity are null) */
    private static JsonNode jsonOf(Object v) {
        if (v == null || v == UNDEF) return F.nullNode();
        if (v instanceof Double d) return Double.isFinite(d) ? F.numberNode(d) : F.nullNode();
        if (v instanceof String t) return F.textNode(t);
        if (v instanceof Boolean x) return F.booleanNode(x);
        return ((JsonNode) v).deepCopy();
    }

    private static void putVal(ObjectNode o, String k, Object v) {
        if (v == UNDEF) return; // undefined: JSON.stringify leaves the key out
        o.set(k, jsonOf(v));
    }

    private static void copy(ObjectNode to, String k, JsonNode from) { copyAs(to, k, from, k); }

    private static void copyAs(ObjectNode to, String k, JsonNode from, String fk) {
        JsonNode v = from == null ? null : from.get(fk);
        if (v == null || v.isMissingNode()) return;
        to.set(k, v.deepCopy());
    }

    /** computeSheet(sheet) of the page: each Import Group's Price Master lines kept in step, then the server's figures */
    private static ObjectNode computeSheet(ObjectNode sheet, RmSheetEngine.Ref ref, String today) {
        JsonNode groups = sheet.get("importGroups");
        boolean grouped = groups != null && truthy(JsV.of(groups)) && groups.isArray() && groups.size() > 0;
        if (grouped) for (JsonNode g : groups) ensureGroupPmLines(g, today);
        ArrayNode gch = F.arrayNode();
        ObjectNode copy = sheet.deepCopy();
        ObjectNode r = RmSheetEngine.computeSheet(copy, ref, gch);
        if (grouped) for (JsonNode gc : gch) applyRateChanges((ObjectNode) groups.get(gc.get("gi").asInt()), (ArrayNode) gc.get("lines"));
        return r;
    }

    /** the provisional's breakdownSnapshot, key for key as the page writes it */
    private static ObjectNode snapshot(ObjectNode recalc, ObjectNode probe) {
        ObjectNode o = F.objectNode();
        for (String k : List.of("totalRM", "totalProcess", "exWorksCost", "totalOther", "fxRate", "cifInrPerKg", "landedTotal", "finalCost")) putVal(o, k, restored(recalc.get(k)));
        Object mc = restored(recalc.get("multiCurrency"));
        putVal(o, "multiCurrency", truthy(mc) ? mc : Boolean.FALSE);
        // { ..., currency: recalc.currency || "INR", ..., currency: probe.currency }: the key keeps its
        // first place and takes the last value -- a probe without a currency leaves it out altogether
        putVal(o, "currency", get(probe, "currency"));
        Object li = restored(recalc.get("localInrOnly"));
        putVal(o, "localInrOnly", truthy(li) ? li : Boolean.FALSE);
        Object dp = restored(recalc.get("discPremAmount"));
        putVal(o, "discPremAmount", truthy(dp) ? dp : 0.0);
        Object rv = restored(recalc.get("rmLineValues"));
        o.set("rmLineValues", truthy(rv) ? jsonOf(rv) : F.nullNode());
        Object ot = restored(recalc.get("otherResolved"));
        o.set("otherResolved", truthy(ot) ? jsonOf(ot) : F.nullNode());
        for (String k : List.of("rmLines", "processLines", "otherLines", "landedLines", "pmLines", "importGroups")) {
            JsonNode v = probe.get(k);
            o.set(k, v != null && truthy(JsV.of(v)) ? restoreTree(v) : F.arrayNode());
        }
        putVal(o, "unitFactor", get(probe, "unitFactor"));
        return o;
    }

    /** rmtCertNumber("price", pr, approval) for an approved request: the number it keeps, else the one the page shows */
    private static String certNumber(JsonNode a, JsonNode pr, JsonNode certs) {
        if (truthy(get(a, "certNo")) && strictEq(get(a, "priceRevisionId"), get(pr, "id"))) return JsV.str(get(a, "certNo"));
        JsonNode c = certs != null && certs.isObject() ? certs.get(text(a.get("id"))) : null;
        return c != null && c.isTextual() ? c.textValue() : "";
    }

    // ---------------------------------------------------------------- rmtEnsureGroupPmLines(g)
    private static void ensureGroupPmLines(JsonNode gn, String today) {
        if (!(gn instanceof ObjectNode g)) throw new Fail("group is not an object");
        if (!truthy(get(g, "pmLines"))) g.putArray("pmLines");
        if (!truthy(get(g, "rmLines"))) g.putArray("rmLines");
        if (!truthy(get(g, "otherLines"))) g.putArray("otherLines");
        if (!truthy(get(g, "landedLines"))) g.putArray("landedLines");
        ArrayNode pm = arr(g.get("pmLines")), rm = arr(g.get("rmLines"));
        if (arr(g.get("landedLines")).size() == 0 && !nullish(get(g, "dutyPct"))) {
            ArrayNode ll = g.putArray("landedLines");
            ObjectNode d = ll.addObject();
            d.put("id", uid()); d.put("name", "Duty"); d.put("mode", "pct"); d.put("value", toNum(get(g, "dutyPct")));
        }
        if (pm.size() == 0) {
            JsonNode r0 = rm.size() > 0 ? rm.get(0) : null;
            Object seed = r0 != null && truthy(get(r0, "materialCode")) ? get(r0, "materialCode") : "";
            Object lineNo = r0 != null && truthy(get(r0, "lineNo")) ? get(r0, "lineNo") : 10.0;
            ObjectNode p = pm.addObject();
            p.put("id", uid()); p.set("lineNo", jsonOf(lineNo)); p.set("material", jsonOf(seed)); p.put("startDate", today); p.put("endDate", today);
        }
        for (JsonNode p : pm) migratePmLine((ObjectNode) p, today);
        for (int i = 0; i < rm.size(); i++) {
            ObjectNode l = (ObjectNode) rm.get(i);
            Object ln = get(l, "lineNo");
            if (ln == UNDEF || ln == null || JsV.isEmptyStr(ln)) l.set("lineNo", i < pm.size() ? jsonOf(get(pm.get(i), "lineNo")) : F.numberNode((double) ((i + 1) * 10)));
        }
        pairPmRmLines(pm, rm, today);
        if (pm.size() > 0) {
            JsonNode first = pm.get(0);
            for (int i = 1; i < pm.size(); i++) {
                ObjectNode p = (ObjectNode) pm.get(i);
                putVal(p, "startDate", get(first, "startDate"));
                putVal(p, "endDate", get(first, "endDate"));
                if (get(first, "startDate") == UNDEF) p.remove("startDate");
                if (get(first, "endDate") == UNDEF) p.remove("endDate");
            }
        }
    }

    private static ArrayNode arr(JsonNode v) {
        if (v instanceof ArrayNode a) return a;
        throw new Fail("not a list");
    }

    /** rmtMigratePmLine(p) */
    private static void migratePmLine(ObjectNode p, String today) {
        if (!nullish(get(p, "startDate")) && !nullish(get(p, "endDate"))) return;
        Object t = get(p, "today");
        String todayStr = truthy(t) ? JsV.str(t) : today;
        Object method = get(p, "method");
        String s, e;
        if (truthy(method) && !strictEq(method, "Spot")) {
            String[] w = methodWindow(JsV.str(method), todayStr);
            s = w != null ? w[0] : todayStr;
            e = w != null ? w[1] : todayStr;
        } else { s = todayStr; e = todayStr; }
        p.put("startDate", s); p.put("endDate", e);
        p.remove("today"); p.remove("method");
    }

    /** rmtPmMethodWindow(method, todayStr) */
    private static String[] methodWindow(String method, String todayStr) {
        LocalDate d;
        try { d = LocalDate.parse(todayStr); } catch (DateTimeParseException ex) { return new String[]{"NaN-NaN-NaN", "NaN-NaN-NaN"}; }
        return switch (method) {
            case "last 30 Days" -> new String[]{d.plusMonths(-1).toString(), d.minusDays(1).toString()};
            case "last 60 days" -> new String[]{d.plusMonths(-2).toString(), d.minusDays(1).toString()};
            case "last 90 days" -> new String[]{d.plusMonths(-3).toString(), d.minusDays(1).toString()};
            case "Last 1 month Average" -> new String[]{eom(d, -2).plusDays(1).toString(), eom(d, -1).toString()};
            case "Last 2 month Average" -> new String[]{eom(d, -3).plusDays(1).toString(), eom(d, -1).toString()};
            case "Last 3 month Average" -> new String[]{eom(d, -4).plusDays(1).toString(), eom(d, -1).toString()};
            default -> null;
        };
    }

    /** rmtPmEomonth(d, months): the last day of the month `months` away */
    private static LocalDate eom(LocalDate d, int months) {
        return d.withDayOfMonth(1).plusMonths(months).with(TemporalAdjusters.lastDayOfMonth());
    }

    /** rmtPairPmRmLines(pmLines, rmLines) */
    private static void pairPmRmLines(ArrayNode pm, ArrayNode rm, String today) {
        int n0 = pm.size();
        for (int i = 0; i < n0; i++) {
            JsonNode p = pm.get(i);
            boolean match = false;
            for (JsonNode l : rm) if (toNum(get(l, "lineNo")) == toNum(get(p, "lineNo"))) { match = true; break; }
            if (!match) {
                ObjectNode l = rm.addObject();
                l.put("id", uid());
                putVal(l, "lineNo", get(p, "lineNo"));
                putVal(l, "materialCode", get(p, "material"));
                l.put("usageRatio", 1); l.put("rate", 0); l.put("unit", "");
            }
        }
        int r0 = rm.size();
        for (int i = 0; i < r0; i++) {
            JsonNode l = rm.get(i);
            boolean match = false;
            for (JsonNode p : pm) if (toNum(get(p, "lineNo")) == toNum(get(l, "lineNo"))) { match = true; break; }
            if (!match) {
                JsonNode first = pm.size() > 0 ? pm.get(0) : null;
                Object fs = first != null && truthy(get(first, "startDate")) ? get(first, "startDate") : today;
                Object fe = first != null && truthy(get(first, "endDate")) ? get(first, "endDate") : today;
                ObjectNode p = pm.addObject();
                p.put("id", uid());
                putVal(p, "lineNo", get(l, "lineNo"));
                Object mc = get(l, "materialCode");
                putVal(p, "material", truthy(mc) ? mc : "");
                putVal(p, "startDate", fs); putVal(p, "endDate", fe);
                p.put("wefDate", "");
            }
        }
    }

    // ---------------------------------------------------------------- small things
    private static String text(JsonNode v) {
        return v == null || v.isNull() || v.isMissingNode() ? "" : (v.isTextual() ? v.textValue() : Js.string(v));
    }

    /** uid() of the page: "id" + time in base 36 + 5 random base-36 characters */
    static String uid() {
        StringBuilder r = new StringBuilder();
        ThreadLocalRandom rnd = ThreadLocalRandom.current();
        for (int i = 0; i < 5; i++) r.append(Character.forDigit(rnd.nextInt(36), 36));
        return "id" + Long.toString(System.currentTimeMillis(), 36) + r;
    }
}
