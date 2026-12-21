package com.siliconroute.timing;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import com.siliconroute.closure.RoutingClosureValidator;
import com.siliconroute.eda.YosysNetlistImporter;
import com.siliconroute.realrouting.PhysicalNetlistBuilder;

public final class DesignQualityAnalyzer {

    private static final Path ROOT = Path.of(
            System.getProperty("user.home"),
            "Documents",
            "SiliconRoute_EDA"
    );

    private static final Path REPORT_DIRECTORY =
            ROOT.resolve("design_quality_reports");

    private static int passedTests = 0;

    // ==========================================
    // ANALYSIS MODES
    // ==========================================

    public enum Mode {

        LOGICAL_ESTIMATE,

        ROUTED_STRICT
    }

    // ==========================================
    // IMMUTABLE PPA RESULT
    // ==========================================

    public record Result(
            Mode mode,
            StaticTimingAnalyzer.Result timing,
            PowerEstimator.Result power,
            int dieWidth,
            int dieHeight,
            long cellArea,
            double elapsedMilliseconds
    ) {

        public Result {

            if (timing.graph() != power.graph()) {

                throw new IllegalArgumentException(
                        "Timing and power graphs must match"
                );
            }

            if (dieWidth <= 0
                    || dieHeight <= 0
                    || cellArea < 0) {

                throw new IllegalArgumentException(
                        "Invalid physical dimensions"
                );
            }
        }

        public TimingGraph graph() {

            return timing.graph();
        }

        public String moduleName() {

            return graph().getModuleName();
        }

        public int gateCount() {

            return graph()
                    .getNetlist()
                    .getGateCount();
        }

        public int netCount() {

            return graph()
                    .getNetlist()
                    .getNetCount();
        }

        public int pinCount() {

            return graph()
                    .getNetlist()
                    .getPinCount();
        }

        public long dieArea() {

            return (long) dieWidth * dieHeight;
        }

        public long freeArea() {

            return dieArea() - cellArea;
        }

        public double utilizationPercent() {

            return cellArea * 100.0
                    / dieArea();
        }

        public double hpwl() {

            return graph()
                    .getNetlist()
                    .getTotalHPWL();
        }

        public int totalSinks() {

            return power.totalSinks();
        }

        public int modeledSinks() {

            return power.modeledSinks();
        }

        public int disconnectedSinks() {

            if (mode != Mode.ROUTED_STRICT) {

                return -1;
            }

            return totalSinks() - modeledSinks();
        }

        public double routingConnectivityPercent() {

            if (mode != Mode.ROUTED_STRICT) {

                return Double.NaN;
            }

            return power.coveragePercent();
        }

        public double timingCoveragePercent() {

            int available =
                    timing.availableEndpointCount();

            int total = available
                    + timing.unavailableEndpointCount();

            if (total == 0) {

                return 100.0;
            }

            return available * 100.0 / total;
        }

        public boolean hasCompletePpa() {

            boolean completeTiming =
                    timing.hasCompleteEndpointTiming()
                    && Double.isFinite(
                            timing.maximumDelayPs()
                    )
                    && timing.maximumDelayPs() > 0;

            boolean completePowerCoverage =
                    modeledSinks() == totalSinks();

            return completeTiming
                    && completePowerCoverage
                    && Double.isFinite(
                            power.totalPowerUw()
                    );
        }

        public double maximumAvailableEndpointDelayPs() {

            if (timing.availableEndpointCount() == 0) {

                return Double.NaN;
            }

            return timing.maximumDelayPs();
        }

        public double criticalDelayPs() {

            if (!hasCompletePpa()) {

                return Double.NaN;
            }

            return timing.maximumDelayPs();
        }

        public double estimatedFrequencyGHz() {

            if (!hasCompletePpa()) {

                return Double.NaN;
            }

            return 1000.0 / criticalDelayPs();
        }

        public double powerDelayProductAj() {

            if (!hasCompletePpa()) {

                return Double.NaN;
            }

            return power.totalPowerUw()
                    * criticalDelayPs();
        }

        public double areaDelayProduct() {

            if (!hasCompletePpa()) {

                return Double.NaN;
            }

            return cellArea
                    * criticalDelayPs();
        }

        public double powerDensity() {

            if (!hasCompletePpa()
                    || cellArea == 0) {

                return Double.NaN;
            }

            return power.totalPowerUw()
                    / cellArea;
        }

        public double energyPerReferenceCycleFj() {

            if (!hasCompletePpa()) {

                return Double.NaN;
            }

            return power.energyPerReferenceCycleFj();
        }

        public String status() {

            if (!hasCompletePpa()) {

                return "INCOMPLETE_ROUTED_PPA";
            }

            if (mode == Mode.LOGICAL_ESTIMATE) {

                return "LOGICAL_PPA_ESTIMATE";
            }

            return "ROUTED_MODEL_PPA_ESTIMATE";
        }
    }

