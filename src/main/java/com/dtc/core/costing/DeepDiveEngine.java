package com.dtc.core.costing;

import com.dtc.core.Js;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static com.dtc.core.costing.JsV.get;
import static com.dtc.core.costing.JsV.nullish;
import static com.dtc.core.costing.JsV.str;
import static com.dtc.core.costing.JsV.strictEq;
import static com.dtc.core.costing.JsV.truthy;

/**
 * Stage Q (Amit, 2026-10-17): the three "Deep Dive" charts of the product pages (Front Load,
 * Top Load, Air Conditioner, Refrigerator). They used to read an Excel workbook that is no longer
 * loaded; now the server builds their monthly series from the data the app keeps in the database:
 *
 *   rm     Raw Material Price Trend -- Market: the Reference Data monthly rates (Material Rate
 *          History); Actual: the approved RM price in force each month for every costing line
 *          (the same carried-forward price as "8. BOM Cost"); forex: Forex History.
 *   parts  Part Price Movement -- every approved part price (Part Approvals), the price in force
 *          each month, per part and supplier; group from the Machine BOM (else SAP data).
 *   cvp    Capacity vs Price -- a model's price is its BOM cost each month from Product BOM Data
 *          (Qty x the approved part price in force, each part from its BOM effective date on;
 *          parts with no approved price yet are left out and counted); a capacity line is the
 *          average of that capacity's models; the capacity is the row's Machine Capacity, else
 *          read from the model name (SERENA 7012 = 7 kg, ELENA 6510 = 6.5 kg, TL801 = 8 kg,
 *          WDR 11/7/3 = 11 kg).
 *
 * Months are "YYYY-MM", from the first month with data to today's month (or the last month with
 * data, when later).
 */
public final class DeepDiveEngine {
    private DeepDiveEngine() {}

    static final JsonNodeFactory F = JsonNodeFactory.instance;
    static final List<String> MON = List.of("Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec");
    static final Pattern MONTH = Pattern.compile("^\\d{4}-\\d{2}$");

    public static ObjectNode build(RefData ref, JsonNode sapData, JsonNode productBom, String today) {
        ObjectNode out = F.objectNode();
        out.set("rm", rm(ref, today));
        out.set("fx", fx(ref));
        Parts parts = parts(ref, sapData, productBom, today);
        out.set("parts", parts.json);
        out.set("cvp", cvp(productBom, parts, today));
        return out;
    }

    // ------------------------------------------------------------------ months
    /** "Jan-2024" / "Jan-24" -> "2024-01" (null when it is not a month) */
    static String monthOf(String label) {
        if (label == null) return null;
        String[] p = label.trim().split("-");
        if (p.length != 2) return null;
        int m = MON.indexOf(p[0].length() >= 3 ? p[0].substring(0, 3) : p[0]);
        if (m < 0) return null;
        String y = p[1].trim();
        if (!y.matches("\\d{2}|\\d{4}")) return null;
        if (y.length() == 2) y = "20" + y;
        return y + "-" + (m < 9 ? "0" : "") + (m + 1);
    }

    static String next(String ym) {
        int y = Integer.parseInt(ym.substring(0, 4)), m = Integer.parseInt(ym.substring(5, 7));
        m++;
        if (m > 12) { m = 1; y++; }
        return y + "-" + (m < 10 ? "0" : "") + m;
    }

    /** every month from a to b (inclusive) */
    static List<String> range(String a, String b) {
        List<String> out = new ArrayList<>();
        if (a == null || b == null || a.compareTo(b) > 0) return out;
        for (String m = a; m.compareTo(b) <= 0 && out.size() < 1200; m = next(m)) out.add(m);
        return out;
    }

    static String min(String a, String b) { return a == null ? b : (b == null ? a : (a.compareTo(b) <= 0 ? a : b)); }
    static String max(String a, String b) { return a == null ? b : (b == null ? a : (a.compareTo(b) >= 0 ? a : b)); }

    static ArrayNode strings(List<String> l) {
        ArrayNode a = F.arrayNode();
        l.forEach(a::add);
        return a;
    }

