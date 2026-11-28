package com.dtc.core.costing;

import com.dtc.core.ApiError;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.Locale;

import static com.dtc.core.costing.JsV.UNDEF;
import static com.dtc.core.costing.JsV.add;
import static com.dtc.core.costing.JsV.get;
import static com.dtc.core.costing.JsV.isEmptyStr;
import static com.dtc.core.costing.JsV.nullish;
import static com.dtc.core.costing.JsV.num;
import static com.dtc.core.costing.JsV.or;
import static com.dtc.core.costing.JsV.pf;
import static com.dtc.core.costing.JsV.str;
import static com.dtc.core.costing.JsV.strictEq;
import static com.dtc.core.costing.JsV.truthy;

/**
 * Stage H -- the Reference Data calculators of the Part Cost tool, worked out on the server:
 * labour wage (CTC and rate per hour), copper wire and PVC insulation cost per metre,
 * the finished wire grade, and the Machine Hour Rate build-up.
 * Each one is the page's own formula (labourWageCalc, computeCopperWireRow, computePvcInsRow,
 * computeWireGradeCost, computeMachineMHR), line for line, in the same order of operations.
 */
final class MasterCalcEngine {
    private MasterCalcEngine() {}

    private static final JsonNodeFactory F = JsonNodeFactory.instance;

    /** a number, with NaN / Infinity kept */
    private static JsonNode n(double x) {
        return RmSheetEngine.n(x);
    }

    /** x || 0 */
    private static Object or0(JsonNode o, String f) {
        return or(get(o, f), 0.0);
    }

    /** JS "!x" for a number */
    private static boolean falsy(double d) {
        return d == 0 || Double.isNaN(d);
    }

    // ===================================================================
    // Labour wage
    // ===================================================================

    /** labourWageCalc(dayWage) -> { ctc, perHr } (both null when there is no usable wage) */
    static ObjectNode labour(JsonNode v) {
        ObjectNode o = F.objectNode();
        double d = pf(JsV.of(v));
        if (Double.isNaN(d) || d == 0) {
            o.putNull("ctc");
            o.putNull("perHr");
            return o;
        }
        double ctc = d * 25 * 1.2;
        o.set("ctc", n(ctc));
        o.set("perHr", n(ctc / 25 / 8));
        return o;
    }

    // ===================================================================
    // Wire harness masters
    // ===================================================================

    /** computeCopperWireRow(row) */
    static ObjectNode copper(JsonNode row) {
        double dia = num(or0(row, "strandDia")), cnt = num(or0(row, "noStrands")),
                density = num(or0(row, "density")), rate = num(or0(row, "rateInrKg"));
        double csa = (Math.PI / 4) * dia * dia * cnt;
        double weightKgKm = csa * density;
        double costKm = weightKgKm * rate;
        double costM = costKm / 1000;
        ObjectNode o = F.objectNode();
        o.set("csaSqmm", n(csa));
        o.set("weightKgKm", n(weightKgKm));
        o.set("costInrKm", n(costKm));
        o.set("costInrM", n(costM));
        return o;
    }

    /** computePvcInsRow(row) -- "condOD + 2*wall" joins as text when condOD is text. */
    static ObjectNode pvc(JsonNode row) {
        Object condOD = or0(row, "conductorOD"), wall = or0(row, "wallThickness");
        double density = num(or0(row, "density")), rate = num(or0(row, "rateInrKg"));
        Object overallOD = add(condOD, 2 * num(wall));
        double csa = (Math.PI / 4) * (num(overallOD) * num(overallOD) - num(condOD) * num(condOD));
        double weightKgKm = csa * density;
        double costKm = weightKgKm * rate;
        double costM = costKm / 1000;
        ObjectNode o = F.objectNode();
        o.set("overallOD", RmSheetEngine.raw(overallOD));
        o.set("csaSqmm", n(csa));
        o.set("weightKgKm", n(weightKgKm));
        o.set("costInrKm", n(costKm));
        o.set("costInrM", n(costM));
        return o;
    }

    /** computeCopperWireRow(row).costInrM */
    static double copperCostM(JsonNode row) {
        double dia = num(or0(row, "strandDia")), cnt = num(or0(row, "noStrands")),
                density = num(or0(row, "density")), rate = num(or0(row, "rateInrKg"));
        double csa = (Math.PI / 4) * dia * dia * cnt;
        return csa * density * rate / 1000;
    }

    /** computePvcInsRow(row).costInrM */
    static double pvcCostM(JsonNode row) {
        Object condOD = or0(row, "conductorOD"), wall = or0(row, "wallThickness");
        double density = num(or0(row, "density")), rate = num(or0(row, "rateInrKg"));
        Object overallOD = add(condOD, 2 * num(wall));
        double csa = (Math.PI / 4) * (num(overallOD) * num(overallOD) - num(condOD) * num(condOD));
        return csa * density * rate / 1000;
    }