    // ==========================================
    // MAIN PPA ANALYSIS ENGINE
    // ==========================================

    public static Result analyze(
            WireDelayEstimator.Result wire,
            Mode mode
    ) {

        double budgetPs = wire.graph()
                .getLibrary()
                .getTechnology()
                .clockPeriodPs();

        return analyze(wire, mode, budgetPs);
    }

    public static Result analyze(
            WireDelayEstimator.Result wire,
            Mode mode,
            double budgetPs
    ) {

        long started = System.nanoTime();

        if (!Double.isFinite(budgetPs)
                || budgetPs <= 0) {

            throw new IllegalArgumentException(
                    "Timing budget must be positive"
            );
        }

        var physical = wire.graph().getNetlist();

        long cellArea = 0;

        for (var gate : physical.getPlacedGates()) {

            cellArea += (long) gate.width()
                    * gate.height();
        }

        int dieWidth = physical
                .getConfig()
                .getGridWidth();

        int dieHeight = physical
                .getConfig()
                .getGridHeight();

        StaticTimingAnalyzer.Mode timingMode;

        PowerEstimator.Mode powerMode;

        if (mode == Mode.LOGICAL_ESTIMATE) {

            timingMode =
                    StaticTimingAnalyzer.Mode.LOGICAL_ESTIMATE;

            powerMode =
                    PowerEstimator.Mode.LOGICAL_ESTIMATE;

        } else {

            timingMode =
                    StaticTimingAnalyzer.Mode.ROUTED_STRICT;

            powerMode =
                    PowerEstimator.Mode.ROUTED_RESOURCE_ESTIMATE;
        }

        StaticTimingAnalyzer.Result timing =
                StaticTimingAnalyzer.analyze(
                        wire,
                        timingMode,
                        budgetPs
                );

        PowerEstimator.Result power =
                PowerEstimator.estimate(
                        wire,
                        powerMode
                );

        double elapsed =
                (System.nanoTime() - started)
                        / 1_000_000.0;

        return new Result(
                mode,
                timing,
                power,
                dieWidth,
                dieHeight,
                cellArea,
                elapsed
        );
    }

    // ==========================================
    // NUMERICAL VALIDATION
    // ==========================================

    private static boolean close(
            double first,
            double second
    ) {

        return Double.isFinite(first)
                && Double.isFinite(second)
                && Math.abs(first - second)
                        <= 0.000001
                        * Math.max(
                                1.0,
                                Math.max(
                                        Math.abs(first),
                                        Math.abs(second)
                                )
                        );
    }

    public static boolean verifyQualityAccounting(
            Result result
    ) {

        boolean areaValid =
                result.cellArea() >= 0
                && result.freeArea() >= 0
                && result.dieArea()
                        == result.cellArea()
                        + result.freeArea();

        boolean utilizationValid = close(
                result.utilizationPercent(),
                100.0
                * result.cellArea()
                / result.dieArea()
        );

        boolean powerValid =
                PowerEstimator.verifyPowerAccounting(
                        result.power()
                );

        if (!areaValid
                || !utilizationValid
                || !powerValid) {

            return false;
        }

        if (!result.hasCompletePpa()) {

            return Double.isNaN(
                    result.powerDelayProductAj()
            )
            && Double.isNaN(
                    result.areaDelayProduct()
            )
            && Double.isNaN(
                    result.estimatedFrequencyGHz()
            );
        }

        return close(
                result.powerDelayProductAj(),
                result.power().totalPowerUw()
                        * result.criticalDelayPs()
        )
        && close(
                result.areaDelayProduct(),
                result.cellArea()
                        * result.criticalDelayPs()
        )
        && close(
                result.estimatedFrequencyGHz(),
                1000.0 / result.criticalDelayPs()
        );
    }

    // ==========================================
    // REPORT FORMATTING
    // ==========================================

    private static String format(double value) {

        if (!Double.isFinite(value)) {

            return "N/A";
        }

        return String.format(
                Locale.US,
                "%.4f",
                value
        );
    }

