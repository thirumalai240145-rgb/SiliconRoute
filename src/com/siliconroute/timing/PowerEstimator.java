package com.siliconroute.timing;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import com.siliconroute.closure.RoutingClosureValidator;
import com.siliconroute.eda.YosysCell.BitRef;
import com.siliconroute.eda.YosysNetlistImporter;
import com.siliconroute.realrouting.PhysicalNetlistBuilder;

public final class PowerEstimator {

    private static final Path ROOT = Path.of(
            System.getProperty("user.home"),
            "Documents",
            "SiliconRoute_EDA"
    );

    private static final Path REPORT_DIRECTORY =
            ROOT.resolve("power_estimation_reports");

    private static int passedTests = 0;

    // ==========================================
    // POWER ANALYSIS MODES
    // ==========================================

    public enum Mode {

        LOGICAL_ESTIMATE,

        ROUTED_RESOURCE_ESTIMATE
    }

    // ==========================================
    // OPERATING SCENARIO
    // ==========================================

    public record Scenario(
            String name,
            double frequencyGHz,
            double activity
    ) {

        public Scenario {

            if (name == null || name.isBlank()) {
                throw new IllegalArgumentException(
                        "Scenario name is required"
                );
            }

            if (!Double.isFinite(frequencyGHz)
                    || frequencyGHz <= 0) {

                throw new IllegalArgumentException(
                        "Frequency must be positive"
                );
            }

            if (!Double.isFinite(activity)
                    || activity < 0
                    || activity > 1) {

                throw new IllegalArgumentException(
                        "Activity must be between 0 and 1"
                );
            }
        }

        public static Scenario defaults(TimingLibrary library) {

            return new Scenario(
                    "NOMINAL",
                    library.getTechnology().frequencyGHz(),
                    0.20
            );
        }
    }

    // ==========================================
    // INDIVIDUAL NET POWER
    // ==========================================

    public record NetPower(
            BitRef bit,
            String netName,
            int totalSinks,
            int modeledSinks,
            double activity,
            double receiverCapacitanceFf,
            double wireCapacitanceFf,
            double receiverDynamicUw,
            double wireDynamicUw
    ) {

        public double totalCapacitanceFf() {

            return receiverCapacitanceFf
                    + wireCapacitanceFf;
        }

        public double dynamicPowerUw() {

            return receiverDynamicUw
                    + wireDynamicUw;
        }
    }

    // ==========================================
    // INDIVIDUAL CELL LEAKAGE
    // ==========================================

    public record CellPower(
            String instanceName,
            String gateType,
            double leakageUw
    ) {
    }

    // ==========================================
    // IMMUTABLE POWER RESULT
    // ==========================================

    public record Result(
            WireDelayEstimator.Result wireResult,
            Mode mode,
            Scenario scenario,
            Map<BitRef, NetPower> nets,
            List<CellPower> cells,
            double elapsedMilliseconds
    ) {

        public Result {

            nets = Collections.unmodifiableMap(
                    new LinkedHashMap<>(nets)
            );

            cells = List.copyOf(cells);
        }

        public TimingGraph graph() {

            return wireResult.graph();
        }

        public String moduleName() {

            return graph().getModuleName();
        }

        public double voltage() {

            return graph()
                    .getLibrary()
                    .getTechnology()
                    .voltage();
        }

        public int totalSinks() {

            return nets.values()
                    .stream()
                    .mapToInt(NetPower::totalSinks)
                    .sum();
        }

        public int modeledSinks() {

            return nets.values()
                    .stream()
                    .mapToInt(NetPower::modeledSinks)
                    .sum();
        }

        public double coveragePercent() {

            if (totalSinks() == 0) {
                return 100.0;
            }

            return 100.0 * modeledSinks()
                    / totalSinks();
        }

        public double receiverCapacitanceFf() {

            return nets.values()
                    .stream()
                    .mapToDouble(
                            NetPower::receiverCapacitanceFf
                    )
                    .sum();
        }

        public double wireCapacitanceFf() {

            return nets.values()
                    .stream()
                    .mapToDouble(
                            NetPower::wireCapacitanceFf
                    )
                    .sum();
        }

        public double totalCapacitanceFf() {

            return receiverCapacitanceFf()
                    + wireCapacitanceFf();
        }

        public double receiverDynamicUw() {

            return nets.values()
                    .stream()
                    .mapToDouble(
                            NetPower::receiverDynamicUw
                    )
                    .sum();
        }

        public double wireDynamicUw() {

            return nets.values()
                    .stream()
                    .mapToDouble(
                            NetPower::wireDynamicUw
                    )
                    .sum();
        }

        public double dynamicPowerUw() {

            return receiverDynamicUw()
                    + wireDynamicUw();
        }

        public double leakagePowerUw() {

            return cells.stream()
                    .mapToDouble(CellPower::leakageUw)
                    .sum();
        }

        public double totalPowerUw() {

            return dynamicPowerUw()
                    + leakagePowerUw();
        }

        public double energyPerReferenceCycleFj() {

            return totalPowerUw()
                    / scenario.frequencyGHz();
        }

        public double dynamicPowerPercent() {

            if (totalPowerUw() == 0) {
                return 0;
            }

            return dynamicPowerUw()
                    * 100.0
                    / totalPowerUw();
        }

        public List<NetPower> topNets(int limit) {

            if (limit < 0) {

                throw new IllegalArgumentException(
                        "Limit cannot be negative"
                );
            }

            return nets.values()
                    .stream()
                    .sorted(
                            Comparator
                                    .comparingDouble(
                                            NetPower::dynamicPowerUw
                                    )
                                    .reversed()
                                    .thenComparing(
                                            NetPower::netName
                                    )
                    )
                    .limit(limit)
                    .toList();
        }

        public String status() {

            if (mode == Mode.LOGICAL_ESTIMATE) {

                return "FULL_LOGICAL_POWER_ESTIMATE";
            }

            if (modeledSinks() < totalSinks()) {

                return "PARTIAL_ROUTED_RESOURCE_ESTIMATE";
            }

            return "CONNECTED_ROUTED_RESOURCE_ESTIMATE";
        }
    }

