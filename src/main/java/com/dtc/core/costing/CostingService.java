package com.dtc.core.costing;

import com.dtc.core.ApiError;
import com.dtc.core.ApiResult;
import com.dtc.core.AuthUser;
import com.dtc.core.Db;
import com.dtc.core.Js;
import com.dtc.core.Json;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.HashMap;
import java.util.Map;
import java.util.Set;

/**
 * POST /api/costing/part-cost        { sheet, register?, ref? }        -> { stage, result }
 * POST /api/costing/part-cost/batch  { sheets: [...], register?, ref? } -> { stage, results: [...] }
 *
 * The costing sheet is costed on the server. Reference lists (material master,
 * RM registers, wire masters) come from the shared database -- the same data
 * the app syncs -- unless the request carries its own "ref" (the browser's
 * current copy, used by the audit so both engines see identical inputs).
 */
public final class CostingService {
    public static final String STAGE = PartCostEngine.STAGES;
    /** Lists stored record by record in app_records (the rest are stored whole under '__doc__'). */
    private static final Set<String> RECORD_LISTS = Set.of("rmt_material_master", "rmt_sap_approved_rm",
            "pct_bop_dev", "pct_bop_cost", "pct_wire_master", "pct_part_approvals", "pct_rfq_approvals", "pct_project_approvals",
            "pct_mhr", "pct_should_cost", "pct_rfq_cost", "pct_project_cost", "pct_machine_bom",
            "rmt_master_costings", "rmt_price_revisions", "rmt_price_approvals");

    private final Db db;

    public CostingService(Db db) {
        this.db = db;
    }

    /**
     * The page's own copy of the reference lists, kept between requests so the
     * page sends a list only when it has changed: the request names each list
     * by a fingerprint ("refHash": { key: hash }), and carries the text of a
     * list ("ref": { key: text }) only when the server may not have it yet.
     * Per company, the last few versions of each list.
     */
    static final class RefCache {
        private final Map<String, Map<String, java.util.LinkedHashMap<String, JsonNode>>> byCompany = new java.util.concurrent.ConcurrentHashMap<>();

        synchronized JsonNode get(String company, String key, String hash) {
            Map<String, java.util.LinkedHashMap<String, JsonNode>> c = byCompany.get(company);
            java.util.LinkedHashMap<String, JsonNode> k = c == null ? null : c.get(key);
            return k == null ? null : k.get(hash);
        }

        synchronized boolean has(String company, String key, String hash) {
            Map<String, java.util.LinkedHashMap<String, JsonNode>> c = byCompany.get(company);
            java.util.LinkedHashMap<String, JsonNode> k = c == null ? null : c.get(key);
            return k != null && k.containsKey(hash);
        }

        synchronized void put(String company, String key, String hash, JsonNode value) {
            java.util.LinkedHashMap<String, JsonNode> k = byCompany.computeIfAbsent(company, x -> new HashMap<>())
                    .computeIfAbsent(key, x -> new java.util.LinkedHashMap<>());
            k.remove(hash);
            k.put(hash, value);
            while (k.size() > 4) k.remove(k.keySet().iterator().next());
        }
    }

    /** Lists the server does not hold yet: the page sends them and asks again. */
    static final class NeedRef extends RuntimeException {
        final java.util.List<String> keys;
        NeedRef(java.util.List<String> keys) { super("need reference lists", null, false, false); this.keys = keys; }
    }

    private final RefCache cache = new RefCache();
    private static final String NULL_HASH = "null";

    RefData refFor(AuthUser me, JsonNode ref) throws Exception {
        return refFor(me, ref, null);
    }

