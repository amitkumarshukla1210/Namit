package com.dtc.core;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static com.dtc.core.Js.get;

/**
 * Stage M1 -- the numbers the app hands out, issued by the server (2026-10-17).
 *
 * The page used to count them itself ("the last one + 1"), so two people creating one at the
 * same moment got the same number. Now the server issues them, one after another under the
 * company lock, and remembers the last one it issued (table workflow_counters) -- so a number
 * handed to one browser is never handed to another, even before that browser has saved.
 *
 *   POST /api/workflow/number  { kind, scope, reserve, count }
 *     kind  "priceRev"  Price Revision number of an RM code        (scope = the RM code / costing key)
 *           "costRev"   Cost Revision number of an RM code         (scope = the RM code / costing key)
 *           "rmShort"   RM short code number (RM1, RM2, ...)       (scope ignored)
 *           "rfq"       RFQ number (RFQ0001, ...)                  (scope = the prefix, "RFQ")
 *     reserve false: the number that would come next (to show it), nothing is kept
 *             true:  the number is issued -- never handed out again
 *     count   how many consecutive numbers to issue (RM short codes for several new materials)
 *     atLeast the number this page expects (never issues less -- a page may hold a revision not saved yet)
 *   -> { number, count }     the first number; the rest follow it
 *
 * "Next" = the highest of (what the saved data already holds, what was last issued) + 1, so it
 * agrees with the page's own rule and with numbers saved before Stage M. A revision / RFQ number
 * issued but not saved within 15 minutes is free again; an RM short code never is.
 */
public final class NumberService {
    private static final Pattern RM_SHORT = Pattern.compile("^RM(\\d+)", Pattern.CASE_INSENSITIVE);
    private static final Pattern RFQ = Pattern.compile("^([A-Z]+)(\\d{4,})$");
    private final Db db;

    public NumberService(Db db) {
        this.db = db;
    }

    private static String text(JsonNode v) {
        return v == null || v.isNull() || v.isMissingNode() ? "" : (v.isTextual() ? v.textValue() : Js.string(v));
    }

    public ApiResult number(AuthUser me, JsonNode b) {
        String kind = text(get(b, "kind"));
        String scope = text(get(b, "scope"));
        boolean reserve = Js.truthy(get(b, "reserve"));
        int count = Js.present(get(b, "count")) && !get(b, "count").isNull() ? (int) Js.toNumber(get(b, "count")) : 1;
        if (count < 1 || count > 1000) throw new ApiError(400, "count must be 1 to 1000.");
        if (!java.util.List.of("priceRev", "costRev", "rmShort", "rfq").contains(kind)) {
            throw new ApiError(400, "kind must be priceRev, costRev, rmShort or rfq.");
        }
        if ((kind.equals("priceRev") || kind.equals("costRev")) && scope.isEmpty()) throw new ApiError(400, "Which RM code? scope is missing.");
        final String pre = kind.equals("rfq") ? (scope.isEmpty() ? "RFQ" : scope.toUpperCase(java.util.Locale.ROOT)) : scope;
        return db.tx(s -> {
            RecordsService.lockCompany(s, me);
            long existing = highestSaved(s, me, kind, pre);
            String name = kind + ":" + (kind.equals("rmShort") ? "" : pre);
            Db.Row c = s.query("SELECT value::float8 AS v, (updated_at > now() - interval '15 minutes') AS recent FROM workflow_counters WHERE company_id = $1 AND name = $2 FOR UPDATE",
                    me.companyId(), name).first();
            // An RM short code is never issued twice (a certificate number carries it). A revision or RFQ
            // number handed out lately is kept for whoever took it; one not used within 15 minutes (the
            // draft was deleted, the submit was refused) may be issued again -- as the page always did.
            boolean keep = c != null && (kind.equals("rmShort") || Boolean.TRUE.equals(c.get("recent")));
            long issued = keep ? (long) ((Number) c.get("v")).doubleValue() : Long.MIN_VALUE;
            // the first Price / Cost Revision of an RM code is number 0 (Rev.00); RM / RFQ numbers start at 1
            long floor = kind.equals("priceRev") || kind.equals("costRev") ? -1 : 0;
            long next = Math.max(Math.max(existing, issued), floor) + 1;
            JsonNode al = get(b, "atLeast");
            if (Js.present(al) && !al.isNull() && al.isNumber()) next = Math.max(next, (long) al.doubleValue());
            if (reserve) {
                long last = next + count - 1;
                if (c == null) {
                    s.query("INSERT INTO workflow_counters (company_id, name, value) VALUES ($1, $2, $3)", me.companyId(), name, last);
                } else {
                    s.query("UPDATE workflow_counters SET value = $3, updated_at = now() WHERE company_id = $1 AND name = $2", me.companyId(), name, last);
                }
            }
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("number", (int) next); // a JSON number (a Long would go out as text)
            out.put("count", reserve ? count : 0);
            if (kind.equals("rfq")) out.put("text", pre + String.format("%04d", next));
            if (kind.equals("rmShort")) out.put("text", "RM" + next);
            return ApiResult.ok(out);
        });
    }

    /** The highest number the saved data already holds (-1 / 0 when none). */
    private static long highestSaved(Db.Session s, AuthUser me, String kind, String scope) throws java.sql.SQLException {
        long max = kind.equals("priceRev") || kind.equals("costRev") ? -1 : 0;
        String coll = switch (kind) {
            case "priceRev" -> "rmt_price_revisions";
            case "costRev" -> "rmt_master_costings";
            case "rmShort" -> "rmt_material_master";
            default -> "pct_rfq_cost";
        };
        for (Db.Row r : s.query("SELECT row_data::text AS d FROM app_records WHERE company_id = $1 AND collection = $2 AND deleted_at IS NULL",
                me.companyId(), coll).rows()) {
            JsonNode d;
            try { d = Json.parse(r.str("d")); } catch (Exception e) { continue; }
            switch (kind) {
                case "priceRev", "costRev" -> {
                    JsonNode rm = d.get("rmCode");
                    if (rm == null || !rm.isTextual() || !rm.textValue().equals(scope)) continue;
                    JsonNode n = d.get(kind.equals("priceRev") ? "priceRevisionNumber" : "revisionNumber");
                    if (n != null && n.isNumber()) max = Math.max(max, (long) n.doubleValue());
                }
                case "rmShort" -> {
                    Matcher m = RM_SHORT.matcher(text(d.get("rmShortCode")));
                    if (m.find()) {
                        try { max = Math.max(max, Long.parseLong(m.group(1))); } catch (NumberFormatException ignored) { /* too long */ }
                    }
                }
                default -> {
                    Matcher m = RFQ.matcher(text(d.get("rfqNumber")).trim().toUpperCase(java.util.Locale.ROOT));
                    if (m.find() && m.group(1).equals(scope)) {
                        try { max = Math.max(max, Long.parseLong(m.group(2))); } catch (NumberFormatException ignored) { /* too long */ }
                    }
                }
            }
        }
        return max;
    }
}