    // ==========================================
    // POWER EQUATION
    // ==========================================

    public static double switchingPowerUw(
            double capacitanceFf,
            double voltage,
            double frequencyGHz,
            double activity
    ) {

        if (!Double.isFinite(capacitanceFf)
                || capacitanceFf < 0) {

            throw new IllegalArgumentException(
                    "Invalid capacitance"
            );
        }

        if (!Double.isFinite(voltage)
                || voltage <= 0) {

            throw new IllegalArgumentException(
                    "Invalid voltage"
            );
        }

        if (!Double.isFinite(frequencyGHz)
                || frequencyGHz <= 0) {

            throw new IllegalArgumentException(
                    "Invalid frequency"
            );
        }

        if (!Double.isFinite(activity)
                || activity < 0
                || activity > 1) {

            throw new IllegalArgumentException(
                    "Invalid switching activity"
            );
        }

        return activity
                * capacitanceFf
                * voltage
                * voltage
                * frequencyGHz;
    }

    // ==========================================
    // MAIN POWER ESTIMATION ENGINE
    // ==========================================

    public static Result estimate(
            WireDelayEstimator.Result wireResult,
            Mode mode
    ) {

        return estimate(
                wireResult,
                mode,
                Scenario.defaults(
                        wireResult.graph().getLibrary()
                )
        );
    }

    public static Result estimate(
            WireDelayEstimator.Result wireResult,
            Mode mode,
            Scenario scenario
    ) {

        long started = System.nanoTime();

        if (wireResult == null
                || mode == null
                || scenario == null) {

            throw new IllegalArgumentException(
                    "Power estimation arguments are required"
            );
        }

        TimingGraph graph = wireResult.graph();

        TimingLibrary library = graph.getLibrary();

        double voltage = library
                .getTechnology()
                .voltage();

        if (mode == Mode.ROUTED_RESOURCE_ESTIMATE
                && !graph.isPhysicalStatusKnown()) {

            throw new IllegalArgumentException(
                    "Actual routed resources are required"
            );
        }

        Map<BitRef, NetPower> powers =
                new LinkedHashMap<>();

        // ======================================
        // ELECTRICAL NET POWER
        // ======================================

        for (var net : wireResult.netEstimates().values()) {

            double receiverCapacitance;

            double wireCapacitance;

            int modeledSinks;

            if (mode == Mode.LOGICAL_ESTIMATE) {

                receiverCapacitance =
                        net.totalReceiverLoadFf();

                wireCapacitance =
                        net.estimatedWireCapacitanceFf();

                modeledSinks = net.sinkCount();

            } else {

                if (!net.physicalStatusKnown()) {

                    throw new IllegalArgumentException(
                            "Missing physical data for "
                                    + net.netName()
                    );
                }

                receiverCapacitance =
                        net.connectedReceiverLoadFf();

                wireCapacitance =
                        net.routedWireCapacitanceFf();

                modeledSinks = net.connectedSinks();
            }

            double receiverPower = switchingPowerUw(
                    receiverCapacitance,
                    voltage,
                    scenario.frequencyGHz(),
                    scenario.activity()
            );

            double wirePower = switchingPowerUw(
                    wireCapacitance,
                    voltage,
                    scenario.frequencyGHz(),
                    scenario.activity()
            );

            NetPower power = new NetPower(
                    net.bit(),
                    net.netName(),
                    net.sinkCount(),
                    modeledSinks,
                    scenario.activity(),
                    receiverCapacitance,
                    wireCapacitance,
                    receiverPower,
                    wirePower
            );

            powers.put(net.bit(), power);
        }

        // ======================================
        // CELL LEAKAGE
        // Count each physical cell exactly once.
        // ======================================

        Map<String, CellPower> uniqueCells =
                new LinkedHashMap<>();

        for (TimingGraph.Arc arc : graph.getArcs()) {

            if (!arc.isCellArc()) {
                continue;
            }

            TimingGraph.Node outputNode =
                    graph.getNode(arc.to());

            String instanceName =
                    outputNode.ownerName();

            String gateType =
                    outputNode.gateType();

            double leakage = library
                    .getModel(gateType)
                    .leakagePowerUw();

            CellPower cell = new CellPower(
                    instanceName,
                    gateType,
                    leakage
            );

            CellPower previous = uniqueCells.putIfAbsent(
                    instanceName,
                    cell
            );

            if (previous != null
                    && !previous.gateType().equals(gateType)) {

                throw new IllegalStateException(
                        "Inconsistent cell type: "
                                + instanceName
                );
            }
        }

        if (uniqueCells.size()
                != graph.getNetlist().getGateCount()) {

            throw new IllegalStateException(
                    "Cell leakage coverage mismatch"
            );
        }

        double elapsed =
                (System.nanoTime() - started)
                        / 1_000_000.0;

        return new Result(
                wireResult,
                mode,
                scenario,
                powers,
                new ArrayList<>(uniqueCells.values()),
                elapsed
        );
    }