    /**
     * refHash given (the page's own data): every list is the page's -- a list
     * the page does not have is no list (null), never the database's copy.
     * Without refHash: the request's own "ref", else the database (as before).
     */
    RefData refFor(AuthUser me, JsonNode ref, JsonNode refHash) throws Exception {
        if (refHash != null && refHash.isObject()) {
            String company = Js.string(me.companyId());
            Map<String, JsonNode> lists = new HashMap<>();
            java.util.List<String> need = new java.util.ArrayList<>();
            for (String key : RefData.KEYS) {
                JsonNode h = refHash.get(key);
                JsonNode given = ref != null && ref.isObject() ? ref.get(key) : null;
                if (h == null || h.isNull() || NULL_HASH.equals(h.asText())) { lists.put(key, null); continue; }
                String hash = h.asText();
                if (given != null) {
                    JsonNode parsed = given.isTextual() ? parseOrNull(given.textValue()) : (given.isNull() ? null : given);
                    cache.put(company, key, hash, parsed == null ? com.fasterxml.jackson.databind.node.NullNode.getInstance() : parsed);
                }
                if (!cache.has(company, key, hash)) { need.add(key); continue; }
                JsonNode v = cache.get(company, key, hash);
                // a fresh copy each request: nothing a costing does can reach the kept list
                lists.put(key, v == null || v.isNull() ? null : v.deepCopy());
            }
            if (!need.isEmpty()) throw new NeedRef(need);
            return new RefData(lists);
        }
        Map<String, JsonNode> lists = new HashMap<>();
        for (String key : RefData.KEYS) {
            JsonNode given = ref != null && ref.isObject() ? ref.get(key) : null;
            if (given != null && !given.isNull()) {
                lists.put(key, given.isTextual() ? parseOrNull(given.textValue()) : given);
            } else {
                lists.put(key, fromDatabase(me, key));
            }
        }
        return new RefData(lists);
    }

    private static JsonNode parseOrNull(String text) {
        try {
            return Json.parse(text);
        } catch (Exception e) {
            return null;
        }
    }

    /** The list as the browser would have it after syncing with the database. */
    private JsonNode fromDatabase(AuthUser me, String key) {
        if (RECORD_LISTS.contains(key)) {
            ArrayNode out = Json.MAPPER.createArrayNode();
            for (Db.Row r : db.query("SELECT row_data FROM app_records WHERE company_id = $1 AND collection = $2 AND deleted_at IS NULL\n"
                    + "       ORDER BY sort_order NULLS LAST, record_key", me.companyId(), key).rows()) {
                out.add(parseOrNull(((Db.PgJson) r.get("row_data")).text()));
            }
            return out;
        }
        Db.Row doc = db.query("SELECT row_data FROM app_records WHERE company_id = $1 AND collection = '__doc__' AND record_key = $2 AND deleted_at IS NULL",
                me.companyId(), key).first();
        if (doc == null) return null;
        JsonNode wrapper = parseOrNull(((Db.PgJson) doc.get("row_data")).text());
        JsonNode raw = wrapper == null ? null : wrapper.get("raw");
        return raw != null && raw.isTextual() ? parseOrNull(raw.textValue()) : null;
    }

    private static String register(JsonNode b) {
        JsonNode r = b.get("register");
        String v = r != null && r.isTextual() ? r.textValue() : "shouldcost";
        return switch (v) {
            case "shouldcost", "rfq", "project" -> v;
            default -> throw new ApiError(400, "register must be shouldcost, rfq or project.");
        };
    }

    private static ApiResult needRef(NeedRef e) {
        ObjectNode out = Json.object();
        com.fasterxml.jackson.databind.node.ArrayNode a = out.putArray("needRef");
        e.keys.forEach(a::add);
        return ApiResult.ok(out);
    }

    private static int passes(JsonNode b) {
        JsonNode p = b.get("otherPasses");
        return (p != null && p.isInt() && p.asInt() == 1) ? 1 : 2;
    }

    private static ObjectNode costOne(JsonNode sheet, RefData ref, String register) {
        return costOne(sheet, ref, register, 2, null);
    }

