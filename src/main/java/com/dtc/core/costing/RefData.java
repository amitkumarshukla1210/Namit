package com.dtc.core.costing;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * The reference lists the costing formulas read, under the app's own storage
 * names (the same names the browser uses and the database stores):
 *
 *   pct_material          Part Costing material master (rate, scrap rate, density)
 *   rmt_material_master   RM Material Master          (density by RM code / name)
 *   rmt_sap_approved_rm   SAP Approved RM list        (density by RM code / name)
 *   pct_wire_grade        Wire grade costing          (wire harness)
 *   pct_copper_wire       Copper wire master          (wire harness)
 *   pct_pvc_ins           PVC insulation master       (wire harness)
 *   pct_bop_dev           Local BOP prices            (by BOP code + supplier code)
 *   pct_bop_cost          Import BOP prices           (foreign-currency rate)
 *   pct_bop               Old BOP list                (lines saved before BOP codes)
 *   pct_fx                Forex rates                 (latest, per currency)
 *   rmt_forex_history     Forex by month              (RM Price Movement)
 *   pct_wire_master       Wire master                 (BOM - Wire weights per metre)
 *   pct_parts             Parts                       (Assembly component cost)
 *   pct_*_approvals       Part Price Approvals        (Approved BOP rate)
 *   pct_mhr               Machine hour rates          (process lines, set-up)
 *   pct_labour_wage       Labour wages by skill       (operators)
 *   pct_bag / pct_bin     Bags and bins               (packing: cost, life in trips)
 *   pct_pallet            Pallets                     (packing)
 *   pct_trolley           Trolleys                    (packing)
 *   pct_transport         Transport routes            (freight: rate per trip; GHG: km, km per litre)
 *   pct_power             Power & fuel                (GHG: tariff and emission factor per unit)
 *   pct_mhr_machines      Machine Master              (GHG: kW, duty cycle, gas per hour)
 *   pct_mhr_standards     Plant MHR standards         (GHG: machine-hour build-up defaults)
 *   pct_ghg_seed_v1       Marker: GHG defaults already filled into the lists above
 *   pct_ghg_values        I. GHG Value                (V4: electricity shares, spend factor, wire and packaging factors)
 *   pct_should_cost / pct_rfq_cost / pct_project_cost
 *                         Costing lines of each register (revisions, SOB, BOM quantities)
 *   pct_machine_bom       Machine BOM                 (model mix of a part)
 *   pct_year_plan         Yearly production plan      (model mix of a part)
 *   rmt_master_costings   RM cost revisions           (the RM costing sheets)
 *   rmt_price_revisions   RM price revisions          (rate, forex, effective date)
 *   rmt_price_approvals   RM price approvals          (the sheet as frozen on approval)
 */
public final class RefData {
    public static final List<String> KEYS = List.of(
            "pct_material", "rmt_material_master", "rmt_sap_approved_rm",
            "pct_wire_grade", "pct_copper_wire", "pct_pvc_ins",
            // Stage 2 -- BOP and BOM
            "pct_bop_dev", "pct_bop_cost", "pct_bop", "pct_fx", "rmt_forex_history",
            // Stage E -- the RM costing sheet's Reference Data
            "rmt_daily_rates", "rmt_material_rate_history",
            "pct_wire_master", "pct_parts",
            "pct_part_approvals", "pct_rfq_approvals", "pct_project_approvals",
            // Stage 3 -- Process
            "pct_mhr", "pct_labour_wage",
            // Stage 4 -- Packing & Freight
            "pct_bag", "pct_bin", "pct_pallet", "pct_trolley", "pct_transport",
            // Stage 6 -- GHG footprint
            "pct_power", "pct_mhr_machines", "pct_mhr_standards", "pct_ghg_seed_v1",
            // V4 -- "2. Reference Data -> I. GHG Value" (the GHG values: electricity shares, spend, wire, packaging)
            "pct_ghg_values",
            // Stage 7 -- approval impact: the costing lines of each register, machine BOM, yearly plan
            "pct_should_cost", "pct_rfq_cost", "pct_project_cost", "pct_machine_bom", "pct_year_plan",
            // Stage 8 -- RM price move: cost revisions, price revisions, price approvals
            "rmt_master_costings", "rmt_price_revisions", "rmt_price_approvals");

    private final Map<String, JsonNode> lists;
    /** Values worked out once from the lists (per request), e.g. the GHG defaults. */
    private final Map<String, Object> memo = new java.util.concurrent.ConcurrentHashMap<>();
    private List<LiveRm> liveRm;

    public RefData(Map<String, JsonNode> lists) {
        this.lists = lists;
    }

    /** LS.get(key, []) -- the stored list, or an empty one. */
    public ArrayNode list(String key) {
        JsonNode v = lists.get(key);
        return v instanceof ArrayNode a ? a : JsonNodeFactory.instance.arrayNode();
    }

    /**
     * A value worked out once from these lists. A failure is remembered too,
     * so every sheet in a batch sees the same outcome.
     */
    @SuppressWarnings("unchecked")
    public <T> T memo(String key, java.util.function.Supplier<T> make) {
        Object v = memo.computeIfAbsent(key, k -> {
            try {
                return make.get();
            } catch (RuntimeException e) {
                return e;
            }
        });
        if (v instanceof RuntimeException e) throw e;
        return (T) v;
    }

    /** The stored value itself (any JSON), or null when there is none. */
    public JsonNode raw(String key) {
        return lists.get(key);
    }

    /** One row of pctLiveRmRows(): an RM code with its name and density. */
    public record LiveRm(String rmCode, String name, Object density) {}

    /** pctLiveRmRows(): Material Master rows, then SAP Approved rows. */
    public List<LiveRm> liveRm() {
        if (liveRm != null) return liveRm;
        List<LiveRm> out = new ArrayList<>();
        for (String key : List.of("rmt_material_master", "rmt_sap_approved_rm")) {
            for (JsonNode m : list(key)) {
                Object mv = JsV.of(m);
                if (!JsV.truthy(mv)) continue;
                String code = com.dtc.core.Js.trim(JsV.str(JsV.or(JsV.or(JsV.get(m, "rmCode"), JsV.get(m, "materialCode")), "")));
                if (code.isEmpty()) continue;
                String name = com.dtc.core.Js.trim(JsV.str(JsV.or(JsV.or(JsV.get(m, "rmNameDesign"), JsV.get(m, "description")), "")));
                Object d = JsV.get(m, "density");
                Object dv = JsV.get(m, "densityVal");
                Object density = (!JsV.nullish(d) && !JsV.isEmptyStr(d)) ? d
                        : ((!JsV.nullish(dv) && !JsV.isEmptyStr(dv)) ? dv : "");
                out.add(new LiveRm(code, name, density));
            }
        }
        liveRm = out;
        return out;
    }
}
