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

import java.io.InputStream;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;
import java.util.regex.Pattern;

import static com.dtc.core.costing.JsV.UNDEF;
import static com.dtc.core.costing.JsV.add;
import static com.dtc.core.costing.JsV.get;
import static com.dtc.core.costing.JsV.or;
import static com.dtc.core.costing.JsV.str;
import static com.dtc.core.costing.JsV.strictEq;
import static com.dtc.core.costing.JsV.truthy;

/**
 * Stage P (Amit, 2026-10-17): Project Management's data is kept in the database and every
 * change to it is made here, in one transaction, by the same rules the page always used.
 *
 * The data: list dtc_pm_revisions (one row per cost revision, key "id") and list
 * dtc_pm_projects (the 4 sample projects of the Overview export, key "projNo"). The first
 * time a company's data is read, they are filled from what that company's page held
 * (its saved Data Management table, else the sample data plus any parts added) -- the
 * Project Status of each project is then set ONCE by the page's rule (6 Hold, 3 Closed,
 * the rest Active, picked at random) and kept: it no longer changes on every load.
 *
 * Both lists are the server's own: the page reads them with POST /api/pm/calc (op "data"), and the
 * page's sync never carries them (they are left out of /records/state and cannot be saved through
 * /records), so they take no room in the browser's storage.
 *
 * POST /api/pm/calc { op, ... } -> { stamp, ... } -- see PmEngine; op "data" { have } -> { stamp, rows,
 * projects, parts } (or { stamp, same: true } when the page already has that version).
 *
 * POST /api/pm/save { op, ... } -> { ok, ... }
 *   op "edit"         { id, field, value }       a cell of the Data Management table (Edit)
 *   op "delete"       { id }                     one revision row (Administrator)
 *   op "addRevision"  { partCode, designImpact, commodity, negotiation, toolingIncrement, remark, entryDate, entryMonth } (Edit)
 *   op "addPart"      { portfolio, ..., entryDate, entryMonth, today: { entryDate, entryMonth } } (Edit)
 *   op "import"       { rows, matchedNetChange, matchedStatus, today } replaces every row (Upload Data)
 *   op "addColumn"    { key, numeric } / "deleteColumn" { key } a column of the table (Edit)
 */
public final class PmService {
    static final JsonNodeFactory F = JsonNodeFactory.instance;
    static final String REV = PmEngine.REV;
    static final String PROJECTS = PmEngine.PROJECTS;
    static final List<String> CASCADE = List.of("designImpact", "commodity", "negotiation", "baseline", "toolingIncrement");
    static final Set<String> COMPUTED = Set.of("netChange", "running", "toolingCost");
    static final Set<String> STANDARD = Set.of("id", "portfolio", "projCode", "projName", "projStatus", "group", "partCode", "partName",
            "entryDate", "entryMonth", "benchmark", "bmValue", "baseline", "designRev", "capexRev", "designImpact", "commodity",
            "negotiation", "netChange", "running", "toolingIncrement", "toolingCost", "reason");
    static final Pattern COLUMN_KEY = Pattern.compile("^[A-Za-z][A-Za-z0-9]*$");
    static final String[] MONTH = {"Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec"};

    /** The two lists, kept by the server only. */
    public static final Set<String> SERVER_ONLY = Set.of(REV, PROJECTS);
    public static final String SERVER_ONLY_ERROR = "Project Management data is changed only through its own screens -- nothing was saved.";

    private final Db db;

    public PmService(Db db) {
        this.db = db;
    }

    // ================================================================== POST /api/pm/calc
    /** The company's rows at one version (stamp), with the part summary rows worked out from them. */
    record Snap(String stamp, ArrayNode rows, ArrayNode projects, ArrayNode parts) {}
    private static final Map<String, Snap> CACHE = new java.util.concurrent.ConcurrentHashMap<>();