    /**
     * One sheet. For the sheet on screen (otherPasses 1) the result also carries
     * what the costing writes back into the sheet ("writeBack": the melt scrap
     * rate of each casting line, the Other Operations figures) and, when the page
     * shows the total in another currency, that figure ("perCurrency").
     */
    private static ObjectNode costOne(JsonNode sheet, RefData ref, String register, int passes, JsonNode summaryFxRate) {
        ObjectNode out = Json.object();
        if (!(sheet instanceof ObjectNode)) {
            out.put("ok", false);
            out.put("error", "sheet must be an object");
            return out;
        }
        try {
            ObjectNode pc = sheet.deepCopy(); // the caller's sheet is never changed
            out.put("ok", true);
            ObjectNode res = PartCostEngine.calc(pc, ref, register, passes);
            out.set("result", res);
            if (passes == 1) {
                ObjectNode wb = out.putObject("writeBack");
                com.fasterxml.jackson.databind.node.ArrayNode cs = wb.putArray("castScrapRate");
                JsonNode rows = pc.get("rmRows");
                if (rows != null && rows.isArray()) {
                    for (JsonNode r : rows) {
                        JsonNode v = r != null && r.isObject() ? r.get("castScrapRate") : null;
                        if (v == null) cs.addNull(); else cs.add(v);
                    }
                }
                JsonNode p = pc.get("process");
                if (p != null && p.isObject()) {
                    if (p.has("pmCost")) wb.set("pmCost", p.get("pmCost"));
                    if (p.has("inspectionCost")) wb.set("inspectionCost", p.get("inspectionCost"));
                }
            }
            if (summaryFxRate != null && !summaryFxRate.isNull()) {
                res.put("perCurrency", res.get("total").doubleValue() / JsV.num(JsV.of(summaryFxRate)));
            }
        } catch (RuntimeException e) {
            // the browser engine stops on the same sheets (it reports no cost for them)
            out.removeAll();
            out.put("ok", false);
            out.put("error", e instanceof PartCostEngine.CalcError ? e.getMessage() : "Sheet could not be costed: " + e);
            // The sheet's tables are still drawn: the BOM lines get their own figures.
            if (passes == 1) {
                try {
                    ObjectNode disp = out.putObject("display");
                    ObjectNode copy = sheet.deepCopy();
                    disp.set("bomDetail", BopBomEngine.bomDetail(copy, ref));
                    disp.set("bopImportLines", BopBomEngine.importDisplay(copy, ref));
                } catch (RuntimeException ignored) {
                    // nothing more to show
                }
            }
        }
        return out;
    }

    public ApiResult calc(AuthUser me, JsonNode b) throws Exception {
        JsonNode sheet = b.get("sheet");
        if (sheet == null || !sheet.isObject()) throw new ApiError(400, "sheet (the costing sheet object) is required.");
        RefData ref;
        try { ref = refFor(me, b.get("ref"), b.get("refHash")); } catch (NeedRef e) { return needRef(e); }
        ObjectNode out = costOne(sheet, ref, register(b), passes(b), b.get("summaryFxRate"));
        out.put("stage", STAGE);
        return ApiResult.ok(out);
    }

    public ApiResult batch(AuthUser me, JsonNode b) throws Exception {
        JsonNode sheets = b.get("sheets");
        if (sheets == null || !sheets.isArray()) throw new ApiError(400, "sheets (an array of costing sheets) is required.");
        if (sheets.size() > 5000) throw new ApiError(400, "At most 5000 sheets per request.");
        RefData ref;
        try { ref = refFor(me, b.get("ref"), b.get("refHash")); } catch (NeedRef e) { return needRef(e); }
        ArrayNode results = Json.MAPPER.createArrayNode();
        String reg = register(b);
        for (JsonNode s : sheets) results.add(costOne(s, ref, reg));
        ObjectNode out = Json.object();
        out.put("stage", STAGE);
        out.set("results", results);
        return ApiResult.ok(out);
    }