    // ==========================================
    // INDEPENDENT POWER ACCOUNTING
    // ==========================================

    public static boolean verifyPowerAccounting(
            Result result
    ) {

        double expectedReceiverPower =
                result.scenario().activity()
                        * result.receiverCapacitanceFf()
                        * Math.pow(result.voltage(), 2)
                        * result.scenario().frequencyGHz();

        double expectedWirePower =
                result.scenario().activity()
                        * result.wireCapacitanceFf()
                        * Math.pow(result.voltage(), 2)
                        * result.scenario().frequencyGHz();

        double expectedTotal =
                expectedReceiverPower
                        + expectedWirePower
                        + result.leakagePowerUw();

        return close(
                expectedReceiverPower,
                result.receiverDynamicUw()
        )
                && close(
                        expectedWirePower,
                        result.wireDynamicUw()
                )
                && close(
                        expectedTotal,
                        result.totalPowerUw()
                );
    }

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

    // ==========================================
    // CONSOLE REPORT
    // ==========================================

    private static String format(double number) {

        return String.format(
                Locale.US,
                "%.4f",
                number
        );
    }

    public static String createSummary(Result result) {

        StringBuilder text = new StringBuilder();

        text.append(
                "==========================================\n"
        );

        text.append("POWER ESTIMATION RESULT\n");

        text.append(
                "==========================================\n"
        );

        text.append("Module: ")
                .append(result.moduleName())
                .append('\n');

        text.append("Mode: ")
                .append(result.mode())
                .append('\n');

        text.append("Scenario: ")
                .append(result.scenario().name())
                .append('\n');

        text.append("Physical cells: ")
                .append(result.cells().size())
                .append('\n');

        text.append("Electrical nets: ")
                .append(result.nets().size())
                .append('\n');

        text.append("Voltage: ")
                .append(format(result.voltage()))
                .append(" V\n");

        text.append("Frequency: ")
                .append(
                        format(
                                result.scenario()
                                        .frequencyGHz()
                        )
                )
                .append(" GHz\n");

        text.append("Assumed switching activity: ")
                .append(
                        format(
                                result.scenario()
                                        .activity()
                        )
                )
                .append('\n');

        text.append("\nCAPACITANCE ANALYSIS\n");

        text.append("------------------------------------------\n");

        text.append("Receiver capacitance: ")
                .append(
                        format(
                                result.receiverCapacitanceFf()
                        )
                )
                .append(" fF\n");

        text.append("Wire capacitance: ")
                .append(
                        format(
                                result.wireCapacitanceFf()
                        )
                )
                .append(" fF\n");

        text.append("Total modeled capacitance: ")
                .append(
                        format(
                                result.totalCapacitanceFf()
                        )
                )
                .append(" fF\n");

        text.append("\nPOWER BREAKDOWN\n");

        text.append("------------------------------------------\n");

        text.append("Receiver dynamic power: ")
                .append(
                        format(
                                result.receiverDynamicUw()
                        )
                )
                .append(" uW\n");

        text.append("Wire dynamic power: ")
                .append(
                        format(
                                result.wireDynamicUw()
                        )
                )
                .append(" uW\n");

        text.append("Total modeled dynamic power: ")
                .append(
                        format(
                                result.dynamicPowerUw()
                        )
                )
                .append(" uW\n");

        text.append("Full-design modeled cell leakage: ")
                .append(
                        format(
                                result.leakagePowerUw()
                        )
                )
                .append(" uW\n");

        text.append("Modeled power subtotal: ")
                .append(
                        format(
                                result.totalPowerUw()
                        )
                )
                .append(" uW\n");

        text.append("Energy per reference cycle: ")
                .append(
                        format(
                                result.energyPerReferenceCycleFj()
                        )
                )
                .append(" fJ\n");

        text.append("\nCOVERAGE AND VALIDATION\n");

        text.append("------------------------------------------\n");

        text.append("Modeled sink endpoints: ")
                .append(result.modeledSinks())
                .append(" / ")
                .append(result.totalSinks())
                .append('\n');

        text.append("Sink modeling coverage: ")
                .append(format(result.coveragePercent()))
                .append("%\n");

        text.append("Power accounting: ")
                .append(
                        verifyPowerAccounting(result)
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

        text.append("\nTechnology model: ABSTRACT\n");

        text.append(
                "Switching activity: ASSUMED, NOT SIMULATED\n"
        );

        text.append(
                "Cell internal dynamic power: NOT MODELED\n"
        );

        text.append(
                "Glitch power: NOT MODELED\n"
        );

        text.append(
                "Manufacturing power sign-off: NOT PERFORMED\n"
        );

        if (result.mode()
                == Mode.ROUTED_RESOURCE_ESTIMATE) {

            text.append(
                    "Includes routed-resource switching "
                            + "power and full-design leakage.\n"
            );

            text.append(
                    "Not a complete functional-chip "
                            + "power measurement.\n"
            );
        }

        return text.toString();
    }

    // ==========================================
    // CSV EXPORT UTILITIES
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

            String value =
                    String.valueOf(values[index]);

            text.append('"')
                    .append(
                            value.replace("\"", "\"\"")
                    )
                    .append('"');
        }