    static ArrayNode numbers(Double[] v) {
        ArrayNode a = F.arrayNode();
        for (Double d : v) { if (d == null || !Double.isFinite(d)) a.addNull(); else a.add(d); }
        return a;
    }

    static Double num(JsonNode n) {
        if (n == null || n.isNull()) return null;
        if (n.isNumber()) return n.doubleValue();
        double d = JsV.pf(JsV.of(n));
        return Double.isFinite(d) ? d : null;
    }

    // ------------------------------------------------------------------ Raw Material Price Trend
    static ObjectNode rm(RefData ref, String today) {
        // Market: the Reference Data's monthly rates
        JsonNode hist = ref.raw("rmt_material_rate_history");
        List<String> hMonths = new ArrayList<>();
        if (hist != null && hist.isObject()) for (JsonNode l : JsV.arr(hist, "monthLabels")) hMonths.add(monthOf(l.asText()));
        ArrayNode hRows = hist != null && hist.isObject() ? JsV.arr(hist, "rows") : F.arrayNode();
        String first = null, last = null;
        for (JsonNode r : hRows) {
            JsonNode v = r.get("values");
            if (v == null || !v.isArray()) continue;
            for (int i = 0; i < v.size() && i < hMonths.size(); i++) {
                if (num(v.get(i)) != null && hMonths.get(i) != null) { first = min(first, hMonths.get(i)); last = max(last, hMonths.get(i)); }
            }
        }
        // Actual: the approved price in force each month on every costing line ("8. BOM Cost")
        List<String> aMonths = new ArrayList<>();
        ArrayNode lines = F.arrayNode();
        List<JsonNode> mats = new ArrayList<>();
        try {
            RmImpactEngine.Data d = new RmImpactEngine.Data(ref);
            mats = RmImpactEngine.materials(d);
            ArrayNode ghg = F.arrayNode();
            for (int i = 0; i < mats.size(); i++) ghg.addNull();
            ObjectNode bc = RmImpactEngine.bomCost(ref, today, ghg);
            for (JsonNode m : bc.get("months")) aMonths.add(m.asText());
            lines = (ArrayNode) bc.get("lines");
        } catch (RuntimeException e) {
            lines = F.arrayNode();
        }
        if (!aMonths.isEmpty()) { first = min(first, aMonths.get(0)); last = max(last, aMonths.get(aMonths.size() - 1)); }
        List<String> months = range(first, last);
        Map<String, Integer> at = new LinkedHashMap<>();
        for (int i = 0; i < months.size(); i++) at.put(months.get(i), i);

        ArrayNode materials = F.arrayNode();
        int sno = 0;
        for (JsonNode r : hRows) {
            Double[] vals = new Double[months.size()];
            JsonNode v = r.get("values");
            boolean any = false;
            if (v != null && v.isArray()) for (int i = 0; i < v.size() && i < hMonths.size(); i++) {
                Integer k = hMonths.get(i) == null ? null : at.get(hMonths.get(i));
                Double x = num(v.get(i));
                if (k != null && x != null) { vals[k] = x; any = true; }
            }
            if (!any) continue;
            ObjectNode m = materials.addObject();
            m.put("sno", ++sno);
            m.put("name", str(get(r, "material")));
            m.put("containType", nullish(get(r, "unit")) ? "" : str(get(r, "unit")));
            m.set("marketValues", numbers(vals));
            m.putNull("actualValues");
        }
        for (int li = 0; li < lines.size(); li++) {
            JsonNode line = lines.get(li);
            JsonNode cells = line.get("cells");
            Double[] vals = new Double[months.size()];
            boolean any = false;
            for (int i = 0; cells != null && i < cells.size() && i < aMonths.size(); i++) {
                Integer k = at.get(aMonths.get(i));
                Double x = num(cells.get(i).get(1));
                if (k != null && x != null) { vals[k] = x; any = true; }
            }
            if (!any) continue;
            JsonNode mat = li < mats.size() ? mats.get(li) : F.objectNode();
            String name = str(get(line, "rmCode"));
            Object design = JsV.or(get(mat, "rmNameDesign"), get(mat, "description"));
            if (truthy(design)) name += " - " + str(design);
            Object sup = JsV.or(get(mat, "supplier"), get(mat, "supplierName"));
            if (truthy(sup)) name += " / " + str(sup);
            ObjectNode m = materials.addObject();
            m.put("sno", ++sno);
            m.put("name", name);
            m.put("containType", "₹/" + (truthy(get(mat, "unit")) ? str(get(mat, "unit")) : "KG") + ", approved");
            m.putNull("marketValues");
            m.set("actualValues", numbers(vals));
        }
        ObjectNode o = F.objectNode();
        o.set("months", strings(months));
        o.set("materials", materials);
        return o;
    }