    /**
     * POST /api/costing/rm-rows { rows: [...], refHash, ref? } -> { results: [ detail | { error } ] }
     * The figures the Raw Material table shows on each RM line (PartCostEngine.rmRowDetail).
     */
    public ApiResult rmRows(AuthUser me, JsonNode b) throws Exception {
        JsonNode rows = b.get("rows");
        if (rows == null || !rows.isArray()) throw new ApiError(400, "rows (an array of RM lines) is required.");
        RefData ref;
        try { ref = refFor(me, b.get("ref"), b.get("refHash")); } catch (NeedRef e) { return needRef(e); }
        ArrayNode results = Json.MAPPER.createArrayNode();
        for (JsonNode r : rows) {
            try {
                results.add(PartCostEngine.rmRowDetail(r, ref));
            } catch (RuntimeException e) {
                ObjectNode err = Json.object();
                err.put("error", "This RM line could not be worked out: " + e);
                results.add(err);
            }
        }
        ObjectNode out = Json.object();
        out.set("results", results);
        return ApiResult.ok(out);
    }

    /**
     * Stage 7: for the approvals on a register (all of them, or "ids"), the
     * price move split from the line's previous approval (commodity / forex /
     * sourcing / design) and the product BOM impact (old vs new per product).
     */
    public ApiResult approvalImpact(AuthUser me, JsonNode b) throws Exception {
        RefData ref;
        try { ref = refFor(me, b.get("ref"), b.get("refHash")); } catch (NeedRef e) { return needRef(e); }
        JsonNode whatNode = b.get("what");
        String what = whatNode != null && whatNode.isTextual() ? whatNode.textValue() : "both";
        if (!what.equals("both") && !what.equals("split") && !what.equals("bom")) throw new ApiError(400, "what must be both, split or bom.");
        String reg = register(b);
        java.util.List<Object> ids = null;
        JsonNode idsNode = b.get("ids");
        if (idsNode != null && !idsNode.isNull()) {
            if (!idsNode.isArray()) throw new ApiError(400, "ids must be an array of approval ids.");
            ids = new java.util.ArrayList<>();
            for (JsonNode id : idsNode) ids.add(JsV.of(id));
        }
        ObjectNode out = Json.object();
        out.put("stage", "7-approval-impact");
        out.put("register", reg);
        // V6: the earlier approval each split is taken against (the certificate's own)
        java.util.List<Object> prevIds = null;
        JsonNode pn = b.get("prevIds");
        if (pn != null && !pn.isNull()) {
            if (!pn.isArray()) throw new ApiError(400, "prevIds must be an array of approval ids.");
            if (ids == null || pn.size() != ids.size()) throw new ApiError(400, "prevIds must match ids one for one.");
            prevIds = new java.util.ArrayList<>();
            for (JsonNode id : pn) prevIds.add(JsV.of(id));
        }
        out.set("results", ImpactEngine.forRegister(ref, reg, ids, what, prevIds));
        return ApiResult.ok(out);
    }

    // ---- Stage 8: the raw-material price move split ----

    private static java.util.List<Object> idList(JsonNode b, String field) {
        JsonNode n = b.get(field);
        if (n == null || n.isNull()) return null;
        if (!n.isArray()) throw new ApiError(400, field + " must be an array.");
        java.util.List<Object> out = new java.util.ArrayList<>();
        for (JsonNode x : n) out.add(JsV.of(x));
        return out;
    }

    /** The latest approved price move of each RM costing line ("7. RM Base Rate (Live / Current)"). */
    public ApiResult rmLatestImpact(AuthUser me, JsonNode b) throws Exception {
        RefData ref;
        try { ref = refFor(me, b.get("ref"), b.get("refHash")); } catch (NeedRef e) { return needRef(e); }
        JsonNode hist = b.get("history");
        boolean history = hist != null && hist.isBoolean() && hist.booleanValue();
        java.util.List<String> codes = null;
        java.util.List<Object> raw = idList(b, "rmCodes");
        if (raw != null) { codes = new java.util.ArrayList<>(); for (Object o : raw) codes.add(JsV.str(o)); }
        ObjectNode out = Json.object();
        out.put("stage", "8-rm-price-move");
        out.set("results", RmImpactEngine.latestAll(ref, codes, history));
        return ApiResult.ok(out);
    }