    public static String createSummary(
            Result result
    ) {

        StringBuilder text = new StringBuilder();

        text.append(
                "==========================================\n"
        );

        text.append("DESIGN QUALITY ANALYSIS\n");

        text.append(
                "==========================================\n"
        );

        text.append("Module: ")
                .append(result.moduleName())
                .append('\n');

        text.append("Mode: ")
                .append(result.mode())
                .append('\n');

        text.append("Physical gates: ")
                .append(result.gateCount())
                .append('\n');

        text.append("Electrical nets: ")
                .append(result.netCount())
                .append('\n');

        text.append("Physical pins: ")
                .append(result.pinCount())
                .append('\n');

        text.append("\nAREA ANALYSIS\n");
        text.append("------------------------------------------\n");

        text.append("Die dimensions: ")
                .append(result.dieWidth())
                .append(" x ")
                .append(result.dieHeight())
                .append('\n');

        text.append("Die area: ")
                .append(result.dieArea())
                .append('\n');

        text.append("Total cell area: ")
                .append(result.cellArea())
                .append('\n');

        text.append("Unoccupied die area: ")
                .append(result.freeArea())
                .append('\n');

        text.append("Die utilization: ")
                .append(
                        format(
                                result.utilizationPercent()
                        )
                )
                .append("%\n");

        text.append("Placement HPWL: ")
                .append(format(result.hpwl()))
                .append('\n');

        text.append("\nPERFORMANCE ANALYSIS\n");
        text.append("------------------------------------------\n");

        text.append("Timing budget: ")
                .append(
                        format(
                                result.timing().budgetPs()
                        )
                )
                .append(" ps\n");

        text.append("Available timing endpoints: ")
                .append(
                        result.timing()
                                .availableEndpointCount()
                )
                .append('\n');

        text.append("Unavailable timing endpoints: ")
                .append(
                        result.timing()
                                .unavailableEndpointCount()
                )
                .append('\n');

        text.append("Timing coverage: ")
                .append(
                        format(
                                result.timingCoveragePercent()
                        )
                )
                .append("%\n");

        text.append(
                "Maximum available endpoint delay: "
        ).append(
                format(
                        result.maximumAvailableEndpointDelayPs()
                )
        ).append(" ps\n");

        text.append("Complete modeled critical delay: ")
                .append(
                        format(
                                result.criticalDelayPs()
                        )
                )
                .append(" ps\n");

        text.append("Estimated reciprocal delay frequency: ")
                .append(
                        format(
                                result.estimatedFrequencyGHz()
                        )
                )
                .append(" GHz\n");

        text.append("Worst available output slack: ")
                .append(
                        format(
                                result.timing()
                                        .worstOutputSlackPs()
                        )
                )
                .append(" ps\n");

        text.append("Violating available endpoints: ")
                .append(
                        result.timing()
                                .violatingEndpointCount()
                )
                .append('\n');

        text.append("Timing status: ")
                .append(result.timing().status())
                .append('\n');

        text.append("\nPOWER ANALYSIS\n");
        text.append("------------------------------------------\n");

        text.append("Assumed voltage: ")
                .append(
                        format(result.power().voltage())
                )
                .append(" V\n");

        text.append("Assumed switching activity: ")
                .append(
                        format(
                                result.power()
                                        .scenario()
                                        .activity()
                        )
                )
                .append('\n');

        text.append("Assumed operating frequency: ")
                .append(
                        format(
                                result.power()
                                        .scenario()
                                        .frequencyGHz()
                        )
                )
                .append(" GHz\n");

        text.append("Modeled dynamic power: ")
                .append(
                        format(
                                result.power()
                                        .dynamicPowerUw()
                        )
                )
                .append(" uW\n");

        text.append("Modeled full-cell leakage: ")
                .append(
                        format(
                                result.power()
                                        .leakagePowerUw()
                        )
                )
                .append(" uW\n");

        text.append("Modeled power subtotal: ")
                .append(
                        format(
                                result.power()
                                        .totalPowerUw()
                        )
                )
                .append(" uW\n");

        text.append("Power status: ")
                .append(result.power().status())
                .append('\n');

        text.append("\nCOMBINED PPA METRICS\n");
        text.append("------------------------------------------\n");

        text.append("Power-delay product: ")
                .append(
                        format(
                                result.powerDelayProductAj()
                        )
                )
                .append(" aJ\n");

        text.append("Cell area-delay product: ")
                .append(
                        format(
                                result.areaDelayProduct()
                        )
                )
                .append(" abstract area-unit ps\n");

        text.append("Modeled power density: ")
                .append(
                        format(result.powerDensity())
                )
                .append(" uW / abstract area-unit\n");

        text.append("Energy per reference cycle: ")
                .append(
                        format(
                                result.energyPerReferenceCycleFj()
                        )
                )
                .append(" fJ\n");

        text.append("\nCONNECTIVITY\n");
        text.append("------------------------------------------\n");

        text.append("Modeled sink endpoints: ")
                .append(result.modeledSinks())
                .append(" / ")
                .append(result.totalSinks())
                .append('\n');

        if (result.mode() == Mode.ROUTED_STRICT) {

            text.append("Actual routing connectivity: ")
                    .append(
                            format(
                                    result.routingConnectivityPercent()
                            )
                    )
                    .append("%\n");

            text.append("Disconnected sinks: ")
                    .append(result.disconnectedSinks())
                    .append('\n');

            text.append("Routed wire length: ")
                    .append(
                            result.power()
                                    .wireResult()
                                    .totalRoutedWireLength()
                    )
                    .append('\n');

            text.append("Routed vias: ")
                    .append(
                            result.power()
                                    .wireResult()
                                    .totalRoutedVias()
                    )
                    .append('\n');

        } else {

            text.append(
                    "Actual routing connectivity: "
                    + "NOT ASSESSED IN LOGICAL MODE\n"
            );
        }

        text.append("\nFINAL QUALITY ASSESSMENT\n");
        text.append("------------------------------------------\n");

        text.append("PPA accounting: ")
                .append(
                        verifyQualityAccounting(result)
                                ? "PASSED"
                                : "FAILED"
                )
                .append('\n');

        text.append("Status: ")
                .append(result.status())
                .append('\n');

        text.append("Execution time: ")
                .append(
                        format(
                                result.elapsedMilliseconds()
                        )
                )
                .append(" ms\n");

        text.append("Layout units: ABSTRACT\n");

        text.append("Technology model: ABSTRACT\n");

        text.append("Power activity: ASSUMED\n");

        text.append("Technology sign-off: NOT PERFORMED\n");

        if (!result.hasCompletePpa()) {

            text.append(
                    "Complete PPA metrics withheld because "
                    + "physical coverage is incomplete.\n"
            );
        }

        return text.toString();
    }

