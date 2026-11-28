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
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Costing > Product Report > Product BOM Data (Amit, 2026-10-18): the machine BOM the Product
 * Report's charts are built from -- one row per model and part:
 *   Machine Type, Machine Capacity (kg), Model Code, Model Name, Part Group, Part Code, Part Name,
 *   Qty, Date (the BOM effective date: the part is in that model from this date; blank = always).
 *
 * Its own list in the database (dtc_product_bom, kept by the server only). The first time it is
 * read it is filled from "Part Costing > 2. Reference Data > H. Machine BOM" (capacity read from
 * the model name, no date); after that it is kept on its own. "Bring in new rows from H. Machine
 * BOM" adds the Machine BOM rows it does not have yet (same Model Code and Part Code) and touches
 * nothing else.
 *
 * POST /api/products/bom { op, ... }
 *   op "data"   { have }      -> { stamp, rows, prices } (or { stamp, same: true, prices })   any signed-in person
 *               prices: { partCode: the approved part price in force this month } -- the Part Price
 *               column (Part Approvals, weighted by share of business, the same price as the charts);
 *               worked out on every read, never kept in the table.
 *   op "import" { rows }      -> { count }    the file's rows replace the table          Upload Data
 *   op "pull"                 -> { added }    new rows from H. Machine BOM                Edit
 *   op "delete" { ids }       -> { deleted }  rows removed                                Administrator
 *   op "rates"  { rows }      -> { count }    V21 (Amit, 2026-11-25): every row deleted and replaced by the rates of
 *               Part Costing "8. Part / Material Rate (Live / Current)" and Raw Material "7. RM Base Rate (Live /
 *               Current)" the page sends (partCode, partName, supplierName, supplierCode, unit, rate, date) -- each
 *               row keeps its own rate; Machine Type / Capacity / Model / Group / Qty blank          Administrator
 */
public final class ProductBomService {
    static final JsonNodeFactory F = JsonNodeFactory.instance;
    public static final String COLL = "dtc_product_bom";
    static final String[] MON = {"Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec"};

    private final Db db;

    public ProductBomService(Db db) {
        this.db = db;
    }

    // ================================================================== reading
    static String stamp(Db.Session s, AuthUser me) throws java.sql.SQLException {
        Db.Row r = s.query("SELECT (count(*) FILTER (WHERE deleted_at IS NULL))::int AS n, COALESCE(max(change_seq), 0)::text AS m\n"
                + "  FROM app_records WHERE company_id = $1 AND collection = $2", me.companyId(), COLL).first();
        return r.get("n") + ":" + r.str("m");
    }

    static final class Rows {
        final List<ObjectNode> rows = new ArrayList<>();
        final List<String> texts = new ArrayList<>();
        long maxSort, maxId;
    }

    static Rows load(Db.Session s, AuthUser me) throws java.sql.SQLException {
        Rows out = new Rows();
        for (Db.Row r : s.query("SELECT record_key, row_data::text AS d FROM app_records WHERE company_id = $1 AND collection = $2 AND deleted_at IS NULL\n"
                + "       ORDER BY sort_order NULLS LAST, record_key", me.companyId(), COLL).rows()) {
            JsonNode d;
            try { d = Json.parse(r.str("d")); } catch (Exception e) { d = null; }
            ObjectNode o = d instanceof ObjectNode x ? x : F.objectNode();
            if (!o.has("id")) o = PmService.withId(r.str("record_key"), o);
            out.rows.add(o);
            out.texts.add(r.str("d"));
        }
        Db.Row m = s.query("SELECT COALESCE(MAX(sort_order), 0)::float8 AS m,\n"
                + "       COALESCE(MAX(CASE WHEN record_key ~ '^pb[0-9]{1,15}$' THEN substring(record_key from 3)::bigint END), 0)::float8 AS i\n"
                + "  FROM app_records WHERE company_id = $1 AND collection = $2", me.companyId(), COLL).first();
        out.maxSort = (long) ((Number) m.get("m")).doubleValue();
        out.maxId = (long) ((Number) m.get("i")).doubleValue();
        return out;
    }