    /** The price move behind each RM price approval certificate. */
    public ApiResult rmApprovalImpact(AuthUser me, JsonNode b) throws Exception {
        RefData ref;
        try { ref = refFor(me, b.get("ref"), b.get("refHash")); } catch (NeedRef e) { return needRef(e); }
        ObjectNode out = Json.object();
        out.put("stage", "8-rm-price-move");
        JsonNode records = b.get("records");
        if (records != null && !records.isNull()) {
            // the approval records themselves (the page's own copy -- a submission being reviewed)
            if (!records.isArray()) throw new ApiError(400, "records must be an array of RM price approvals.");
            out.set("results", RmImpactEngine.forRecords(ref, (com.fasterxml.jackson.databind.node.ArrayNode) records));
            return ApiResult.ok(out);
        }
        out.set("results", RmImpactEngine.approvalsAll(ref, idList(b, "ids")));
        return ApiResult.ok(out);
    }

    /** "8. Product Report": the cost bridge of a product (or supplier / RM line) between two months. */
    public ApiResult rmProductReport(AuthUser me, JsonNode b) throws Exception {
        RefData ref;
        try { ref = refFor(me, b.get("ref"), b.get("refHash")); } catch (NeedRef e) { return needRef(e); }
        java.util.function.Function<String, String> text = k -> { JsonNode v = b.get(k); return v == null || v.isNull() ? "" : v.asText(); };
        ObjectNode out;
        try {
            out = RmImpactEngine.productReport(ref, text.apply("productKey"), text.apply("from"), text.apply("to"),
                    RmImpactEngine.filters(b.get("filters")), text.apply("mode"));
        } catch (RuntimeException e) {
            out = Json.object();
            out.put("error", "the product report cannot be worked out from this data");
        }
        out.put("stage", "8-rm-price-move");
        return ApiResult.ok(out);
    }

    /**
     * POST /api/rm/sheet { op, refHash, ref?, ... } -- "5. Costing of RM" (Stage E):
     *   op "compute" { sheet }  -> { result, groups: [ { gi, lines: [ rate pull ] } ] }
     *   op "multi"   { sheet }  -> { result }
     *   op "refresh" { container: { rmLines, pmLines }, group } -> { lines: [ rate pull ] }
     *   op "range"   { series, start, end } -> { value }
     *   op "lines"   { sheet } -> { result } (Stage G); op "lineRate" { line } -> { value } and
     *   op "breakdown" { rmLines, otherLines, landedLines, exWorksCost, cifInrPerKg } -> { result } (Stage I)
     */
    public ApiResult rmSheet(AuthUser me, JsonNode b) throws Exception {
        RefData ref;
        try { ref = refFor(me, b.get("ref"), b.get("refHash")); } catch (NeedRef e) { return needRef(e); }
        String op = b.has("op") ? b.get("op").asText() : "";
        ObjectNode out = Json.object();
        try {
            switch (op) {
                case "compute" -> {
                    JsonNode sheet = b.get("sheet") == null ? null : b.get("sheet").deepCopy();
                    com.fasterxml.jackson.databind.node.ArrayNode groups = Json.MAPPER.createArrayNode();
                    out.set("result", RmSheetEngine.computeSheet(sheet, new RmSheetEngine.Ref(ref), groups));
                    out.set("groups", groups);
                }
                case "multi" -> out.set("result", RmSheetEngine.computeMulti(b.get("sheet"), new RmSheetEngine.Ref(ref)));
                case "refresh" -> {
                    JsonNode c = b.get("container") == null ? null : b.get("container").deepCopy();
                    out.set("lines", RmSheetEngine.refreshRates(c, b.has("group") && b.get("group").asBoolean(), new RmSheetEngine.Ref(ref)));
                }
                case "lines" -> out.set("result", RmSheetEngine.lines(b.get("sheet"), new RmSheetEngine.Ref(ref)));
                case "lineRate" -> out.set("value", RmSheetEngine.n(RmImpactEngine.lineRate(b.get("line"))));
                case "breakdown" -> out.set("result", RmSheetEngine.breakdown(b));
                case "discPrem" -> out.set("value", RmSheetEngine.n(RmSheetEngine.discPremAmount(b.get("container"))));
                case "rollRates" -> out.set("result", RmSheetEngine.rollRates(b.get("rev")));
                case "monthAvg" -> out.set("value", RmSheetEngine.monthAvg(b.get("vals")));
                case "usageTimesRate" -> out.set("values", RmSheetEngine.usageTimesRate(b.get("pairs")));
                case "change" -> out.set("result", RmSheetEngine.change(b));
                case "range" -> out.set("value", RmSheetEngine.range(b.get("series"), b.get("start"), b.get("end")));
                default -> throw new ApiError(400, "op must be compute, multi, refresh, range, lines, lineRate, breakdown, discPrem, rollRates, monthAvg, usageTimesRate or change.");
            }
        } catch (RuntimeException e) {
            if (e instanceof ApiError) throw e;
            out = Json.object();
            out.put("error", "the RM costing sheet cannot be worked out from this data");
        }
        out.put("stage", "E-rm-costing-sheet");
        return ApiResult.ok(out);
    }