    static String stamp(Db.Session s, AuthUser me, boolean any) throws java.sql.SQLException {
        Db.Row r = s.query("SELECT count(*)::int AS a, (count(*) FILTER (WHERE deleted_at IS NULL))::int AS n, COALESCE(max(change_seq), 0)::text AS m\n"
                + "  FROM app_records WHERE company_id = $1 AND collection IN ('" + REV + "', '" + PROJECTS + "')", me.companyId()).first();
        if (any && ((Number) r.get("a")).intValue() == 0) return null;
        return r.get("n") + ":" + r.str("m");
    }

    static Snap snapshot(Db.Session s, AuthUser me) throws java.sql.SQLException {
        String st = stamp(s, me, true);
        if (st == null) {
            RecordsService.lockCompany(s, me);
            ensureSeed(s, me);
            st = stamp(s, me, false);
        }
        String company = Js.string(me.companyId());
        Snap c = CACHE.get(company);
        if (c != null && c.stamp().equals(st)) return c;
        ArrayNode rows = F.arrayNode();
        for (ObjectNode r : load(s, me).rows) rows.add(r);
        ArrayNode projects = F.arrayNode();
        for (Db.Row r : s.query("SELECT row_data::text AS d FROM app_records WHERE company_id = $1 AND collection = $2 AND deleted_at IS NULL\n"
                + "       ORDER BY sort_order NULLS LAST, record_key", me.companyId(), PROJECTS).rows()) {
            try { projects.add(Json.parse(r.str("d"))); } catch (Exception e) { projects.add(F.nullNode()); }
        }
        c = new Snap(st, rows, projects, PmEngine.parts(rows));
        CACHE.put(company, c);
        return c;
    }

    public ApiResult calc(AuthUser me, JsonNode b) {
        String op = b == null ? "" : val(b, "op");
        return db.tx(s -> {
            Snap snap = snapshot(s, me);
            ObjectNode out = F.objectNode();
            out.put("stamp", snap.stamp());
            if (op.equals("data")) {
                if (snap.stamp().equals(val(b, "have"))) out.put("same", true);
                else { out.set("rows", snap.rows()); out.set("projects", snap.projects()); out.set("parts", snap.parts()); }
            } else {
                try {
                    PmEngine.calc(op, b, snap.rows(), snap.projects(), snap.parts(), out);
                } catch (RuntimeException e) {
                    if (e instanceof ApiError) throw e;
                    out = F.objectNode();
                    out.put("stamp", snap.stamp());
                    out.put("error", "the project figures cannot be worked out from this data");
                }
            }
            out.put("stage", "P-project-management");
            return ApiResult.ok(out);
        });
    }

    // ================================================================== first use: the data into the database
    private static volatile JsonNode seed;