    /**
     * The Part Price column (Amit, 2026-10-18): each part's approved price in force in the month
     * "today" -- every approved row of Part Approvals, the latest effective date on or before the
     * month, suppliers weighted by their share of business (DeepDiveEngine, so the table and the
     * Capacity vs Price chart always show the same price). A part with no approval in force has none.
     */
    static ObjectNode prices(Db.Session s, AuthUser me, String today) throws java.sql.SQLException {
        ArrayNode appr = F.arrayNode();
        for (Db.Row r : s.query("SELECT row_data::text AS d FROM app_records WHERE company_id = $1 AND collection = 'pct_part_approvals' AND deleted_at IS NULL\n"
                + "       ORDER BY sort_order NULLS LAST, record_key", me.companyId()).rows()) {
            try { appr.add(Json.parse(r.str("d"))); } catch (Exception e) { /* a broken row has no price */ }
        }
        java.util.Map<String, JsonNode> lists = new java.util.HashMap<>();
        lists.put("pct_part_approvals", appr);
        DeepDiveEngine.Parts p = DeepDiveEngine.parts(new RefData(lists), null, null, today);
        ObjectNode out = F.objectNode();
        int i = p.months.indexOf(today);
        if (i < 0) return out; // this month is before every approval: nothing in force yet
        for (String code : p.byCode.keySet()) {
            Double v = DeepDiveEngine.partPrice(p, code, i);
            if (v != null) out.put(code, v);
        }
        return out;
    }

    /** The table's rows (filled from H. Machine BOM the first time), for the Product Report charts. */
    public static ArrayNode rows(Db db, AuthUser me) {
        return db.tx(s -> {
            ensureSeed(s, me);
            ArrayNode a = F.arrayNode();
            for (ObjectNode r : load(s, me).rows) a.add(r);
            return a;
        });
    }

    /** First use: the table is filled from H. Machine BOM -- never again once it has had a row. */
    static void ensureSeed(Db.Session s, AuthUser me) throws java.sql.SQLException {
        if (s.query("SELECT 1 AS x FROM app_records WHERE company_id = $1 AND collection = $2 LIMIT 1", me.companyId(), COLL).first() != null) return;
        RecordsService.lockCompany(s, me);
        if (s.query("SELECT 1 AS x FROM app_records WHERE company_id = $1 AND collection = $2 LIMIT 1", me.companyId(), COLL).first() != null) return;
        List<ObjectNode> fresh = fromMachineBom(s, me, new LinkedHashSet<>(), 0);
        if (!fresh.isEmpty()) PmService.insert(s, me, COLL, fresh, 0, "system");
    }

    /** H. Machine BOM rows not yet in the table (by Model Code + Part Code), as table rows. */
    static List<ObjectNode> fromMachineBom(Db.Session s, AuthUser me, Set<String> have, long maxId) throws java.sql.SQLException {
        List<ObjectNode> out = new ArrayList<>();
        long id = maxId;
        for (Db.Row r : s.query("SELECT row_data::text AS d FROM app_records WHERE company_id = $1 AND collection = 'pct_machine_bom' AND deleted_at IS NULL\n"
                + "       ORDER BY sort_order NULLS LAST, record_key", me.companyId()).rows()) {
            JsonNode b;
            try { b = Json.parse(r.str("d")); } catch (Exception e) { continue; }
            String code = text(b.get("machineCode")), name = text(b.get("machineName")), part = text(b.get("partCode"));
            if (part.isEmpty() || (code.isEmpty() && name.isEmpty())) continue;
            String k = key(code.isEmpty() ? name : code, part);
            if (!have.add(k)) continue;
            double q = JsV.pf(JsV.of(b.get("qty")));
            ObjectNode o = F.objectNode();
            o.put("id", String.format("pb%05d", ++id));
            o.put("machineType", DeepDiveEngine.typeOf(text(b.get("machine"))));
            Double cap = DeepDiveEngine.capacity(name);
            if (cap == null) o.put("capacity", ""); else o.put("capacity", cap);
            o.put("modelCode", code);
            o.put("modelName", name);
            o.put("partGroup", text(b.get("group")));
            o.put("partCode", part);
            o.put("partName", text(b.get("partName")));
            o.put("qty", Double.isFinite(q) && q > 0 ? q : 1);
            o.put("date", "");
            out.add(o);
        }
        return out;
    }