    /**
     * POST /api/master/calc { op, rows, refHash, ref? } -> { results } (Stage H):
     * the Reference Data calculators of the Part Cost tool.
     *   op "labour" rows = day wages        -> [ { ctc, perHr } ]
     *   op "copper" rows = copper rows      -> [ { csaSqmm, weightKgKm, costInrKm, costInrM } ]
     *   op "pvc"    rows = PVC rows         -> [ { overallOD, csaSqmm, weightKgKm, costInrKm, costInrM } ]
     *   op "grade"  rows = wire grade rows  -> [ { copperCostM, pvcCostM, otherRmCostM, subtotalM, scrapCostM, totalWireCostM } ]
     *   op "mhr"    rows = machines         -> [ { productionMHR, setupMHR, prodLines, setupLines, ... } ]
     */
    /**
     * POST /api/costing/figures { op, rows, refHash, ref? } -> { results } (Stage I):
     * the smaller register and certificate figures -- see FiguresEngine.
     */
    public ApiResult figures(AuthUser me, JsonNode b) throws Exception {
        RefData ref;
        try { ref = refFor(me, b.get("ref"), b.get("refHash")); } catch (NeedRef e) { return needRef(e); }
        String op = b.has("op") ? b.get("op").asText() : "";
        ObjectNode out = Json.object();
        out.set("results", FiguresEngine.calc(op, b.get("rows"), ref));
        out.put("stage", "I-register-certificate-figures");
        return ApiResult.ok(out);
    }

    /**
     * POST /api/products/deep-dive { today: "YYYY-MM" } (Stage Q): the monthly series of the three
     * Deep Dive charts of the product pages, built from the database's data -- see DeepDiveEngine.
     */
    public ApiResult deepDive(AuthUser me, JsonNode b) throws Exception {
        RefData ref = refFor(me, null);
        JsonNode t = b == null ? null : b.get("today");
        String today = t != null && t.isTextual() && t.textValue().matches("\\d{4}-\\d{2}") ? t.textValue()
                : java.time.YearMonth.now().toString();
        ObjectNode out;
        try {
            out = DeepDiveEngine.build(ref, fromDatabase(me, "pct_sap_data"), ProductBomService.rows(db, me), today);
        } catch (RuntimeException e) {
            if (e instanceof ApiError) throw e;
            out = Json.object();
            out.put("error", "the Deep Dive charts cannot be worked out from this data");
        }
        out.put("stage", "Q-deep-dive");
        return ApiResult.ok(out);
    }