    // ==========================================
    // CSV UTILITIES
    // ==========================================

    private static void csv(
            StringBuilder text,
            Object... values
    ) {

        for (int index = 0;
                index < values.length;
                index++) {

            if (index > 0) {

                text.append(',');
            }

            Object value = values[index];

            String field;

            if (value instanceof Double number
                    && !Double.isFinite(number)) {

                field = "";

            } else {

                field = String.valueOf(value);
            }

            text.append('"')
                    .append(
                            field.replace("\"", "\"\"")
                    )
                    .append('"');
        }

        text.append('\n');
    }

    private static String comparisonHeader() {

        return "Module,Mode,Gates,Nets,Pins,"
                + "Die_Width,Die_Height,Die_Area,Cell_Area,"
                + "Utilization_Percent,HPWL,"
                + "Timing_Budget_ps,Available_Endpoints,"
                + "Unavailable_Endpoints,Timing_Coverage,"
                + "Critical_Delay_ps,Estimated_Frequency_GHz,"
                + "Worst_Available_Slack_ps,"
                + "Dynamic_Power_uW,Leakage_uW,"
                + "Modeled_Power_Subtotal_uW,"
                + "Power_Delay_Product_aJ,"
                + "Area_Delay_Product,"
                + "Power_Density,Energy_Per_Cycle_fJ,"
                + "Modeled_Sinks,Total_Sinks,"
                + "Routing_Connectivity,Status,Elapsed_ms\n";
    }

    private static void comparisonRow(
            StringBuilder text,
            Result result
    ) {

        csv(
                text,
                result.moduleName(),
                result.mode(),
                result.gateCount(),
                result.netCount(),
                result.pinCount(),
                result.dieWidth(),
                result.dieHeight(),
                result.dieArea(),
                result.cellArea(),
                result.utilizationPercent(),
                result.hpwl(),
                result.timing().budgetPs(),
                result.timing().availableEndpointCount(),
                result.timing().unavailableEndpointCount(),
                result.timingCoveragePercent(),
                result.criticalDelayPs(),
                result.estimatedFrequencyGHz(),
                result.timing().worstOutputSlackPs(),
                result.power().dynamicPowerUw(),
                result.power().leakagePowerUw(),
                result.power().totalPowerUw(),
                result.powerDelayProductAj(),
                result.areaDelayProduct(),
                result.powerDensity(),
                result.energyPerReferenceCycleFj(),
                result.modeledSinks(),
                result.totalSinks(),
                result.routingConnectivityPercent(),
                result.status(),
                result.elapsedMilliseconds()
        );
    }

    // ==========================================
    // REPORT EXPORT ENGINE
    // ==========================================