    private static JsonNode findByCode(ArrayNode list, Object code) {
        for (JsonNode x : list) {
            if (x == null || x.isNull()) throw new PartCostEngine.CalcError("A blank row in a master list");
            if (strictEq(get(x, "code"), code)) return x;
        }
        return null;
    }

    /** computeWireGradeCost(row) */
    static ObjectNode grade(JsonNode row, RefData ref) {
        JsonNode cw = findByCode(ref.list("pct_copper_wire"), get(row, "copperCode"));
        JsonNode pv = findByCode(ref.list("pct_pvc_ins"), get(row, "pvcCode"));
        // The figures themselves (a NaN stays NaN -- never read back from its JSON form).
        double copperCostM = cw != null ? copperCostM(cw) : 0;
        double pvcCostM = pv != null ? pvcCostM(pv) : 0;
        Object other = or0(row, "otherRmCostM");
        Object subtotal = add(add(copperCostM, pvcCostM), other);
        Object scrapPct = or0(row, "scrapPct");
        double scrapCost = num(subtotal) * (num(scrapPct) / 100);
        Object total = add(subtotal, scrapCost);
        ObjectNode o = F.objectNode();
        o.set("copperCostM", n(copperCostM));
        o.set("pvcCostM", n(pvcCostM));
        o.set("otherRmCostM", RmSheetEngine.raw(other));
        o.set("subtotalM", RmSheetEngine.raw(subtotal));
        o.set("scrapCostM", n(scrapCost));
        o.set("totalWireCostM", RmSheetEngine.raw(total));
        return o;
    }

    // ===================================================================
    // Machine Hour Rate
    // ===================================================================

    private static ObjectNode line(String label, double v) {
        ObjectNode o = F.objectNode();
        o.put("label", label);
        o.set("value", n(v));
        return o;
    }