    static JsonNode seed() {
        if (seed == null) {
            try (InputStream in = PmService.class.getResourceAsStream("/costing/pm_seed.json")) {
                seed = Json.parse(new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8));
            } catch (Exception e) {
                throw new IllegalStateException("costing/pm_seed.json missing", e);
            }
        }
        return seed;
    }

    /**
     * Fills the two lists the first time (never again once there is a row, even a deleted one).
     * Called inside the company's transaction, under its lock.
     */
    public static void ensureSeed(Db.Session s, AuthUser me) throws java.sql.SQLException {
        if (s.query("SELECT 1 AS x FROM app_records WHERE company_id = $1 AND collection = $2 LIMIT 1", me.companyId(), REV).first() == null) {
            ArrayNode rows = null;
            JsonNode imported = doc(s, me, "dtc_pm_imported_data");
            if (imported instanceof ArrayNode a && a.size() > 0) rows = a;
            if (rows == null) {
                rows = ((ArrayNode) seed().get("REV")).deepCopy();
                JsonNode custom = doc(s, me, "dtc_pm_custom_parts");
                if (custom instanceof ArrayNode c && c.size() > 0) rows.addAll(c);
            }
            List<ObjectNode> list = new ArrayList<>();
            for (JsonNode r : rows) list.add(r instanceof ObjectNode o ? o.deepCopy() : F.objectNode());
            assignStatus(list);
            List<ObjectNode> out = new ArrayList<>();
            int n = 0;
            for (ObjectNode r : list) out.add(withId(String.format("pm%05d", ++n), r));
            insert(s, me, REV, out, 0, "system");
        }
        if (s.query("SELECT 1 AS x FROM app_records WHERE company_id = $1 AND collection = $2 LIMIT 1", me.companyId(), PROJECTS).first() == null) {
            List<ObjectNode> ps = new ArrayList<>();
            for (JsonNode p : seed().get("PROJECTS")) ps.add((ObjectNode) p.deepCopy());
            List<String> keys = new ArrayList<>();
            for (ObjectNode p : ps) keys.add(str(get(p, "projNo")));
            insertKeyed(s, me, PROJECTS, ps, keys, 0, "system");
        }
    }

    /** assignProjectStatus(): every project once -- 6 Hold, 3 Closed, the rest Active, at random. */
    static void assignStatus(List<ObjectNode> rows) {
        List<String> projCodes = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        for (ObjectNode r : rows) {
            String k = str(get(r, "projCode"));
            if (seen.add(k)) projCodes.add(k);
        }
        List<String> sh = new ArrayList<>(projCodes);
        ThreadLocalRandom rnd = ThreadLocalRandom.current();
        for (int i = sh.size() - 1; i > 0; i--) {
            int j = rnd.nextInt(i + 1);
            String t = sh.get(i); sh.set(i, sh.get(j)); sh.set(j, t);
        }
        int hold = Math.min(6, sh.size());
        int closed = Math.min(3, Math.max(0, sh.size() - hold));
        Map<String, String> statusOf = new HashMap<>();
        for (int i = 0; i < sh.size(); i++) statusOf.put(sh.get(i), i < hold ? "Hold" : (i < hold + closed ? "Closed" : "Active"));
        for (ObjectNode r : rows) r.put("projStatus", statusOf.get(str(get(r, "projCode"))));
    }

    /** The row with its id first. */
    static ObjectNode withId(String id, ObjectNode r) {
        ObjectNode o = F.objectNode();
        o.put("id", id);
        r.fields().forEachRemaining(e -> { if (!e.getKey().equals("id")) o.set(e.getKey(), e.getValue()); });
        return o;
    }

    static JsonNode doc(Db.Session s, AuthUser me, String key) throws java.sql.SQLException {
        Db.Row r = s.query("SELECT row_data->>'raw' AS raw FROM app_records WHERE company_id = $1 AND collection = '__doc__' AND record_key = $2 AND deleted_at IS NULL",
                me.companyId(), key).first();
        if (r == null || r.get("raw") == null) return null;
        try { return Json.parse(r.str("raw")); } catch (Exception e) { return null; }
    }

    // ================================================================== writing
    /** New rows after the list (sort order from after + 1), in one statement. */
    static List<Object> insert(Db.Session s, AuthUser me, String coll, List<ObjectNode> rows, long after, String by) throws java.sql.SQLException {
        List<String> keys = new ArrayList<>();
        for (ObjectNode r : rows) keys.add(str(get(r, "id")));
        return insertKeyed(s, me, coll, rows, keys, after, by);
    }

    static List<Object> insertKeyed(Db.Session s, AuthUser me, String coll, List<ObjectNode> rows, List<String> keys, long after, String by) throws java.sql.SQLException {
        List<Object> changes = new ArrayList<>();
        if (rows.isEmpty()) return changes;
        StringBuilder sb = new StringBuilder("[");
        List<String> texts = new ArrayList<>();
        for (int i = 0; i < rows.size(); i++) {
            String t = Js.stringify(rows.get(i));
            texts.add(t);
            if (i > 0) sb.append(',');
            sb.append("{\"k\":");
            sb.append(Js.stringify(F.textNode(keys.get(i))));
            sb.append(",\"o\":").append(after + i + 1).append(",\"d\":").append(t).append('}');
        }
        sb.append(']');
        Map<String, Integer> ver = new HashMap<>();
        for (Db.Row r : s.query("INSERT INTO app_records (company_id, collection, record_key, row_data, updated_by, sort_order)\n"
                + "SELECT $1, $2, x->>'k', x->'d', $4, (x->>'o')::int FROM json_array_elements($3::json) AS x\n"
                + "ON CONFLICT (company_id, collection, record_key) DO UPDATE SET\n"
                + "  row_data = EXCLUDED.row_data, deleted_at = NULL, updated_by = EXCLUDED.updated_by, sort_order = EXCLUDED.sort_order\n"
                + "RETURNING record_key, version::int AS version", me.companyId(), coll, sb.toString(), by).rows()) {
            ver.put(r.str("record_key"), ((Number) r.get("version")).intValue());
        }
        for (int i = 0; i < rows.size(); i++) changes.add(change(coll, keys.get(i), texts.get(i), ver.getOrDefault(keys.get(i), 1)));
        return changes;
    }

    static Map<String, Object> change(String coll, String key, String text, int version) {
        Map<String, Object> c = new LinkedHashMap<>();
        c.put("collection", coll);
        c.put("key", key);
        c.put("data", new Db.PgJson("json", text));
        c.put("version", version);
        return c;
    }

    /** The company's list as it stands, with each row's saved text. */
    static final class State {
        final List<ObjectNode> rows = new ArrayList<>();
        final Map<String, String> before = new LinkedHashMap<>();
        long maxSort;
        long maxId;
    }

    static State load(Db.Session s, AuthUser me) throws java.sql.SQLException {
        State st = new State();
        for (Db.Row r : s.query("SELECT record_key, row_data::text AS d FROM app_records WHERE company_id = $1 AND collection = $2 AND deleted_at IS NULL\n"
                + "       ORDER BY sort_order NULLS LAST, record_key", me.companyId(), REV).rows()) {
            JsonNode d;
            try { d = Json.parse(r.str("d")); } catch (Exception e) { d = null; }
            ObjectNode o = d instanceof ObjectNode x ? x : F.objectNode();
            if (!o.has("id")) o = withId(r.str("record_key"), o);
            st.rows.add(o);
            st.before.put(r.str("record_key"), r.str("d"));
        }
        Db.Row m = s.query("SELECT COALESCE(MAX(sort_order), 0)::float8 AS m,\n"
                + "       COALESCE(MAX(CASE WHEN record_key ~ '^pm[0-9]{1,15}$' THEN substring(record_key from 3)::bigint END), 0)::float8 AS i\n"
                + "  FROM app_records WHERE company_id = $1 AND collection = $2", me.companyId(), REV).first();
        st.maxSort = (long) ((Number) m.get("m")).doubleValue();
        st.maxId = (long) ((Number) m.get("i")).doubleValue();
        return st;
    }

    /** Saves the rows that changed, adds the new ones after the list, marks the removed ones deleted. */
    static List<Object> store(Db.Session s, AuthUser me, State st, String by) throws java.sql.SQLException {
        List<Object> changes = new ArrayList<>();
        Set<String> live = new LinkedHashSet<>();
        List<ObjectNode> fresh = new ArrayList<>();
        StringBuilder upd = new StringBuilder("[");
        List<String> updKeys = new ArrayList<>(), updTexts = new ArrayList<>();
        for (ObjectNode r : st.rows) {
            String k = str(get(r, "id"));
            live.add(k);
            String old = st.before.get(k);
            if (old == null) { fresh.add(r); continue; }
            String t = Js.stringify(r);
            if (t.equals(old)) continue;
            if (!updKeys.isEmpty()) upd.append(',');
            upd.append("{\"k\":").append(Js.stringify(F.textNode(k))).append(",\"d\":").append(t).append('}');
            updKeys.add(k);
            updTexts.add(t);
        }
        upd.append(']');
        List<String> gone = new ArrayList<>();
        for (String k : st.before.keySet()) if (!live.contains(k)) gone.add(k);
        if (!gone.isEmpty()) {
            s.query("UPDATE app_records SET deleted_at = now(), updated_by = $4 WHERE company_id = $1 AND collection = $2 AND record_key = ANY($3) AND deleted_at IS NULL",
                    me.companyId(), REV, gone, by);
            for (String k : gone) {
                Map<String, Object> c = new LinkedHashMap<>();
                c.put("collection", REV); c.put("key", k); c.put("deleted", true); c.put("version", 0);
                changes.add(c);
            }
        }
        if (!updKeys.isEmpty()) {
            Map<String, Integer> ver = new HashMap<>();
            for (Db.Row r : s.query("UPDATE app_records a SET row_data = x.d, updated_by = $4\n"
                    + "  FROM (SELECT e->>'k' AS k, e->'d' AS d FROM json_array_elements($3::json) AS e) AS x\n"
                    + " WHERE a.company_id = $1 AND a.collection = $2 AND a.record_key = x.k\n"
                    + "RETURNING a.record_key, a.version::int AS version", me.companyId(), REV, upd.toString(), by).rows()) {
                ver.put(r.str("record_key"), ((Number) r.get("version")).intValue());
            }
            for (int i = 0; i < updKeys.size(); i++) changes.add(change(REV, updKeys.get(i), updTexts.get(i), ver.getOrDefault(updKeys.get(i), 1)));
        }
        changes.addAll(insert(s, me, REV, fresh, st.maxSort, by));
        return changes;
    }

    // ================================================================== the rules of the page
    /** dmRecalcPartCascade(partCode): Net Change, Running Cost and Tooling Cost down the part's rows. */
    static void cascade(List<ObjectNode> rows, Object partCode) {
        Object prevRunning = null, prevTooling = null;
        int idx = 0;
        for (ObjectNode r : rows) {
            if (!strictEq(get(r, "partCode"), partCode)) continue;
            Object net = add(add(or(get(r, "designImpact"), 0.0), or(get(r, "commodity"), 0.0)), or(get(r, "negotiation"), 0.0));
            r.set("netChange", JsV.toNode(net));
            if (idx == 0) {
                prevRunning = add(or(get(r, "baseline"), 0.0), get(r, "netChange"));
                prevTooling = or(get(r, "toolingIncrement"), 0.0);
            } else {
                prevRunning = add(prevRunning, get(r, "netChange"));
                prevTooling = add(prevTooling, or(get(r, "toolingIncrement"), 0.0));
            }
            r.set("running", JsV.toNode(prevRunning));
            r.set("toolingCost", JsV.toNode(prevTooling));
            idx++;
        }
    }

    static ObjectNode find(List<ObjectNode> rows, Object id) {
        for (ObjectNode r : rows) if (strictEq(get(r, "id"), id)) return r;
        return null;
    }

    /** el.value.trim() of a form field */
    static String val(JsonNode b, String k) {
        Object v = get(b, k);
        return JsV.nullish(v) ? "" : Js.trim(str(v));
    }

    /** parseFloat(el.value), 0 when it is not a number */
    static double num(JsonNode b, String k) {
        double d = JsV.pf(val(b, k));
        return Double.isNaN(d) ? 0 : d;
    }

    static String today(JsonNode b, String k) {
        String v = val(b == null ? null : b, k);
        if (!v.isEmpty()) return v;
        LocalDate d = LocalDate.now();
        String yy = String.valueOf(d.getYear()).substring(2);
        return k.equals("entryDate") ? String.format("%02d-%s-%s", d.getDayOfMonth(), MONTH[d.getMonthValue() - 1], yy) : MONTH[d.getMonthValue() - 1] + "-" + yy;
    }

    static void putV(ObjectNode o, String k, Object v) {
        if (v == UNDEF) return; // JSON leaves undefined out
        o.set(k, JsV.toNode(v));
    }

    static final String NOT_FOUND = "That row was changed or removed by someone else -- the latest data is shown. Nothing was saved.";

    // ================================================================== POST /api/pm/save
    public ApiResult save(AuthUser me, JsonNode b) {
        String op = b == null ? "" : val(b, "op");
        String by = WorkflowService.loginOf(me);
        return db.tx(s -> {
            RecordsService.lockCompany(s, me);
            ensureSeed(s, me);
            WorkflowService.Perm perm = WorkflowService.perm(s, me);
            boolean importing = op.equals("import");
            if (importing ? !perm.uploadData() : !perm.edit()) {
                throw new ApiError(403, importing ? "You do not have Upload Data permission -- nothing was imported."
                        : "You do not have Edit permission -- nothing was saved.", "permission");
            }
            State st = load(s, me);
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("ok", true);
            switch (op) {
                case "edit" -> edit(st, b, out);
                case "delete" -> {
                    if (!perm.admin()) throw new ApiError(403, RecordsService.DELETE_ADMIN_ONLY, "workflow");
                    ObjectNode row = find(st.rows, get(b, "id"));
                    if (row == null) throw new ApiError(409, NOT_FOUND, "stale");
                    Object partCode = get(row, "partCode");
                    st.rows.remove(row);
                    cascade(st.rows, partCode);
                    out.put("capexRev", JsV.toNode(get(row, "capexRev")));
                }
                case "addRevision" -> addRevision(st, b, out);
                case "addPart" -> addPart(st, b, out);
                case "import" -> importRows(st, b, out);
                case "addColumn", "deleteColumn" -> column(st, b, op.equals("addColumn"));
                default -> throw new ApiError(400, "op must be edit, delete, addRevision, addPart, import, addColumn or deleteColumn.");
            }
            List<Object> saved = store(s, me, st, by);
            out.put("saved", saved.size());
            return ApiResult.ok(out);
        });
    }

    /** dmCellEdited: the new value; a cost figure re-runs the part's cascade; a status is the project's. */
    static void edit(State st, JsonNode b, Map<String, Object> out) {
        String field = val(b, "field");
        if (field.isEmpty() || field.equals("id") || COMPUTED.contains(field)) throw new ApiError(400, "That column is worked out from the others and cannot be typed in.");
        ObjectNode row = find(st.rows, get(b, "id"));
        if (row == null) throw new ApiError(409, NOT_FOUND, "stale");
        JsonNode value = b.get("value");
        if (value == null || !(value.isTextual() || value.isNumber())) throw new ApiError(400, "value must be text or a number.");
        Object partCode = get(row, "partCode");
        if (field.equals("projStatus")) {
            // Project Status belongs to the project (Amit, 2026-10-17: stored per project): every row of it
            Object proj = get(row, "projCode");
            for (ObjectNode r : st.rows) if (strictEq(get(r, "projCode"), proj)) r.set(field, value.deepCopy());
        } else {
            row.set(field, value.deepCopy());
        }
        if (CASCADE.contains(field)) cascade(st.rows, partCode);
        out.put("capexRev", JsV.toNode(get(row, "capexRev")));
        out.put("partCode", JsV.toNode(partCode));
    }

    /** dmSaveNewRevision: the next cost revision of a part, after its last one. */
    static void addRevision(State st, JsonNode b, Map<String, Object> out) {
        Object partCode = get(b, "partCode");
        ArrayNode arr = F.arrayNode();
        st.rows.forEach(arr::add);
        int li = PmEngine.lastIndex(arr, partCode);
        if (li < 0) throw new ApiError(409, NOT_FOUND, "stale");
        ObjectNode last = st.rows.get(li);
        double designImpact = num(b, "designImpact"), commodity = num(b, "commodity"), negotiation = num(b, "negotiation"), toolingIncrement = num(b, "toolingIncrement");
        double netChange = designImpact + commodity + negotiation;
        boolean designChanged = designImpact != 0;
        String nextCapexRev = PmEngine.nextRevNumber(get(last, "capexRev"));
        Object newDesignRev = designChanged ? PmEngine.nextRevNumber(get(last, "designRev")) : get(last, "designRev");
        List<String> reasonParts = new ArrayList<>();
        if (designChanged) reasonParts.add("Design Change");
        if (commodity != 0) reasonParts.add("Commodity & Forex Movement");
        if (negotiation != 0) reasonParts.add("Negotiation Impact");
        String remark = val(b, "remark");
        String reason = (reasonParts.isEmpty() ? "Revision update;" : String.join("; ", reasonParts) + ";") + (remark.isEmpty() ? "" : " " + remark);
        ObjectNode n = F.objectNode();
        n.put("id", String.format("pm%05d", ++st.maxId));
        for (String k : List.of("portfolio", "projCode", "projName", "group", "partCode", "partName", "projStatus")) putV(n, k, get(last, k));
        n.put("entryDate", today(b, "entryDate"));
        n.put("entryMonth", today(b, "entryMonth"));
        putV(n, "benchmark", get(last, "benchmark"));
        putV(n, "bmValue", get(last, "bmValue"));
        putV(n, "baseline", get(last, "baseline"));
        putV(n, "designRev", newDesignRev);
        n.put("capexRev", nextCapexRev);
        putV(n, "designImpact", designImpact);
        putV(n, "commodity", commodity);
        putV(n, "negotiation", negotiation);
        putV(n, "netChange", netChange);
        putV(n, "running", add(get(last, "running"), netChange));
        putV(n, "toolingIncrement", toolingIncrement);
        putV(n, "toolingCost", add(get(last, "toolingCost"), toolingIncrement));
        n.put("reason", Js.trim(reason));
        st.rows.add(n);
        cascade(st.rows, partCode);
        out.put("capexRev", nextCapexRev);
        out.put("running", JsV.toNode(get(n, "running")));
    }

    /** dmSaveNewPart: a new part (or a further revision typed in by hand). */
    static void addPart(State st, JsonNode b, Map<String, Object> out) {
        String portfolio = val(b, "portfolio"), projCode = val(b, "projCode"), projName = val(b, "projName"),
                group = val(b, "group"), partCode = val(b, "partCode"), partName = val(b, "partName");
        List<String> missing = new ArrayList<>();
        if (portfolio.isEmpty()) missing.add("Product Portfolio");
        if (projCode.isEmpty()) missing.add("Project Code");
        if (projName.isEmpty()) missing.add("Project Name");
        if (group.isEmpty()) missing.add("Group Category");
        if (partCode.isEmpty()) missing.add("Part Code");
        if (partName.isEmpty()) missing.add("Part Name");
        if (!missing.isEmpty()) throw new ApiError(400, "Please fill in: " + String.join(", ", missing));
        List<ObjectNode> existing = new ArrayList<>();
        for (ObjectNode r : st.rows) if (strictEq(get(r, "partCode"), partCode)) existing.add(r);
        if (!existing.isEmpty() && val(b, "designRev").isEmpty() && val(b, "capexRev").isEmpty()) {
            throw new ApiError(400, "Part Code \"" + partCode + "\" already has revisions — set a Design Rev / CapEx Rev to add another revision, or use a unique Part Code for a new part.");
        }
        double baseline = num(b, "baseline"), designImpact = num(b, "designImpact"), commodity = num(b, "commodity"),
                negotiation = num(b, "negotiation"), toolingIncrement = num(b, "tooling");
        double running = baseline + designImpact + commodity + negotiation;
        double netChange = designImpact + commodity + negotiation;
        Object priorTooling = existing.isEmpty() ? 0.0 : get(existing.get(existing.size() - 1), "toolingCost");
        // a project that has parts keeps its status; a new project starts Active
        ObjectNode projRow = null;
        for (ObjectNode r : st.rows) if (strictEq(get(r, "projCode"), projCode)) { projRow = r; break; }
        Object projStatus = projRow != null ? get(projRow, "projStatus") : "Active";
        ObjectNode n = F.objectNode();
        n.put("id", String.format("pm%05d", ++st.maxId));
        n.put("portfolio", portfolio); n.put("projCode", projCode); n.put("projName", projName); n.put("group", group);
        n.put("partCode", partCode); n.put("partName", partName);
        putV(n, "projStatus", projStatus);
        putV(n, "baseline", existing.isEmpty() ? (Object) baseline : get(existing.get(0), "baseline"));
        n.put("designRev", val(b, "designRev").isEmpty() ? "Rev.00" : val(b, "designRev"));
        n.put("capexRev", val(b, "capexRev").isEmpty() ? "CR.00" : val(b, "capexRev"));
        putV(n, "designImpact", designImpact);
        putV(n, "commodity", commodity);
        putV(n, "negotiation", negotiation);
        putV(n, "netChange", netChange);
        putV(n, "running", existing.isEmpty() ? (Object) running : add(get(existing.get(existing.size() - 1), "running"), netChange));
        putV(n, "toolingIncrement", toolingIncrement);
        putV(n, "toolingCost", add(priorTooling, toolingIncrement));
        n.put("reason", val(b, "reason").isEmpty() ? (existing.isEmpty() ? PmEngine.BASELINE_REASON : "Added via Data Management") : val(b, "reason"));
        if (!val(b, "entryDate").isEmpty() && !val(b, "entryMonth").isEmpty()) {
            n.put("entryDate", val(b, "entryDate"));
            n.put("entryMonth", val(b, "entryMonth"));
        } else {
            n.put("entryDate", today(b.get("today"), "entryDate"));
            n.put("entryMonth", today(b.get("today"), "entryMonth"));
        }
        st.rows.add(n);
        out.put("capexRev", n.get("capexRev").textValue());
    }

    /** dmImportExcelFile: the file's rows replace every row of the table. */
    static void importRows(State st, JsonNode b, Map<String, Object> out) {
        JsonNode in = b.get("rows");
        if (in == null || !in.isArray() || in.size() == 0) throw new ApiError(400, "No data rows found below the header row.");
        boolean matchedNet = truthy(get(b, "matchedNetChange")), matchedStatus = truthy(get(b, "matchedStatus"));
        JsonNode today = b.get("today");
        List<ObjectNode> rows = new ArrayList<>();
        for (JsonNode x : in) {
            if (!(x instanceof ObjectNode o0)) throw new ApiError(400, "Every row must be an object.");
            ObjectNode o = o0.deepCopy();
            o.remove("id");
            if (!matchedNet) o.set("netChange", JsV.toNode(add(add(or(get(o, "designImpact"), 0.0), or(get(o, "commodity"), 0.0)), or(get(o, "negotiation"), 0.0))));
            if (!truthy(get(o, "designRev"))) o.put("designRev", "Rev.00");
            if (!truthy(get(o, "entryDate")) || !truthy(get(o, "entryMonth"))) {
                if (!truthy(get(o, "entryDate"))) o.put("entryDate", today(today, "entryDate"));
                if (!truthy(get(o, "entryMonth"))) o.put("entryMonth", today(today, "entryMonth"));
            }
            rows.add(o);
        }
        // no Project Status column in the file: the page's rule, once, kept from now on
        if (!matchedStatus) assignStatus(rows);
        st.rows.clear();
        for (ObjectNode o : rows) st.rows.add(withId(String.format("pm%05d", ++st.maxId), o));
        out.put("count", rows.size());
    }

    /** Add Column (every row gets an empty value) / Delete Column (a column added that way). */
    static void column(State st, JsonNode b, boolean adding) {
        String key = val(b, "key");
        if (!COLUMN_KEY.matcher(key).matches() || STANDARD.contains(key)) throw new ApiError(400, "That column cannot be " + (adding ? "added" : "deleted") + ".");
        boolean numeric = truthy(get(b, "numeric"));
        for (ObjectNode r : st.rows) {
            if (adding) { if (!r.has(key)) { if (numeric) r.put(key, 0); else r.put(key, ""); } }
            else r.remove(key);
        }
    }
}