    private static void exportReports(
            Map<String, Result> logicalResults,
            Result routedAlu,
            List<Result> budgetSweep
    ) throws Exception {

        Files.createDirectories(REPORT_DIRECTORY);

        Result logicalAlu =
                logicalResults.get("alu_4bit");

        // REPORT 1: COMPLETE SUMMARY

        StringBuilder summary = new StringBuilder(
                "SILICONROUTE V18 - DESIGN QUALITY REPORT\n\n"
        );

        for (Result result : logicalResults.values()) {

            summary.append(
                    createSummary(result)
            ).append('\n');
        }

        summary.append(createSummary(routedAlu));

        Files.writeString(
                REPORT_DIRECTORY.resolve(
                        "ppa_summary.txt"
                ),
                summary
        );

        // REPORT 2: FIVE DESIGN COMPARISON

        StringBuilder comparison =
                new StringBuilder(
                        comparisonHeader()
                );

        for (Result result : logicalResults.values()) {

            comparisonRow(comparison, result);
        }

        Files.writeString(
                REPORT_DIRECTORY.resolve(
                        "ppa_design_comparison.csv"
                ),
                comparison
        );

        // REPORT 3: ALU LOGICAL AND ROUTED COMPARISON

        StringBuilder aluComparison =
                new StringBuilder(
                        comparisonHeader()
                );

        comparisonRow(
                aluComparison,
                logicalAlu
        );

        comparisonRow(
                aluComparison,
                routedAlu
        );

        Files.writeString(
                REPORT_DIRECTORY.resolve(
                        "alu_quality_comparison.csv"
                ),
                aluComparison
        );

        // REPORT 4: TIMING BUDGET SWEEP

        StringBuilder sweep = new StringBuilder(
                "Module,Budget_ps,Delay_ps,"
                + "Worst_Output_Slack_ps,"
                + "WNS_ps,TNS_ps,"
                + "Violating_Endpoints,"
                + "Timing_Status\n"
        );

        for (Result result : budgetSweep) {

            csv(
                    sweep,
                    result.moduleName(),
                    result.timing().budgetPs(),
                    result.criticalDelayPs(),
                    result.timing().worstOutputSlackPs(),
                    result.timing().worstNegativeSlackPs(),
                    result.timing().totalNegativeSlackPs(),
                    result.timing().violatingEndpointCount(),
                    result.timing().status()
            );
        }

        Files.writeString(
                REPORT_DIRECTORY.resolve(
                        "alu_timing_budget_sweep.csv"
                ),
                sweep
        );

        // REPORT 5: ALU QUALITY INDICATORS

        StringBuilder indicators = new StringBuilder(
                "Indicator,Value,Unit,Scope\n"
        );

        csv(
                indicators,
                "Physical_Cells",
                routedAlu.gateCount(),
                "count",
                "V17 placement"
        );

        csv(
                indicators,
                "Total_Cell_Area",
                routedAlu.cellArea(),
                "abstract area-unit",
                "V17 placement"
        );

        csv(
                indicators,
                "Connected_Sinks",
                routedAlu.modeledSinks(),
                "count",
                "V17 routing"
        );

        csv(
                indicators,
                "Disconnected_Sinks",
                routedAlu.disconnectedSinks(),
                "count",
                "V17 routing"
        );

        csv(
                indicators,
                "Routing_Connectivity",
                routedAlu.routingConnectivityPercent(),
                "percent",
                "V17 routing"
        );

        csv(
                indicators,
                "Logical_Critical_Delay",
                logicalAlu.criticalDelayPs(),
                "ps",
                "Abstract logical estimate"
        );

        csv(
                indicators,
                "Logical_Power_Delay_Product",
                logicalAlu.powerDelayProductAj(),
                "aJ",
                "Abstract logical estimate"
        );

        csv(
                indicators,
                "Routed_Power_Subtotal",
                routedAlu.power().totalPowerUw(),
                "uW",
                "Partial routed resources and full leakage"
        );

        csv(
                indicators,
                "Physical_PPA_Completion",
                routedAlu.hasCompletePpa(),
                "boolean",
                "Abstract routing model"
        );

        csv(
                indicators,
                "Technology_Signoff",
                "NOT_PERFORMED",
                "",
                "Manufacturing"
        );

        Files.writeString(
                REPORT_DIRECTORY.resolve(
                        "alu_quality_indicators.csv"
                ),
                indicators
        );
    }

    // ==========================================
    // TEST UTILITIES
    // ==========================================

    private static void test(
            String name,
            boolean condition
    ) {

        if (!condition) {

            throw new AssertionError(
                    "TEST FAILED: " + name
            );
        }

        passedTests++;

        System.out.printf(
                "TEST %02d PASSED | %s%n",
                passedTests,
                name
        );
    }