    /** computeMachineMHR(m): production and set-up rate with the build-up lines */
    static ObjectNode machineMhr(JsonNode m, JsonNode std) {
        ObjectNode out = F.objectNode();
        if (strictEq(get(m, "mhrMode"), "direct")) {
            double pv = orZero(pf(get(m, "directProdMHR"))), sv = orZero(pf(get(m, "directSetupMHR")));
            out.set("productionMHR", n(pv));
            out.set("setupMHR", n(sv));
            out.put("direct", true);
            out.put("netWorkingDays", 0);
            out.put("netWorkingHrs", 0);
            out.put("monthlyProductiveHrs", 0);
            out.put("annualProductiveHrs", 0);
            ArrayNode pl = out.putArray("prodLines"), sl = out.putArray("setupLines");
            pl.add(line("Stated by the supplier", pv));
            sl.add(line("Stated by the supplier", sv));
            return out;
        }
        java.util.function.ToDoubleFunction<String> g = k -> {
            Object[] fld = GhgEngine.FIELDS.get(k);
            if (fld != null && (Boolean) fld[0]) {
                double sv = pf(GhgEngine.stdOf(k, std));
                return Double.isFinite(sv) ? sv : 0;
            }
            Object v = get(m, k);
            if (nullish(v) || isEmptyStr(v)) {
                if (fld != null) v = GhgEngine.stdOf(k, std);
            }
            double x = pf(v);
            return Double.isFinite(x) ? x : 0;
        };
        double investment = g.applyAsDouble("investmentCost");
        double installCost = investment * (g.applyAsDouble("installPct") / 100);
        double buildingInvestment = g.applyAsDouble("buildingInvestment");
        double lifetime = g.applyAsDouble("lifetimeYears");
        boolean lifetimeExceeded = str(or(GhgEngine.stdOf("lifetimeExceeded", std), "No")).toLowerCase(Locale.ROOT).equals("yes");
        double residualPct = g.applyAsDouble("residualPct") / 100;
        double interestPct = g.applyAsDouble("interestPct") / 100;
        double buildingDepPct = g.applyAsDouble("buildingDepPct") / 100;
        double floorSpaceRate = g.applyAsDouble("floorSpaceRate"), floorSpaceArea = g.applyAsDouble("floorSpaceArea");
        double energyRate = g.applyAsDouble("energyRate"), energyConsumption = g.applyAsDouble("energyConsumption"),
                dutyCycle = g.applyAsDouble("dutyCyclePct") / 100;
        double airRate = g.applyAsDouble("airRate"), airCons = g.applyAsDouble("airConsumption");
        double waterRate = g.applyAsDouble("waterRate"), waterCons = g.applyAsDouble("waterConsumption");
        double gasRate = g.applyAsDouble("gasRate"), gasCons = g.applyAsDouble("gasConsumption");
        double otherConsumables = g.applyAsDouble("otherConsumables");
        double maintenancePct = g.applyAsDouble("maintenancePct") / 100, insurancePct = g.applyAsDouble("insurancePct") / 100;
        double daysInYear = g.applyAsDouble("daysInYear"), sundays = g.applyAsDouble("sundays"), holidays = g.applyAsDouble("holidays");
        double shifts = g.applyAsDouble("shifts"), shiftHrs = g.applyAsDouble("shiftHrs"), utilisation = g.applyAsDouble("utilisationPct") / 100;

        double netWorkingDays = daysInYear - sundays - holidays;
        double netWorkingHrs = netWorkingDays * shifts * shiftHrs;
        double monthlyProductiveHrs = netWorkingHrs * utilisation / 12;
        double annualProductiveHrs = netWorkingHrs * utilisation;

        double depMachine = (annualProductiveHrs == 0 || lifetimeExceeded || falsy(lifetime)) ? 0
                : (investment * (1 - residualPct) + installCost) / lifetime / annualProductiveHrs;
        double depBuilding = (falsy(buildingInvestment) || falsy(annualProductiveHrs)) ? 0
                : buildingInvestment * buildingDepPct / annualProductiveHrs;
        double floorSpace = (depBuilding > 0 || falsy(monthlyProductiveHrs)) ? 0
                : floorSpaceArea * floorSpaceRate / monthlyProductiveHrs;
        double interest = (annualProductiveHrs == 0 || lifetimeExceeded) ? 0
                : (investment + installCost) / 2 * interestPct / annualProductiveHrs;
        double utilities = (airRate * airCons + waterRate * waterCons + gasRate * gasCons);
        double maintenanceFull = !falsy(annualProductiveHrs) ? (investment * maintenancePct / annualProductiveHrs) : 0;
        double insuranceFull = !falsy(annualProductiveHrs) ? (insurancePct * investment / annualProductiveHrs) : 0;
        double energyFull = energyConsumption * dutyCycle * energyRate;

        String[] labels = {"Depreciation on Machine", "Depreciation on Building", "Floor Space", "Interest",
                "Energy (Electricity)", "Air/Water/Gas", "Maintenance", "Insurance", "Other/Consumables"};
        double[][] w = {{1, 1, 1}, {0.2, 0.2, 0}};
        double[] sums = new double[2];
        ArrayNode[] arr = {out.putArray("prodLines"), out.putArray("setupLines")};
        for (int k = 0; k < 2; k++) {
            double[] v = {depMachine, depBuilding, floorSpace, interest, energyFull * w[k][0], utilities * w[k][1],
                    maintenanceFull * w[k][2], insuranceFull, otherConsumables};
            double s = 0;
            for (int i = 0; i < v.length; i++) {
                arr[k].add(line(labels[i], v[i]));
                s = s + v[i];
            }
            sums[k] = s;
        }
        // Key order as the page builds it.
        ObjectNode res = F.objectNode();
        res.set("netWorkingDays", n(netWorkingDays));
        res.set("netWorkingHrs", n(netWorkingHrs));
        res.set("monthlyProductiveHrs", n(monthlyProductiveHrs));
        res.set("annualProductiveHrs", n(annualProductiveHrs));
        res.set("prodLines", arr[0]);
        res.set("setupLines", arr[1]);
        res.set("productionMHR", n(sums[0]));
        res.set("setupMHR", n(sums[1]));
        return res;
    }

    /** parseFloat(x) || 0 */
    private static double orZero(double d) {
        return falsy(d) ? 0 : d;
    }

    // ===================================================================
    // The request
    // ===================================================================

    /** op: labour | copper | pvc | grade | mhr; rows: the page's rows (labour: the day wages). */
    static ArrayNode calc(String op, JsonNode rows, RefData ref) {
        if (!(rows instanceof ArrayNode list)) throw new ApiError(400, "rows must be an array.");
        ArrayNode out = F.arrayNode();
        JsonNode std = GhgEngine.stdAll(ref);
        for (JsonNode r : list) {
            switch (op) {
                case "labour" -> out.add(labour(r));
                case "copper" -> out.add(copper(r));
                case "pvc" -> out.add(pvc(r));
                case "grade" -> out.add(grade(r, ref));
                case "mhr" -> out.add(machineMhr(r, std));
                default -> throw new ApiError(400, "op must be labour, copper, pvc, grade or mhr.");
            }
        }
        return out;
    }
}