    /** Forex History as it is kept: month labels ("Jul-2024") and one row per pair */
    static ObjectNode fx(RefData ref) {
        JsonNode h = ref.raw("rmt_forex_history");
        ObjectNode o = F.objectNode();
        ArrayNode months = o.putArray("months"), rows = o.putArray("rows");
        if (h == null || !h.isObject()) return o;
        for (JsonNode l : JsV.arr(h, "monthLabels")) months.add(l.asText());
        for (JsonNode r : JsV.arr(h, "rows")) {
            if (!truthy(get(r, "pair"))) continue;
            ObjectNode x = rows.addObject();
            x.put("pair", str(get(r, "pair")));
            ArrayNode v = x.putArray("values");
            JsonNode vals = r.get("values");
            for (int i = 0; i < months.size(); i++) {
                Double d = vals != null && vals.isArray() && i < vals.size() ? num(vals.get(i)) : null;
                if (d == null) v.addNull(); else v.add(d);
            }
        }
        return o;
    }

    // ------------------------------------------------------------------ Part Price Movement
    static final class Supply {
        final String code, name, supplier;
        String group;
        double sob = Double.NaN;
        final List<String[]> steps = new ArrayList<>(); // [month, price]
        Double[] values;
        Supply(String code, String name, String supplier) { this.code = code; this.name = name; this.supplier = supplier; }
    }

    static final class Parts {
        ObjectNode json;
        List<String> months = new ArrayList<>();
        Map<String, List<Supply>> byCode = new LinkedHashMap<>();
    }

    static Parts parts(RefData ref, JsonNode sapData, JsonNode productBom, String today) {
        Map<String, String> groupOf = new LinkedHashMap<>();
        if (productBom != null && productBom.isArray()) for (JsonNode b : productBom) {
            String c = str(JsV.or(get(b, "partCode"), ""));
            if (!c.isEmpty() && truthy(get(b, "partGroup")) && !groupOf.containsKey(c)) groupOf.put(c, str(get(b, "partGroup")));
        }
        for (JsonNode b : ref.list("pct_machine_bom")) {
            String c = str(JsV.or(get(b, "partCode"), ""));
            if (!c.isEmpty() && truthy(get(b, "group")) && !groupOf.containsKey(c)) groupOf.put(c, str(get(b, "group")));
        }
        if (sapData != null && sapData.isArray()) for (JsonNode s : sapData) {
            String c = str(JsV.or(get(s, "material"), ""));
            if (!c.isEmpty() && truthy(get(s, "group")) && !groupOf.containsKey(c)) groupOf.put(c, str(get(s, "group")));
        }
        Map<String, Supply> rows = new LinkedHashMap<>();
        String first = null, last = null;
        for (JsonNode a : ref.list("pct_part_approvals")) {
            if (!strictEq(get(a, "status"), "Approved")) continue;
            String code = Js.trim(str(JsV.or(get(a, "partCode"), "")));
            String date = str(JsV.or(get(a, "effectiveDate"), ""));
            Double price = num(a.get("finalCost"));
            if (code.isEmpty() || date.length() < 7 || !MONTH.matcher(date.substring(0, 7)).matches() || price == null) continue;
            String supplier = Js.trim(str(JsV.or(JsV.or(get(a, "supplier"), get(a, "supplierCode")), "")));
            String k = code + "\u0000" + supplier;
            Supply s = rows.get(k);
            if (s == null) {
                s = new Supply(code, str(JsV.or(get(a, "partName"), "")), supplier);
                rows.put(k, s);
            }
            Double sob = num(a.get("sob"));
            if (sob != null) s.sob = sob;
            String m = date.substring(0, 7);
            s.steps.add(new String[]{m, Js.numberToString(price), date});
            first = min(first, m);
            last = max(last, m);
        }
        Parts p = new Parts();
        if (first != null && today != null && MONTH.matcher(today).matches()) last = max(last, today);
        p.months = range(first, last);
        List<Supply> list = new ArrayList<>(rows.values());
        list.sort((x, y) -> { int c = x.code.compareTo(y.code); return c != 0 ? c : x.supplier.compareTo(y.supplier); });
        for (Supply s : list) {
            // the price in force: the latest effective date on or before the month (a later approval wins a tie)
            List<String[]> st = new ArrayList<>(s.steps);
            st.sort((x, y) -> x[2].compareTo(y[2]));
            s.values = new Double[p.months.size()];
            for (int i = 0; i < p.months.size(); i++) {
                String mo = p.months.get(i);
                Double v = null;
                for (String[] e : st) if (e[0].compareTo(mo) <= 0) v = Double.parseDouble(e[1]);
                s.values[i] = v;
            }
            s.group = groupOf.getOrDefault(s.code, "(No Group)");
            p.byCode.computeIfAbsent(s.code, k -> new ArrayList<>()).add(s);
        }
        ArrayNode out = F.arrayNode();
        for (Supply s : list) {
            ObjectNode r = out.addObject();
            r.put("code", s.code);
            r.put("name", p.byCode.get(s.code).size() > 1 && !s.supplier.isEmpty() ? s.name + " — " + s.supplier : s.name);
            r.put("group", s.group);
            r.set("values", numbers(s.values));
        }
        ObjectNode o = F.objectNode();
        o.set("months", strings(p.months));
        o.set("rows", out);
        p.json = o;
        return p;
    }