        text.append('\n');
    }

    private static void comparisonRow(
            StringBuilder text,
            Result result
    ) {

        csv(
                text,
                result.moduleName(),
                result.mode(),
                result.scenario().name(),
                result.cells().size(),
                result.nets().size(),
                result.modeledSinks(),
                result.totalSinks(),
                result.coveragePercent(),
                result.voltage(),
                result.scenario().frequencyGHz(),
                result.scenario().activity(),
                result.receiverCapacitanceFf(),
                result.wireCapacitanceFf(),
                result.receiverDynamicUw(),
                result.wireDynamicUw(),
                result.dynamicPowerUw(),
                result.leakagePowerUw(),
                result.totalPowerUw(),
                result.energyPerReferenceCycleFj(),
                result.status(),
                result.elapsedMilliseconds()
        );
    }

    private static void exportReports(
            Map<String, Result> logicalResults,
            Result routedAlu,
            List<Result> sensitivity
    ) throws Exception {

        Files.createDirectories(REPORT_DIRECTORY);

        // REPORT 1: SUMMARY

        StringBuilder summary = new StringBuilder();

        summary.append(
                "SILICONROUTE V18 - POWER ESTIMATION ENGINE\n\n"
        );

        summary.append(
                createSummary(
                        logicalResults.get("alu_4bit")
                )
        );

        summary.append('\n');

        summary.append(createSummary(routedAlu));

        Files.writeString(
                REPORT_DIRECTORY.resolve("power_summary.txt"),
                summary
        );

        // REPORT 2: ALL DESIGN COMPARISON

        StringBuilder comparison = new StringBuilder(
                "Module,Mode,Scenario,Cells,Nets,"
                + "Modeled_Sinks,Total_Sinks,Coverage_Percent,"
                + "Voltage_V,Frequency_GHz,Activity,"
                + "Receiver_Capacitance_fF,"
                + "Wire_Capacitance_fF,"
                + "Receiver_Dynamic_uW,Wire_Dynamic_uW,"
                + "Total_Dynamic_uW,Leakage_uW,"
                + "Modeled_Total_uW,Energy_Per_Cycle_fJ,"
                + "Status,Elapsed_ms\n"
        );

        for (Result result : logicalResults.values()) {

            comparisonRow(comparison, result);
        }

        comparisonRow(comparison, routedAlu);

        Files.writeString(
                REPORT_DIRECTORY.resolve(
                        "power_design_comparison.csv"
                ),
                comparison
        );

        // REPORT 3: INDIVIDUAL NET POWER

        StringBuilder netPower = new StringBuilder(
                "Mode,Bit,Net,Total_Sinks,Modeled_Sinks,"
                + "Activity,Receiver_Capacitance_fF,"
                + "Wire_Capacitance_fF,Total_Capacitance_fF,"
                + "Receiver_Dynamic_uW,Wire_Dynamic_uW,"
                + "Total_Dynamic_uW\n"
        );

        List<Result> aluResults = List.of(
                logicalResults.get("alu_4bit"),
                routedAlu
        );

        for (Result result : aluResults) {

            for (NetPower net : result.nets().values()) {

                csv(
                        netPower,
                        result.mode(),
                        net.bit(),
                        net.netName(),
                        net.totalSinks(),
                        net.modeledSinks(),
                        net.activity(),
                        net.receiverCapacitanceFf(),
                        net.wireCapacitanceFf(),
                        net.totalCapacitanceFf(),
                        net.receiverDynamicUw(),
                        net.wireDynamicUw(),
                        net.dynamicPowerUw()
                );
            }
        }

        Files.writeString(
                REPORT_DIRECTORY.resolve(
                        "alu_net_power_breakdown.csv"
                ),
                netPower
        );

        // REPORT 4: INDIVIDUAL CELL LEAKAGE

        StringBuilder leakage = new StringBuilder(
                "Instance,Gate_Type,Leakage_uW\n"
        );

        for (CellPower cell : routedAlu.cells()) {

            csv(
                    leakage,
                    cell.instanceName(),
                    cell.gateType(),
                    cell.leakageUw()
            );
        }

        Files.writeString(
                REPORT_DIRECTORY.resolve(
                        "alu_cell_leakage.csv"
                ),
                leakage
        );

        // REPORT 5: SENSITIVITY ANALYSIS

        StringBuilder sweep = new StringBuilder(
                "Scenario,Mode,Frequency_GHz,Activity,"
                + "Dynamic_Power_uW,Leakage_uW,"
                + "Modeled_Total_uW,Energy_Per_Cycle_fJ,"
                + "Coverage_Percent\n"
        );

        for (Result result : sensitivity) {

            csv(
                    sweep,
                    result.scenario().name(),
                    result.mode(),
                    result.scenario().frequencyGHz(),
                    result.scenario().activity(),
                    result.dynamicPowerUw(),
                    result.leakagePowerUw(),
                    result.totalPowerUw(),
                    result.energyPerReferenceCycleFj(),
                    result.coveragePercent()
            );
        }

        Files.writeString(
                REPORT_DIRECTORY.resolve(
                        "alu_power_sensitivity.csv"
                ),
                sweep
        );

        // REPORT 6: HIGHEST POWER NETS

        StringBuilder ranking = new StringBuilder(
                "Rank,Mode,Bit,Net,Modeled_Sinks,"
                + "Total_Capacitance_fF,Dynamic_Power_uW\n"
        );

        for (Result result : aluResults) {

            int rank = 1;

            for (NetPower net : result.topNets(20)) {

                csv(
                        ranking,
                        rank++,
                        result.mode(),
                        net.bit(),
                        net.netName(),
                        net.modeledSinks(),
                        net.totalCapacitanceFf(),
                        net.dynamicPowerUw()
                );
            }
        }

        Files.writeString(
                REPORT_DIRECTORY.resolve(
                        "alu_top_power_nets.csv"
                ),
                ranking
        );
    }

    // ==========================================
    // INTEGRATION TEST UTILITIES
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

    private static boolean rejects(Runnable action) {

        try {

            action.run();

            return false;

        } catch (IllegalArgumentException expected) {

            return true;
        }
    }

    private static boolean immutable(Runnable action) {

        try {

            action.run();

            return false;

        } catch (UnsupportedOperationException expected) {

            return true;
        }
    }

    private static boolean rankingValid(
            List<NetPower> powers
    ) {

        for (int index = 1;
                index < powers.size();
                index++) {

            if (powers.get(index).dynamicPowerUw()
                    > powers.get(index - 1).dynamicPowerUw()) {

                return false;
            }
        }

        return true;
    }

    // ==========================================
    // MAIN METHOD
    // ==========================================

    public static void main(String[] args) throws Exception {

        Locale.setDefault(Locale.US);

        passedTests = 0;

        long started = System.nanoTime();

        System.out.println(
                "=========================================="
        );

        System.out.println(
                "SILICONROUTE V18 - POWER ESTIMATION ENGINE"
        );

        System.out.println("DAY 19 - STEP 5");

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

        int[] expectedCells = {

                1, 2, 5, 20, 119
        };

        int[] expectedNets = {

                3, 4, 8, 29, 130
        };

        int[] expectedSinks = {

                3, 6, 12, 45, 245
        };

        Map<String, Result> logicalResults =
                new LinkedHashMap<>();

        WireDelayEstimator.Result aluWire = null;

        int combinedCells = 0;

        int combinedNets = 0;

        int combinedSinks = 0;

        // ======================================
        // PHASE 1: FIVE REAL HARDWARE DESIGNS
        // ======================================

        System.out.println(
                "\nPHASE 1: REAL HARDWARE POWER ESTIMATION"
        );

        for (int index = 0;
                index < designs.length;
                index++) {

            String module = designs[index];

            WireDelayEstimator.Result wire;

            if (module.equals("alu_4bit")) {

                var v17 =
                        RoutingClosureValidator.loadData();

                TimingGraph graph = TimingGraph.build(
                        v17.access().getNetlist(),
                        library,
                        v17.finalResult().connectedPins()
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
                        PhysicalNetlistBuilder.build(design);

                TimingGraph graph =
                        TimingGraph.build(
                                physical,
                                library
                        );

                wire = WireDelayEstimator.estimate(graph);
            }

            Result result = estimate(
                    wire,
                    Mode.LOGICAL_ESTIMATE
            );

            logicalResults.put(module, result);

            combinedCells += result.cells().size();

            combinedNets += result.nets().size();

            combinedSinks += result.totalSinks();

            test(
                    module + " cell coverage",
                    result.cells().size()
                            == expectedCells[index]
            );

            test(
                    module + " electrical net coverage",
                    result.nets().size()
                            == expectedNets[index]
            );

            test(
                    module + " sink coverage",
                    result.totalSinks()
                            == expectedSinks[index]
                    && result.modeledSinks()
                            == expectedSinks[index]
                    && close(
                            result.coveragePercent(),
                            100.0
                    )
            );

            test(
                    module + " receiver capacitance",
                    Double.isFinite(
                            result.receiverCapacitanceFf()
                    )
                    && result.receiverCapacitanceFf() > 0
            );

            test(
                    module + " wire capacitance",
                    Double.isFinite(
                            result.wireCapacitanceFf()
                    )
                    && result.wireCapacitanceFf() >= 0
            );

            test(
                    module + " cell leakage",
                    Double.isFinite(
                            result.leakagePowerUw()
                    )
                    && result.leakagePowerUw() > 0
            );

            test(
                    module + " independent power accounting",
                    verifyPowerAccounting(result)
            );
        }

        test(
                "Combined hardware inventory",
                combinedCells == 147
                && combinedNets == 174
                && combinedSinks == 311
        );

        if (aluWire == null) {

            throw new IllegalStateException(
                    "ALU timing data is missing"
            );
        }

        // ======================================
        // PHASE 2: ACTUAL V17 ALU REFERENCE
        // ======================================

        System.out.println(
                "\nPHASE 2: ACTUAL ALU ROUTED POWER"
        );

        Result logicalAlu =
                logicalResults.get("alu_4bit");

        Result routedAlu = estimate(
                aluWire,
                Mode.ROUTED_RESOURCE_ESTIMATE
        );

        test(
                "ALU full logical receiver capacitance",
                close(
                        logicalAlu.receiverCapacitanceFf(),
                        289.4
                )
        );

        test(
                "ALU modeled leakage equals 8.27 uW",
                close(
                        logicalAlu.leakagePowerUw(),
                        8.27
                )
        );

        test(
                "Actual 195 of 245 ALU connected sinks",
                routedAlu.modeledSinks() == 195
                && routedAlu.totalSinks() == 245
                && close(
                        routedAlu.coveragePercent(),
                        195.0 * 100.0 / 245.0
                )
        );

        test(
                "Actual V17 wire length and vias",
                aluWire.totalRoutedWireLength() == 5017
                && aluWire.totalRoutedVias() == 686
        );

        test(
                "Actual routed wire capacitance 1106.3 fF",
                close(
                        routedAlu.wireCapacitanceFf(),
                        1106.3
                )
        );

        test(
                "Modeled wire switching power 221.26 uW",
                close(
                        routedAlu.wireDynamicUw(),
                        221.26
                )
        );

        test(
                "Full cell leakage preserved in routed mode",
                close(
                        logicalAlu.leakagePowerUw(),
                        routedAlu.leakagePowerUw()
                )
        );

        test(
                "Routed receiver capacitance accounting",
                routedAlu.receiverCapacitanceFf()
                        <= logicalAlu.receiverCapacitanceFf()
        );

        test(
                "Partial routed power correctly identified",
                routedAlu.status().equals(
                        "PARTIAL_ROUTED_RESOURCE_ESTIMATE"
                )
        );

        test(
                "Routed power independently verified",
                verifyPowerAccounting(routedAlu)
        );

        // ======================================
        // PHASE 3: SENSITIVITY ANALYSIS
        // ======================================

        System.out.println(
                "\nPHASE 3: ACTIVITY AND FREQUENCY SWEEP"
        );

        double frequency =
                library.getTechnology().frequencyGHz();

        List<Result> sensitivity = new ArrayList<>();

        Result zeroActivity = estimate(
                aluWire,
                Mode.ROUTED_RESOURCE_ESTIMATE,
                new Scenario(
                        "ZERO_ACTIVITY",
                        frequency,
                        0.0
                )
        );

        Result lowActivity = estimate(
                aluWire,
                Mode.ROUTED_RESOURCE_ESTIMATE,
                new Scenario(
                        "LOW_ACTIVITY",
                        frequency,
                        0.10
                )
        );

        Result highActivity = estimate(
                aluWire,
                Mode.ROUTED_RESOURCE_ESTIMATE,
                new Scenario(
                        "HIGH_ACTIVITY",
                        frequency,
                        0.50
                )
        );

        Result fullActivity = estimate(
                aluWire,
                Mode.ROUTED_RESOURCE_ESTIMATE,
                new Scenario(
                        "FULL_ACTIVITY",
                        frequency,
                        1.0
                )
        );

        Result halfFrequency = estimate(
                aluWire,
                Mode.ROUTED_RESOURCE_ESTIMATE,
                new Scenario(
                        "HALF_FREQUENCY",
                        frequency / 2.0,
                        0.20
                )
        );

        Result doubleFrequency = estimate(
                aluWire,
                Mode.ROUTED_RESOURCE_ESTIMATE,
                new Scenario(
                        "DOUBLE_FREQUENCY",
                        frequency * 2.0,
                        0.20
                )
        );

        sensitivity.add(zeroActivity);

        sensitivity.add(lowActivity);

        sensitivity.add(routedAlu);

        sensitivity.add(highActivity);

        sensitivity.add(fullActivity);

        sensitivity.add(halfFrequency);

        sensitivity.add(doubleFrequency);

        test(
                "Zero switching activity removes dynamic power",
                close(
                        zeroActivity.dynamicPowerUw(),
                        0.0
                )
                && close(
                        zeroActivity.totalPowerUw(),
                        routedAlu.leakagePowerUw()
                )
        );

        test(
                "Full switching activity scales dynamic power",
                close(
                        fullActivity.dynamicPowerUw(),
                        routedAlu.dynamicPowerUw() * 5.0
                )
        );

        test(
                "Double frequency doubles dynamic power",
                close(
                        doubleFrequency.dynamicPowerUw(),
                        routedAlu.dynamicPowerUw() * 2.0
                )
        );

        test(
                "Half frequency halves dynamic power",
                close(
                        halfFrequency.dynamicPowerUw(),
                        routedAlu.dynamicPowerUw() / 2.0
                )
        );

        test(
                "Low activity halves dynamic power",
                close(
                        lowActivity.dynamicPowerUw(),
                        routedAlu.dynamicPowerUw() / 2.0
                )
        );

        test(
                "Reference-voltage leakage remains constant",
                sensitivity.stream().allMatch(
                        result -> close(
                                result.leakagePowerUw(),
                                routedAlu.leakagePowerUw()
                        )
                )
        );

        // ======================================
        // PHASE 4: VALIDATION
        // ======================================

        System.out.println(
                "\nPHASE 4: VALIDATION AND IMMUTABILITY"
        );

        test(
                "Invalid activity rejected",
                rejects(
                        () -> new Scenario(
                                "INVALID",
                                1.0,
                                1.5
                        )
                )
        );

        test(
                "Invalid frequency rejected",
                rejects(
                        () -> new Scenario(
                                "INVALID",
                                0,
                                0.2
                        )
                )
        );

        test(
                "Immutable net power results",
                immutable(
                        () -> routedAlu.nets().clear()
                )
        );

        test(
                "Immutable cell leakage results",
                immutable(
                        () -> routedAlu.cells().clear()
                )
        );

        test(
                "Highest power net ranking",
                routedAlu.topNets(10).size() == 10
                && rankingValid(
                        routedAlu.topNets(10)
                )
        );

        // ======================================
        // PHASE 5: REAL DESIGN COMPARISON
        // ======================================

        System.out.println(
                "\n=========================================="
        );

        System.out.println(
                "ALL FIVE REAL HARDWARE DESIGNS"
        );

        System.out.println(
                "=========================================="
        );

        System.out.printf(
                "%-22s %12s %12s %12s%n",
                "Module",
                "Dynamic uW",
                "Leakage uW",
                "Total uW"
        );

        for (Result result : logicalResults.values()) {

            System.out.printf(
                    "%-22s %12.4f %12.4f %12.4f%n",
                    result.moduleName(),
                    result.dynamicPowerUw(),
                    result.leakagePowerUw(),
                    result.totalPowerUw()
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
        // HIGHEST POWER NETS
        // ======================================

        System.out.println(
                "TOP 10 ALU ROUTED-RESOURCE POWER NETS"
        );

        System.out.println(
                "------------------------------------------"
        );

        int rank = 1;

        for (NetPower net : routedAlu.topNets(10)) {

            System.out.printf(
                    "%2d. %-30s | Cap=%.4f fF"
                            + " | Power=%.4f uW%n",
                    rank++,
                    net.netName(),
                    net.totalCapacitanceFf(),
                    net.dynamicPowerUw()
            );
        }

        // ======================================
        // SENSITIVITY REPORT
        // ======================================

        System.out.println(
                "\nPOWER SENSITIVITY ANALYSIS"
        );

        System.out.println(
                "------------------------------------------"
        );

        System.out.printf(
                "%-20s %10s %10s %12s %12s%n",
                "Scenario",
                "GHz",
                "Activity",
                "Dynamic",
                "Total"
        );

        for (Result result : sensitivity) {

            System.out.printf(
                    "%-20s %10.2f %10.2f %12.4f %12.4f%n",
                    result.scenario().name(),
                    result.scenario().frequencyGHz(),
                    result.scenario().activity(),
                    result.dynamicPowerUw(),
                    result.totalPowerUw()
            );
        }

        // ======================================
        // PHASE 6: CSV EXPORT
        // ======================================

        System.out.println(
                "\nPHASE 6: REPORT EXPORT"
        );

        exportReports(
                logicalResults,
                routedAlu,
                sensitivity
        );

        String[] exportedFiles = {

                "power_summary.txt",

                "power_design_comparison.csv",

                "alu_net_power_breakdown.csv",

                "alu_cell_leakage.csv",

                "alu_power_sensitivity.csv",

                "alu_top_power_nets.csv"
        };

        boolean exportsValid = true;

        for (String file : exportedFiles) {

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
                "All six power reports exported",
                exportsValid
        );

        // ======================================
        // FINAL VERIFICATION
        // ======================================

        System.out.println(
                "\n=========================================="
        );

        System.out.printf(
                "ALL %d POWER ESTIMATION TESTS PASSED!%n",
                passedTests
        );

        System.out.println(
                "=========================================="
        );

        System.out.println(
                "ALL FIVE REAL HARDWARE DESIGNS ANALYZED!"
        );

        System.out.println(
                "PHYSICAL CELLS: " + combinedCells
        );

        System.out.println(
                "ELECTRICAL NETS: " + combinedNets
        );

        System.out.println(
                "SINK ENDPOINTS: " + combinedSinks
        );

        System.out.printf(
                "ACTUAL ALU ROUTING COVERAGE: %.4f%%%n",
                routedAlu.coveragePercent()
        );

        System.out.printf(
                "ALU ROUTED WIRE CAPACITANCE: %.4f fF%n",
                routedAlu.wireCapacitanceFf()
        );

        System.out.printf(
                "ALU MODELED WIRE POWER: %.4f uW%n",
                routedAlu.wireDynamicUw()
        );

        System.out.printf(
                "ALU MODELED CELL LEAKAGE: %.4f uW%n",
                routedAlu.leakagePowerUw()
        );

        System.out.println(
                "POWER ACCOUNTING: VERIFIED"
        );

        System.out.println(
                "ACTIVITY SENSITIVITY: VERIFIED"
        );

        System.out.println(
                "FREQUENCY SENSITIVITY: VERIFIED"
        );

        System.out.println(
                "EXPORTED REPORTS: " + exportedFiles.length
        );

        System.out.println(
                "REPORT DIRECTORY: " + REPORT_DIRECTORY
        );

        System.out.printf(
                "TOTAL EXECUTION TIME: %.4f seconds%n",
                (System.nanoTime() - started)
                        / 1_000_000_000.0
        );

        System.out.println(
                "MANUFACTURING POWER SIGN-OFF: NOT PERFORMED"
        );

        System.out.println(
                "\nSILICONROUTE POWER ESTIMATION ENGINE READY!"
        );

        System.out.println(
                "\nDAY 19 STEP 5 COMPLETE!"
        );

        System.out.println(
                "\nNEXT: DesignQualityAnalyzer.java"
        );

        System.out.println(
                "=========================================="
        );
    }
}