    // ==========================================
    // MAIN METHOD
    // ==========================================

    public static void main(
            String[] args
    ) throws Exception {

        Locale.setDefault(Locale.US);

        passedTests = 0;

        long started = System.nanoTime();

        System.out.println(
                "=========================================="
        );

        System.out.println(
                "SILICONROUTE V18 - DESIGN QUALITY ANALYZER"
        );

        System.out.println("DAY 19 - STEP 6");

        System.out.println(
                "=========================================="
        );

        TimingLibrary library =
                TimingLibrary.defaults();

        String[] designs = {

                "simple_and",

                "half_adder",

                "full_adder",

                "ripple_carry_adder",

                "alu_4bit"
        };

        int[] expectedGates = {

                1, 2, 5, 20, 119
        };

        int[] expectedNets = {

                3, 4, 8, 29, 130
        };

        int[] expectedSinks = {

                3, 6, 12, 45, 245
        };

        long[] expectedAreas = {

                9, 24, 48, 192, 1017
        };

        Map<String, Result> logicalResults =
                new LinkedHashMap<>();

        WireDelayEstimator.Result aluWire = null;

        int combinedCells = 0;

        int combinedNets = 0;

        int combinedPins = 0;

        long combinedCellArea = 0;

        // ======================================
        // PHASE 1: REAL HARDWARE PPA ANALYSIS
        // ======================================

        System.out.println(
                "\nPHASE 1: FIVE REAL HARDWARE DESIGNS"
        );

        for (int index = 0;
                index < designs.length;
                index++) {

            String module = designs[index];

            WireDelayEstimator.Result wire;

            if (module.equals("alu_4bit")) {

                var v17 =
                        RoutingClosureValidator.loadData();

                TimingGraph graph =
                        TimingGraph.build(
                                v17.access().getNetlist(),
                                library,
                                v17.finalResult()
                                        .connectedPins()
                        );

                wire = WireDelayEstimator.estimate(
                        graph,
                        v17.finalPaths()
                );

                aluWire = wire;

            } else {

                var design =
                        new YosysNetlistImporter()
                                .importNetlist(
                                        ROOT.resolve(
                                                module
                                                + ".json"
                                        )
                                );

                var physical =
                        PhysicalNetlistBuilder.build(
                                design
                        );

                TimingGraph graph =
                        TimingGraph.build(
                                physical,
                                library
                        );

                wire =
                        WireDelayEstimator.estimate(
                                graph
                        );
            }

            Result result = analyze(
                    wire,
                    Mode.LOGICAL_ESTIMATE
            );

            logicalResults.put(module, result);

            combinedCells += result.gateCount();

            combinedNets += result.netCount();

            combinedPins += result.pinCount();

            combinedCellArea += result.cellArea();

            test(
                    module + " hardware inventory",
                    result.gateCount()
                            == expectedGates[index]
                    && result.netCount()
                            == expectedNets[index]
            );

            test(
                    module + " sink coverage",
                    result.totalSinks()
                            == expectedSinks[index]
                    && result.modeledSinks()
                            == expectedSinks[index]
            );

            test(
                    module + " actual cell area",
                    result.cellArea()
                            == expectedAreas[index]
            );

            test(
                    module + " physical area accounting",
                    result.freeArea() >= 0
                    && result.utilizationPercent() > 0
                    && result.utilizationPercent() <= 100
            );

            test(
                    module + " complete logical timing",
                    result.timing()
                            .hasCompleteEndpointTiming()
                    && StaticTimingAnalyzer
                            .verifyRecurrence(
                                    result.timing()
                            )
            );

            test(
                    module + " power accounting",
                    PowerEstimator.verifyPowerAccounting(
                            result.power()
                    )
            );

            test(
                    module + " independent PPA equations",
                    verifyQualityAccounting(result)
            );

            test(
                    module + " correct estimate classification",
                    result.hasCompletePpa()
                    && result.status().equals(
                            "LOGICAL_PPA_ESTIMATE"
                    )
                    && Double.isNaN(
                            result.routingConnectivityPercent()
                    )
            );
        }

        test(
                "Combined five-design inventory",
                combinedCells == 147
                && combinedNets == 174
                && combinedPins == 485
                && combinedCellArea == 1290
        );

        if (aluWire == null) {

            throw new IllegalStateException(
                    "Missing ALU timing data"
            );
        }

        Result logicalAlu =
                logicalResults.get("alu_4bit");

        // ======================================
        // PHASE 2: ACTUAL ALU ROUTED PPA
        // ======================================

        System.out.println(
                "\nPHASE 2: ACTUAL V17 ALU ROUTING"
        );

        Result routedAlu = analyze(
                aluWire,
                Mode.ROUTED_STRICT
        );

        test(
                "Actual ALU physical inventory",
                routedAlu.gateCount() == 119
                && routedAlu.netCount() == 130
                && routedAlu.pinCount() == 375
        );

        test(
                "Actual 79.5918 percent connectivity",
                routedAlu.modeledSinks() == 195
                && routedAlu.totalSinks() == 245
                && close(
                        routedAlu.routingConnectivityPercent(),
                        195.0 * 100.0 / 245.0
                )
        );

        test(
                "All 50 open sink connections identified",
                routedAlu.disconnectedSinks() == 50
                && routedAlu.timing().missingArcCount() == 50
        );

        test(
                "Actual ALU placement preserved",
                routedAlu.cellArea() == 1017
                && routedAlu.dieWidth() == 64
                && routedAlu.dieHeight() == 45
                && routedAlu.dieArea() == 2880
        );

        test(
                "Actual routed geometry preserved",
                aluWire.totalRoutedWireLength() == 5017
                && aluWire.totalRoutedVias() == 686
        );

        test(
                "Incomplete physical PPA identified",
                !routedAlu.hasCompletePpa()
        );

        test(
                "Unavailable full physical metrics withheld",
                Double.isNaN(
                        routedAlu.powerDelayProductAj()
                )
                && Double.isNaN(
                        routedAlu.areaDelayProduct()
                )
                && Double.isNaN(
                        routedAlu.estimatedFrequencyGHz()
                )
        );

        test(
                "Routed resource power independently verified",
                verifyQualityAccounting(routedAlu)
                && Double.isFinite(
                        routedAlu.power().totalPowerUw()
                )
        );

        test(
                "Cell leakage preserved between modes",
                close(
                        logicalAlu.power().leakagePowerUw(),
                        routedAlu.power().leakagePowerUw()
                )
        );

        test(
                "Correct incomplete physical classification",
                routedAlu.status().equals(
                        "INCOMPLETE_ROUTED_PPA"
                )
        );

        // ======================================
        // PHASE 3: TIMING CONSTRAINT SENSITIVITY
        // ======================================

        System.out.println(
                "\nPHASE 3: TIMING BUDGET SENSITIVITY"
        );

        double logicalDelay =
                logicalAlu.criticalDelayPs();

        Result tightBudget = analyze(
                aluWire,
                Mode.LOGICAL_ESTIMATE,
                logicalDelay * 0.50
        );

        Result criticalBudget = analyze(
                aluWire,
                Mode.LOGICAL_ESTIMATE,
                logicalDelay
        );

        Result relaxedBudget = analyze(
                aluWire,
                Mode.LOGICAL_ESTIMATE,
                logicalDelay * 2.0
        );

        List<Result> budgetSweep = List.of(

                tightBudget,

                criticalBudget,

                relaxedBudget,

                logicalAlu
        );

        test(
                "Tight timing budget detects violations",
                tightBudget.timing()
                        .violatingEndpointCount() > 0
                && tightBudget.timing()
                        .worstNegativeSlackPs() < 0
        );

        test(
                "Relaxed timing budget clears violations",
                relaxedBudget.timing()
                        .violatingEndpointCount() == 0
        );

        test(
                "Timing constraints do not change circuit delay",
                close(
                        tightBudget.criticalDelayPs(),
                        logicalDelay
                )
                && close(
                        relaxedBudget.criticalDelayPs(),
                        logicalDelay
                )
        );

        test(
                "Timing constraints do not change assumed power",
                close(
                        tightBudget.power().totalPowerUw(),
                        logicalAlu.power().totalPowerUw()
                )
                && close(
                        relaxedBudget.power().totalPowerUw(),
                        logicalAlu.power().totalPowerUw()
                )
        );

        // ======================================
        // PHASE 4: PPA COMPARISON
        // ======================================

        System.out.println(
                "\n=========================================="
        );

        System.out.println(
                "FIVE HARDWARE DESIGN PPA COMPARISON"
        );

        System.out.println(
                "=========================================="
        );

        System.out.printf(
                "%-22s %8s %12s %12s %12s%n",
                "Module",
                "Area",
                "Delay ps",
                "Power uW",
                "PDP aJ"
        );

        for (Result result : logicalResults.values()) {

            System.out.printf(
                    "%-22s %8d %12.4f %12.4f %12.4f%n",
                    result.moduleName(),
                    result.cellArea(),
                    result.criticalDelayPs(),
                    result.power().totalPowerUw(),
                    result.powerDelayProductAj()
            );
        }

        System.out.println();

        System.out.println(
                createSummary(logicalAlu)
        );

        System.out.println(
                createSummary(routedAlu)
        );

        // ======================================
        // TIMING BUDGET COMPARISON
        // ======================================

        System.out.println(
                "\nALU TIMING BUDGET SWEEP"
        );

        System.out.println(
                "------------------------------------------"
        );

        System.out.printf(
                "%12s %12s %12s %12s%n",
                "Budget ps",
                "Delay ps",
                "WNS ps",
                "Violations"
        );

        for (Result result : budgetSweep) {

            System.out.printf(
                    "%12.4f %12.4f %12.4f %12d%n",
                    result.timing().budgetPs(),
                    result.criticalDelayPs(),
                    result.timing().worstNegativeSlackPs(),
                    result.timing().violatingEndpointCount()
            );
        }

        // ======================================
        // PHASE 5: EXPORT
        // ======================================

        System.out.println(
                "\nPHASE 5: PPA REPORT EXPORT"
        );

        exportReports(
                logicalResults,
                routedAlu,
                budgetSweep
        );

        String[] reports = {

                "ppa_summary.txt",

                "ppa_design_comparison.csv",

                "alu_quality_comparison.csv",

                "alu_timing_budget_sweep.csv",

                "alu_quality_indicators.csv"
        };

        boolean exportsValid = true;

        for (String file : reports) {

            Path path =
                    REPORT_DIRECTORY.resolve(file);

            boolean valid =
                    Files.isRegularFile(path)
                    && Files.size(path) > 0;

            exportsValid &= valid;

            if (valid) {

                System.out.println(
                        "EXPORTED: " + file
                );
            }
        }

        test(
                "All five PPA reports exported",
                exportsValid
        );

        // ======================================
        // FINAL VERIFICATION
        // ======================================

        System.out.println(
                "\n=========================================="
        );

        System.out.printf(
                "ALL %d DESIGN QUALITY TESTS PASSED!%n",
                passedTests
        );

        System.out.println(
                "=========================================="
        );

        System.out.println(
                "ALL FIVE HARDWARE DESIGNS ANALYZED!"
        );

        System.out.println(
                "COMBINED PHYSICAL CELLS: "
                + combinedCells
        );

        System.out.println(
                "COMBINED ELECTRICAL NETS: "
                + combinedNets
        );

        System.out.println(
                "COMBINED PHYSICAL PINS: "
                + combinedPins
        );

        System.out.println(
                "COMBINED CELL AREA: "
                + combinedCellArea
        );

        System.out.println(
                "ALU DIE AREA: "
                + routedAlu.dieArea()
        );

        System.out.println(
                "ALU CELL AREA: "
                + routedAlu.cellArea()
        );

        System.out.printf(
                "ALU DIE UTILIZATION: %.4f%%%n",
                routedAlu.utilizationPercent()
        );

        System.out.printf(
                "ALU ACTUAL ROUTING: %.4f%%%n",
                routedAlu.routingConnectivityPercent()
        );

        System.out.println(
                "ALU CONNECTED SINKS: 195 / 245"
        );

        System.out.println(
                "ALU REMAINING OPEN SINKS: "
                + routedAlu.disconnectedSinks()
        );

        System.out.println(
                "LOGICAL PPA ANALYSIS: COMPLETE"
        );

        System.out.println(
                "PHYSICAL PPA ANALYSIS: INCOMPLETE"
        );

        System.out.println(
                "TIMING AND POWER INTEGRATION: VERIFIED"
        );

        System.out.println(
                "PPA ACCOUNTING: VERIFIED"
        );

        System.out.println(
                "TIMING BUDGET SENSITIVITY: VERIFIED"
        );

        System.out.println(
                "REPORTS EXPORTED: " + reports.length
        );

        System.out.println(
                "REPORT DIRECTORY: "
                + REPORT_DIRECTORY
        );

        System.out.println(
                "MANUFACTURING SIGN-OFF: NOT PERFORMED"
        );

        System.out.printf(
                "TOTAL EXECUTION TIME: %.4f seconds%n",
                (System.nanoTime() - started)
                        / 1_000_000_000.0
        );

        System.out.println(
                "\nSILICONROUTE PPA ANALYSIS ENGINE READY!"
        );

        System.out.println(
                "\nDAY 19 STEP 6 COMPLETE!"
        );

        System.out.println(
                "\nNEXT: TimingPowerVisualizer.java"
        );

        System.out.println(
                "=========================================="
        );
    }
}