    static String key(String model, String part) {
        return model.trim().toUpperCase() + "\u0000" + part.trim().toUpperCase();
    }

    static String text(JsonNode n) {
        if (n == null || n.isNull() || n.isMissingNode()) return "";
        if (n.isNumber()) return Js.numberToString(n.doubleValue());
        return Js.trim(n.isTextual() ? n.textValue() : n.toString());
    }

    // ================================================================== a file's values
    static final Pattern ISO = Pattern.compile("^(\\d{4})-(\\d{1,2})-(\\d{1,2})(?:[T ].*)?$");
    static final Pattern DMY_TXT = Pattern.compile("^(\\d{1,2})[-/ .]([A-Za-z]{3,9})[-/ .,]*(\\d{2}|\\d{4})$");
    static final Pattern DMY_NUM = Pattern.compile("^(\\d{1,2})[/.-](\\d{1,2})[/.-](\\d{4})$");

    /** A Date cell: blank, an Excel date number, 2026-04-01, 01-Apr-2026 / 1 Apr 26, 01/04/2026 -> "YYYY-MM-DD" (or "") */
    static String date(JsonNode v, int row) {
        if (v == null || v.isNull() || v.isMissingNode()) return "";
        try {
            if (v.isNumber()) {
                double n = v.doubleValue();
                if (n >= 1 && n < 2958466) return LocalDate.of(1899, 12, 30).plusDays((long) Math.floor(n)).toString();
                throw new IllegalArgumentException();
            }
            String t = Js.trim(v.asText());
            if (t.isEmpty()) return "";
            Matcher m = ISO.matcher(t);
            if (m.matches()) return LocalDate.of(Integer.parseInt(m.group(1)), Integer.parseInt(m.group(2)), Integer.parseInt(m.group(3))).toString();
            m = DMY_TXT.matcher(t);
            if (m.matches()) {
                int mo = -1;
                String w = m.group(2).substring(0, 3).toLowerCase();
                for (int i = 0; i < 12; i++) if (MON[i].toLowerCase().equals(w)) mo = i + 1;
                int y = Integer.parseInt(m.group(3));
                if (mo > 0) return LocalDate.of(y < 100 ? 2000 + y : y, mo, Integer.parseInt(m.group(1))).toString();
            }
            m = DMY_NUM.matcher(t);
            if (m.matches()) return LocalDate.of(Integer.parseInt(m.group(3)), Integer.parseInt(m.group(2)), Integer.parseInt(m.group(1))).toString();
        } catch (RuntimeException e) {
            // falls through to the message below
        }
        throw new ApiError(400, "Row " + row + ": the Date \"" + v.asText() + "\" is not a date (write it like 01-Apr-2026). Nothing was imported.");
    }

    static final Pattern NUM_UNIT = Pattern.compile("^([0-9]+(?:\\.[0-9]+)?)\\s*(?:kg|kgs)?$", Pattern.CASE_INSENSITIVE);

    /** Machine Capacity: a number of kg ("10", 10, "10 KG"), or blank -> read from the model name */
    static JsonNode capacity(JsonNode v, String modelName, int row) {
        String t = v == null || v.isNull() ? "" : (v.isNumber() ? Js.numberToString(v.doubleValue()) : Js.trim(v.asText()));
        if (t.isEmpty()) {
            Double c = DeepDiveEngine.capacity(modelName);
            return c == null ? F.textNode("") : F.numberNode(c);
        }
        Matcher m = NUM_UNIT.matcher(t);
        if (!m.matches()) throw new ApiError(400, "Row " + row + ": the Machine Capacity \"" + t + "\" is not a number of kg. Nothing was imported.");
        return F.numberNode(Double.parseDouble(m.group(1)));
    }