    /** A part's price in a month: its suppliers' prices in force, weighted by their share of business when given. */
    static Double partPrice(Parts p, String code, int i) {
        List<Supply> ss = p.byCode.get(code);
        if (ss == null) return null;
        double sum = 0, wsum = 0, plain = 0;
        int n = 0;
        boolean weighted = true;
        for (Supply s : ss) {
            Double v = s.values[i];
            if (v == null) continue;
            n++;
            plain += v;
            if (Double.isNaN(s.sob) || s.sob <= 0) weighted = false;
            else { sum += v * s.sob; wsum += s.sob; }
        }
        if (n == 0) return null;
        return weighted && wsum > 0 ? sum / wsum : plain / n;
    }

    // ------------------------------------------------------------------ Capacity vs Price
    static final Pattern WDR = Pattern.compile("(\\d{1,2})\\s*/\\s*\\d{1,2}\\s*/\\s*\\d{1,2}");
    static final Pattern TL = Pattern.compile("TL-?(\\d)(\\d)\\d");
    static final Pattern FL = Pattern.compile("\\b(\\d)(\\d)\\d\\d[A-Z]*\\b");

    /** The machine's capacity in kg, read from its model name (null when the name does not say). */
    static Double capacity(String name) {
        if (name == null) return null;
        String n = name.toUpperCase();
        Matcher m = WDR.matcher(n);
        if (m.find()) return Double.parseDouble(m.group(1));
        m = TL.matcher(n);
        if (m.find()) return kg(m.group(1), m.group(2));
        m = FL.matcher(n);
        if (m.find()) return kg(m.group(1), m.group(2));
        return null;
    }

    /** "80" -> 8, "65" -> 6.5, "10" -> 10, "11" -> 11, "12" -> 12 */
    static double kg(String a, String b) {
        if (a.equals("1")) return Double.parseDouble(a + b);
        return Integer.parseInt(a) + Integer.parseInt(b) / 10.0;
    }

    /** The product page a Machine BOM's machine belongs to. */
    static String typeOf(String machine) {
        String m = machine == null ? "" : machine.toLowerCase();
        if (m.contains("front")) return "Front Loading";
        if (m.contains("top")) return "Top Loading";
        if (m.contains("air") || m.equals("ac")) return "Air Conditioner";
        if (m.contains("refriger") || m.contains("fridge")) return "Refrigerator";
        return machine == null ? "" : machine;
    }