    public ApiResult masterCalc(AuthUser me, JsonNode b) throws Exception {
        RefData ref;
        try { ref = refFor(me, b.get("ref"), b.get("refHash")); } catch (NeedRef e) { return needRef(e); }
        String op = b.has("op") ? b.get("op").asText() : "";
        ObjectNode out = Json.object();
        try {
            out.set("results", MasterCalcEngine.calc(op, b.get("rows"), ref));
        } catch (RuntimeException e) {
            if (e instanceof ApiError) throw e;
            out = Json.object();
            out.put("error", "the master-data figures cannot be worked out from this data");
        }
        out.put("stage", "H-master-data-calculators");
        return ApiResult.ok(out);
    }

    /**
     * POST /api/rm/approval-bom { records: [ approval ], refHash, ref? }
     * -> { results: [ { products: [ { key, used, oldBom, newBom, chartNew } x 4 ] } | { error } ] }
     * The RM price approval certificate's product impact table and bar chart (Stage F).
     */
    public ApiResult rmApprovalBom(AuthUser me, JsonNode b) throws Exception {
        RefData ref;
        try { ref = refFor(me, b.get("ref"), b.get("refHash")); } catch (NeedRef e) { return needRef(e); }
        JsonNode recs = b.get("records");
        if (!(recs instanceof com.fasterxml.jackson.databind.node.ArrayNode arr)) throw new ApiError(400, "records must be an array of RM price approvals.");
        ObjectNode out = Json.object();
        out.set("results", RmImpactEngine.approvalBomAll(ref, arr));
        out.put("stage", "F-certificate-product-impact");
        return ApiResult.ok(out);
    }

    /**
     * V8 (Amit, 2026-11-09): POST /api/rm/ghg { approvals: [id], keys: [costing key], sheets: [{rmCode, breakdown}],
     * refHash, ref? } -> the GHG chain of a raw material, kg CO2e per kg (RmGhgEngine): a certificate's, the one
     * "7. RM Base Rate" shows for a costing line, and a costing breakdown's worked out now.
     */
    public ApiResult rmGhg(AuthUser me, JsonNode b) throws Exception {
        RefData ref;
        try { ref = refFor(me, b.get("ref"), b.get("refHash")); } catch (NeedRef e) { return needRef(e); }
        ObjectNode out;
        try {
            out = RmGhgEngine.api(b, ref);
        } catch (RuntimeException e) {
            out = Json.object();
            out.put("error", "the RM GHG cannot be worked out from this data");
        }
        out.put("stage", "V8-rm-ghg");
        return ApiResult.ok(out);
    }

    /**
     * POST /api/rm/bom-cost { today: "YYYY-MM", ghg: [factor per costing line], refHash, ref? }
     * -> { months, lines: [ { rmCode, cells: [[effectiveDate, price, commodity, forex, sourcing,
     *    design, bomCost x 4, ghg x 4] per month] } ] }  ("8. BOM Cost", Switch-over Stage D)
     */
    public ApiResult rmBomCost(AuthUser me, JsonNode b) throws Exception {
        RefData ref;
        try { ref = refFor(me, b.get("ref"), b.get("refHash")); } catch (NeedRef e) { return needRef(e); }
        JsonNode t = b.get("today");
        String today = (t == null || t.isNull()) ? null : t.asText();
        if (today == null || today.isEmpty()) {
            java.time.LocalDate now = java.time.LocalDate.now();
            today = now.getYear() + "-" + (now.getMonthValue() < 10 ? "0" : "") + now.getMonthValue();
        }
        ObjectNode out;
        try {
            out = RmImpactEngine.bomCost(ref, today, b.get("ghg"));
        } catch (RuntimeException e) {
            out = Json.object();
            out.put("error", "the BOM cost table cannot be worked out from this data");
        }
        out.put("stage", "D-bom-cost");
        return ApiResult.ok(out);
    }
}