    static double qty(JsonNode v, int row) {
        String t = v == null || v.isNull() ? "" : (v.isNumber() ? Js.numberToString(v.doubleValue()) : Js.trim(v.asText()));
        if (t.isEmpty()) return 1;
        double d = JsV.pf(t);
        if (!Double.isFinite(d) || d <= 0) throw new ApiError(400, "Row " + row + ": the Qty \"" + t + "\" is not a quantity. Nothing was imported.");
        return d;
    }

    // ================================================================== POST /api/products/bom
    public ApiResult call(AuthUser me, JsonNode b) {
        String op = b == null || b.get("op") == null ? "" : b.get("op").asText();
        String by = WorkflowService.loginOf(me);
        return db.tx(s -> {
            ensureSeed(s, me);
            ObjectNode out = F.objectNode();
            if (op.equals("data")) {
                String st = stamp(s, me);
                out.put("stamp", st);
                JsonNode t = b.get("today");
                out.set("prices", prices(s, me, t != null && t.isTextual() && t.textValue().matches("\\d{4}-\\d{2}")
                        ? t.textValue() : java.time.YearMonth.now().toString()));
                JsonNode have = b.get("have");
                if (have != null && st.equals(have.asText())) { out.put("same", true); return ApiResult.ok(out); }
                ArrayNode a = out.putArray("rows");
                for (ObjectNode r : load(s, me).rows) a.add(r);
                return ApiResult.ok(out);
            }
            RecordsService.lockCompany(s, me);
            WorkflowService.Perm perm = WorkflowService.perm(s, me);
            switch (op) {
                case "import" -> {
                    if (!perm.uploadData()) throw new ApiError(403, "You do not have Upload Data permission -- nothing was imported.", "permission");
                    out.put("count", importRows(s, me, b.get("rows"), by));
                }
                case "pull" -> {
                    if (!perm.edit()) throw new ApiError(403, "You do not have Edit permission -- nothing was saved.", "permission");
                    Rows cur = load(s, me);
                    Set<String> have = new LinkedHashSet<>();
                    for (ObjectNode r : cur.rows) have.add(key(text(r.get("modelCode")).isEmpty() ? text(r.get("modelName")) : text(r.get("modelCode")), text(r.get("partCode"))));
                    List<ObjectNode> fresh = fromMachineBom(s, me, have, cur.maxId);
                    if (!fresh.isEmpty()) PmService.insert(s, me, COLL, fresh, cur.maxSort, by);
                    out.put("added", fresh.size());
                }
                case "delete" -> {
                    if (!perm.admin()) throw new ApiError(403, RecordsService.DELETE_ADMIN_ONLY, "workflow");
                    JsonNode ids = b.get("ids");
                    if (ids == null || !ids.isArray() || ids.size() == 0) throw new ApiError(400, "ids must list the rows to delete.");
                    List<String> keys = new ArrayList<>();
                    for (JsonNode i : ids) if (i.isTextual()) keys.add(i.textValue());
                    int n = s.query("UPDATE app_records SET deleted_at = now(), updated_by = $4 WHERE company_id = $1 AND collection = $2 AND record_key = ANY($3) AND deleted_at IS NULL",
                            me.companyId(), COLL, keys, by).rowCount();
                    if (n != keys.size()) throw new ApiError(409, "Some of those rows were changed or removed by someone else -- the latest data is shown. Nothing was deleted.", "stale");
                    out.put("deleted", n);
                }
                case "rates" -> {
                    if (!perm.admin()) throw new ApiError(403, "Only an Administrator can replace the Product BOM Data -- nothing was changed.", "workflow");
                    out.put("count", replaceWithRates(s, me, b.get("rows"), by));
                }
                default -> throw new ApiError(400, "op must be data, import, pull, delete or rates.");
            }
            out.put("ok", true);
            return ApiResult.ok(out);
        });
    }