    static ObjectNode cvp(JsonNode productBom, Parts p, String today) {
        int nm = p.months.size();
        final class Model {
            String type, code, name; Double cap;
            List<String[]> lines = new ArrayList<>(); // [partCode, qty, effective month or ""]
        }
        Map<String, Model> models = new LinkedHashMap<>();
        if (productBom != null && productBom.isArray()) for (JsonNode b : productBom) {
            String type = typeOf(str(JsV.or(get(b, "machineType"), "")));
            String code = str(JsV.or(get(b, "modelCode"), "")), name = str(JsV.or(get(b, "modelName"), ""));
            String part = Js.trim(str(JsV.or(get(b, "partCode"), "")));
            if (part.isEmpty() || (code.isEmpty() && name.isEmpty())) continue;
            String k = type + "\u0000" + code + "\u0000" + name;
            Model m = models.get(k);
            if (m == null) {
                m = new Model();
                m.type = type; m.code = code.isEmpty() ? name : code; m.name = name.isEmpty() ? code : name;
                JsonNode c = b.get("capacity");
                m.cap = c != null && c.isNumber() ? c.doubleValue() : capacity(name);
                models.put(k, m);
            }
            double q = JsV.pf(JsV.or(get(b, "qty"), "1"));
            String d = str(JsV.or(get(b, "date"), ""));
            String from = d.length() >= 7 && MONTH.matcher(d.substring(0, 7)).matches() ? d.substring(0, 7) : "";
            m.lines.add(new String[]{part, Js.numberToString(Double.isFinite(q) ? q : 1), from});
        }
        ArrayNode modelsOut = F.arrayNode();
        Map<String, List<Double[]>> byCap = new LinkedHashMap<>();
        for (Model m : models.values()) {
            Double[] vals = new Double[nm];
            int pricedLast = 0, inLast = 0;
            for (int i = 0; i < nm; i++) {
                double sum = 0;
                int priced = 0, in = 0;
                for (String[] l : m.lines) {
                    // the BOM effective date: the part counts from that month on (blank = always)
                    if (!l[2].isEmpty() && l[2].compareTo(p.months.get(i)) > 0) continue;
                    in++;
                    Double price = partPrice(p, l[0], i);
                    if (price == null) continue;
                    sum += Double.parseDouble(l[1]) * price;
                    priced++;
                }
                vals[i] = priced == 0 ? null : sum;
                if (i == nm - 1) { pricedLast = priced; inLast = in; }
            }
            ObjectNode r = modelsOut.addObject();
            r.put("code", m.code);
            r.put("name", m.name + " \u2014 " + pricedLast + " of " + (nm == 0 ? m.lines.size() : inLast) + " parts priced");
            r.put("type", m.type);
            if (m.cap == null) r.putNull("capacity"); else r.put("capacity", m.cap);
            r.set("values", numbers(vals));
            if (m.cap != null) byCap.computeIfAbsent(m.type + "\u0000" + Js.numberToString(m.cap), k -> new ArrayList<>()).add(vals);
        }
        List<String> keys = new ArrayList<>(byCap.keySet());
        keys.sort((a, b) -> {
            String[] x = a.split("\u0000"), y = b.split("\u0000");
            int c = x[0].compareTo(y[0]);
            return c != 0 ? c : Double.compare(Double.parseDouble(x[1]), Double.parseDouble(y[1]));
        });
        ArrayNode laundry = F.arrayNode();
        for (String k : keys) {
            String[] t = k.split("\u0000");
            Double[] avg = new Double[nm];
            for (int i = 0; i < nm; i++) {
                double s = 0; int n = 0;
                for (Double[] v : byCap.get(k)) if (v[i] != null) { s += v[i]; n++; }
                avg[i] = n == 0 ? null : s / n;
            }
            ObjectNode r = laundry.addObject();
            r.put("type", t[0]);
            r.put("capacity", Double.parseDouble(t[1]));
            r.set("values", numbers(avg));
        }
        ObjectNode o = F.objectNode();
        o.set("months", strings(p.months));
        o.set("laundry", laundry);
        o.set("models", modelsOut);
        return o;
    }
}