    /** Import from Excel: the file's rows replace the table (the page sends the cells under their column keys). */
    static int importRows(Db.Session s, AuthUser me, JsonNode in, String by) throws java.sql.SQLException {
        if (in == null || !in.isArray() || in.size() == 0) throw new ApiError(400, "No data rows found below the header row. Nothing was imported.");
        Rows cur = load(s, me);
        List<ObjectNode> rows = new ArrayList<>();
        long id = cur.maxId;
        int n = 1;
        for (JsonNode x : in) {
            n++; // the file's row number (row 1 is the header)
            if (!(x instanceof ObjectNode)) throw new ApiError(400, "Row " + n + " is not a row. Nothing was imported.");
            String type = text(x.get("machineType")), code = text(x.get("modelCode")), name = text(x.get("modelName")), part = text(x.get("partCode"));
            if (type.isEmpty()) throw new ApiError(400, "Row " + n + ": Machine Type is empty. Nothing was imported.");
            if (code.isEmpty() && name.isEmpty()) throw new ApiError(400, "Row " + n + ": Model Code and Model Name are both empty. Nothing was imported.");
            if (part.isEmpty()) throw new ApiError(400, "Row " + n + ": Part Code is empty. Nothing was imported.");
            ObjectNode o = F.objectNode();
            o.put("id", String.format("pb%05d", ++id));
            o.put("machineType", DeepDiveEngine.typeOf(type));
            o.set("capacity", capacity(x.get("capacity"), name, n));
            o.put("modelCode", code);
            o.put("modelName", name);
            o.put("partGroup", text(x.get("partGroup")));
            o.put("partCode", part);
            o.put("partName", text(x.get("partName")));
            o.put("qty", qty(x.get("qty"), n));
            o.put("supplierName", text(x.get("supplierName")));   // V21: the 3 new columns
            o.put("supplierCode", text(x.get("supplierCode")));
            o.put("unit", text(x.get("unit")));
            o.put("date", date(x.get("date"), n));
            rows.add(o);
        }
        replaceAll(s, me, cur, rows, by);
        return rows.size();
    }

    /** V21 (Amit, 2026-11-25): the rows the page read from tab 8 and RM 7 replace the table. */
    static int replaceWithRates(Db.Session s, AuthUser me, JsonNode in, String by) throws java.sql.SQLException {
        if (in == null || !in.isArray() || in.size() == 0) throw new ApiError(400, "Tab 8 and RM 7 sent no rows. Nothing was changed.");
        Rows cur = load(s, me);
        List<ObjectNode> rows = new ArrayList<>();
        long id = cur.maxId;
        int n = 0;
        for (JsonNode x : in) {
            n++;
            if (!(x instanceof ObjectNode)) throw new ApiError(400, "Rate " + n + " is not a row. Nothing was changed.");
            String part = text(x.get("partCode"));
            if (part.isEmpty()) throw new ApiError(400, "Rate " + n + ": the Part / RM Code is empty. Nothing was changed.");
            JsonNode r = x.get("rate");
            ObjectNode o = F.objectNode();
            o.put("id", String.format("pb%05d", ++id));
            o.put("machineType", "");
            o.put("capacity", "");
            o.put("modelCode", "");
            o.put("modelName", "");
            o.put("partGroup", "");
            o.put("partCode", part);
            o.put("partName", text(x.get("partName")));
            o.put("qty", "");
            if (r != null && r.isNumber() && Double.isFinite(r.doubleValue())) o.put("rate", r.doubleValue()); else o.putNull("rate");
            o.put("supplierName", text(x.get("supplierName")));
            o.put("supplierCode", text(x.get("supplierCode")));
            o.put("unit", text(x.get("unit")));
            o.put("date", date(x.get("date"), n));
            rows.add(o);
        }
        replaceAll(s, me, cur, rows, by);
        return rows.size();
    }

    static void replaceAll(Db.Session s, AuthUser me, Rows cur, List<ObjectNode> rows, String by) throws java.sql.SQLException {
        List<String> gone = new ArrayList<>();
        for (ObjectNode r : cur.rows) gone.add(text(r.get("id")));
        if (!gone.isEmpty()) {
            s.query("UPDATE app_records SET deleted_at = now(), updated_by = $4 WHERE company_id = $1 AND collection = $2 AND record_key = ANY($3) AND deleted_at IS NULL",
                    me.companyId(), COLL, gone, by);
        }
        PmService.insert(s, me, COLL, rows, cur.maxSort, by);
    }
}
