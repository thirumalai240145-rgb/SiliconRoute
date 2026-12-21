package com.siliconroute.pinaccess;

import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

import javax.imageio.ImageIO;

import com.siliconroute.eda.YosysCell.BitRef;
import com.siliconroute.eda.YosysDesign;
import com.siliconroute.eda.YosysNetlistImporter;

import com.siliconroute.floorplan.RealGatePlacer.PlacedGate;

import com.siliconroute.realrouting.RoutingConfig;
import com.siliconroute.realrouting.RoutingGrid;
import com.siliconroute.realrouting.RoutingPin.GridPoint;


import com.siliconroute.realrouting.PhysicalNetlistBuilder;
import com.siliconroute.realrouting.PhysicalNetlistBuilder.PhysicalNetlist;

import com.siliconroute.realrouting.MultiLayerRouter;
import com.siliconroute.realrouting.MultiLayerRouter.RouterOptions;
import com.siliconroute.realrouting.MultiLayerRouter.DesignRoutingResult;

import com.siliconroute.optimization.RipUpRerouteEngine;
import com.siliconroute.optimization.RipUpRerouteEngine.RoutingState;

import com.siliconroute.pinaccess.AccessAwareNetlistBuilder.AccessNetlist;
import com.siliconroute.pinaccess.AccessAwareNetlistBuilder.Audit;
import com.siliconroute.pinaccess.AccessAwareNetlistBuilder.Policy;

import com.siliconroute.pinaccess.AccessAwareRouter.Fixture;
import com.siliconroute.pinaccess.AccessAwareRouter.Run;
import com.siliconroute.pinaccess.AccessAwareRouter.Benchmark;
import com.siliconroute.pinaccess.AccessAwareRouter.Strategy;

public final class PinAccessOptimizationTest {

    private static final Path EDA = Path.of(
            System.getProperty("user.home"),
            "Documents",
            "SiliconRoute_EDA"
    );

    private static final Path OUTPUT =
            EDA.resolve("v16_final_reports");

    private static final int WARMUP_RUNS = 2;

    private static final int MEASURED_RUNS = 5;

    private static int passedTests;

    // ==========================================
    // EXPECTED HARDWARE INVENTORY
    // ==========================================

    public record Expected(

            String module,

            int gates,

            int nets,

            int pins,

            int sinks,

            int historicalConnected
    ) {
    }

    private static final List<Expected> DESIGNS =
            List.of(

                    new Expected(
                            "simple_and",
                            1, 3, 6, 3, 3),

                    new Expected(
                            "half_adder",
                            2, 4, 10, 6, 6),

                    new Expected(
                            "full_adder",
                            5, 8, 20, 12, 12),

                    new Expected(
                            "ripple_carry_adder",
                            20, 29, 74, 45, 34),

                    new Expected(
                            "alu_4bit",
                            119, 130, 375, 245, 137)
            );

    // ==========================================
    // COMPLETE HARDWARE RESULT
    // ==========================================

    public record DesignResult(

            Expected expected,

            AccessNetlist access,

            Audit initial,

            Audit incremental,

            RoutingResourceOptimizer.Result optimization,

            List<Run> scenarios,

            boolean originalGridPreserved,

            long cellArea,

            double elapsedMilliseconds
    ) {

        public DesignResult {

            scenarios = List.copyOf(scenarios);
        }

        public Audit finalAudit() {

            return optimization.best().audit();
        }

        public PhysicalNetlist netlist() {

            return access.getNetlist();
        }

        public Map<BitRef, List<List<GridPoint>>> paths() {

            return optimization.best().paths();
        }

        public int recoveredSinks() {

            return finalAudit().connectedSinks()
                    - initial.connectedSinks();
        }

        public boolean historicalThresholdMet() {

            return finalAudit().connectedSinks()
                    >= expected.historicalConnected();
        }

        public boolean integrityValid() {

            return initial.isValid()

                    && incremental.isValid()

                    && finalAudit().isValid();
        }

        public String status() {

            if (!integrityValid()) {

                return "INVALID";
            }

            return finalAudit().isComplete()

                    ? "COMPLETE"

                    : "VALID_PARTIAL";
        }
    }

    // ==========================================
    // PERFORMANCE MODELS
    // ==========================================

    public record Timing(

            String module,

            int run,

            double milliseconds
    ) {
    }

    public record Statistics(

            String module,

            int runs,

            double minimum,

            double maximum,

            double average,

            double median
    ) {
    }

    // ==========================================
    // TEST RECORD
    // ==========================================

    public record TestRecord(

            int number,

            String description,

            boolean passed
    ) {
    }

    private static final List<TestRecord> TESTS =
            new ArrayList<>();

    private static void check(

            boolean condition,

            String description
    ) {

        int number = TESTS.size() + 1;

        TESTS.add(new TestRecord(

                number,

                description,

                condition
        ));

        System.out.printf(

                "TEST %02d %s | %s%n",

                number,

                condition ? "PASSED" : "FAILED",

                description
        );

        if (!condition) {

            throw new AssertionError(description);
        }

        passedTests++;
    }

    // ==========================================
    // HARDWARE AREA
    // ==========================================

    private static long cellArea(
            PhysicalNetlist netlist
    ) {

        return netlist.getPlacedGates()
                .stream()
                .mapToLong(PlacedGate::getArea)
                .sum();
    }

    // ==========================================
    // SMALL DESIGN INTEGRATION
    // ==========================================

    private static DesignResult evaluateSmallDesign(

            Expected expected

    ) throws Exception {

        long start = System.nanoTime();

        System.out.println(

                "\n==========================================");

        System.out.println(

                "EVALUATING REAL HARDWARE: "
                + expected.module());

        System.out.println(

                "==========================================");

        YosysDesign design =
                new YosysNetlistImporter()
                .importNetlist(

                        EDA.resolve(

                                expected.module() + ".json")
                );

        PhysicalNetlist automatic =
                PhysicalNetlistBuilder.build(design);

        RoutingConfig config =
                automatic.getConfig()
                .withLayerCount(4)
                .withSearchLimits(250000, 4);

        PhysicalNetlist netlist =
                PhysicalNetlistBuilder.build(
                        design, config);

        // Standard routing reference.

        DesignRoutingResult standard =
                new MultiLayerRouter(

                        new RouterOptions(

                                250000,

                                4,

                                1,

                                8,

                                3,

                                2,

                                5
                        )

                ).route(netlist);

        RoutingState standardState =
                RoutingState.from(standard);

        if (!RipUpRerouteEngine.validateState(

                standardState).isIntegrityValid()) {

            throw new IllegalStateException(

                    "Standard route integrity failure: "

                    + expected.module()
            );
        }

        RoutingGrid referenceGrid =
                standard.getGrid();

        Map<GridPoint, BitRef> originalOwners =
                Map.copyOf(

                        referenceGrid.getWireOwners()
                );

        Set<GridPoint> originalObstacles =
                Set.copyOf(

                        referenceGrid.getObstacles()
                );

        Map<BitRef, List<List<GridPoint>>> originalPaths =
                AccessAwareNetlistBuilder.snapshotPaths(

                        referenceGrid
                );

        // Pin access analysis.

        PinAccessAnalyzer.Result analysis =
                new PinAccessAnalyzer()

                .analyze(

                        "STANDARD",

                        netlist,

                        referenceGrid,

                        standardState.getConnectedPins()
                );

        // Local escape planning.

        PinEscapePlanner.PlanningResult escapes =
                new PinEscapePlanner()

                .plan(

                        netlist,

                        referenceGrid,

                        analysis
                );

        // Routing resource planning.

        RoutingResourcePlanner.Result resources =
                new RoutingResourcePlanner()

                .plan(

                        netlist,

                        referenceGrid,

                        analysis,

                        escapes
                );

        // Construct all four experimental geometries.

        AccessAwareNetlistBuilder builder =
                new AccessAwareNetlistBuilder();

        List<AccessNetlist> models =
                new ArrayList<>();

        for (Policy policy : Policy.values()) {

            models.add(

                    builder.build(

                            netlist,

                            referenceGrid,

                            escapes,

                            resources,

                            policy
                    )
            );
        }

        Fixture fixture = new Fixture(

                netlist,

                referenceGrid,

                analysis,

                escapes,

                resources,

                models
        );

        Audit initial =
                AccessAwareNetlistBuilder.audit(

                        models.get(0),

                        originalPaths
                );

        if (!initial.isValid()

                || !initial.owners()
                .equals(originalOwners)

                || !initial.connectedPins()
                .equals(
                        standardState.getConnectedPins())) {

            throw new IllegalStateException(

                    "Independent standard seed mismatch"
            );
        }

        // Four policies x four strategies.

        Benchmark benchmark =
                AccessAwareRouter.runBenchmark(

                        fixture,

                        AccessAwareRouter.Options.defaults()
                );

        Run bestIncremental = benchmark.best();

        AccessNetlist expanded =
                models.stream()

                .filter(model ->

                        model.getPolicy()

                        == Policy.M3_M4_UPPER_VIAS)

                .findFirst()

                .orElseThrow();

        // Apply bounded recovery to the best seed.

        RoutingResourceOptimizer.Options recoveryOptions =
                new RoutingResourceOptimizer.Options(

                        3,

                        18,

                        4,

                        12000,

                        24
                );

        RoutingResourceOptimizer.Result optimized =
                new RoutingResourceOptimizer()

                .optimize(

                        expanded,

                        bestIncremental.paths(),

                        recoveryOptions
                );

        boolean unchanged =

                originalOwners.equals(

                        referenceGrid.getWireOwners())

                && originalObstacles.equals(

                        referenceGrid.getObstacles())

                && originalPaths.equals(

                        AccessAwareNetlistBuilder.snapshotPaths(

                                referenceGrid))

                && referenceGrid.validateGrid().isEmpty();

        return new DesignResult(

                expected,

                expanded,

                initial,

                bestIncremental.finalAudit(),

                optimized,

                benchmark.runs(),

                unchanged,

                cellArea(netlist),

                (System.nanoTime() - start)

                / 1_000_000.0
        );
    }

    // ==========================================
    // REAL ALU INTEGRATION
    // ==========================================

    private static DesignResult evaluateAlu(

            PinAccessVisualizer.Data data
    ) {

        long start = System.nanoTime();

        System.out.println(

                "\n==========================================");

        System.out.println(

                "REPRODUCING REAL ALU OPTIMIZATION");

        System.out.println(

                "==========================================");

        AccessNetlist access = data.access();

        // Reproduce Step 5 from the original V15 seed.

        Run incremental =
                new AccessAwareRouter()

                .route(

                        access,

                        Strategy.SHORTEST_FIRST,

                        AccessAwareRouter.Options.defaults()
                );

        if (!incremental.paths()
                .equals(data.beforePaths())

                || !incremental.finalAudit()
                .equals(data.before())) {

            throw new IllegalStateException(

                    "Step 5 routing reproduction mismatch"
            );
        }

        Map<BitRef, List<List<GridPoint>>> seedSnapshot =
                AccessAwareNetlistBuilder.copyPaths(

                        data.beforePaths()
                );

        // Reproduce the entire Step 6 optimizer.

        RoutingResourceOptimizer.Result optimized =
                new RoutingResourceOptimizer()

                .optimize(

                        access,

                        data.beforePaths(),

                        RoutingResourceOptimizer.Options
                        .defaults()
                );

        if (!optimized.best().audit()
                .equals(data.after())

                || !optimized.best().paths()
                .equals(data.afterPaths())) {

            throw new IllegalStateException(

                    "Step 6 optimized route reproduction mismatch"
            );
        }

        boolean unchanged =

                seedSnapshot.equals(data.beforePaths())

                && optimized.initial()
                .paths().equals(seedSnapshot);

        return new DesignResult(

                DESIGNS.get(4),

                access,

                data.before(),

                incremental.finalAudit(),

                optimized,

                List.of(incremental),

                unchanged,

                cellArea(access.getNetlist()),

                (System.nanoTime() - start)

                / 1_000_000.0
        );
    }

    // ==========================================
    // INDEPENDENT AUDIT BENCHMARK
    // ==========================================

    private static List<Timing> benchmarkAudits(

            List<DesignResult> results
    ) {

        List<Timing> measurements =
                new ArrayList<>();

        for (DesignResult result : results) {

            for (int i = 0;
                    i < WARMUP_RUNS;
                    i++) {

                Audit audit =
                        AccessAwareNetlistBuilder.audit(

                                result.access(),

                                result.paths()
                        );

                if (!audit.equals(
                        result.finalAudit())) {

                    throw new AssertionError(

                            "Warm-up audit mismatch"
                    );
                }
            }

            for (int i = 1;
                    i <= MEASURED_RUNS;
                    i++) {

                long start = System.nanoTime();

                Audit audit =
                        AccessAwareNetlistBuilder.audit(

                                result.access(),

                                result.paths()
                        );

                double milliseconds =

                        (System.nanoTime() - start)

                        / 1_000_000.0;

                if (!audit.equals(
                        result.finalAudit())) {

                    throw new AssertionError(

                            "Measured audit mismatch"
                    );
                }

                measurements.add(new Timing(

                        result.expected().module(),

                        i,

                        milliseconds
                ));
            }
        }

        return List.copyOf(measurements);
    }

    private static List<Statistics> calculateStatistics(

            List<Timing> timings
    ) {

        List<Statistics> results =
                new ArrayList<>();

        for (Expected design : DESIGNS) {

            double[] values = timings.stream()

                    .filter(timing ->

                            timing.module().equals(

                                    design.module()))

                    .mapToDouble(

                            Timing::milliseconds)

                    .sorted()

                    .toArray();

            if (values.length == 0) {

                throw new IllegalStateException(

                        "Missing benchmark measurements"
                );
            }

            int middle = values.length / 2;

            double median =

                    values.length % 2 == 0

                    ? (values[middle - 1]
                    + values[middle]) / 2

                    : values[middle];

            results.add(new Statistics(

                    design.module(),

                    values.length,

                    values[0],

                    values[values.length - 1],

                    Arrays.stream(values)
                    .average()
                    .orElseThrow(),

                    median
            ));
        }

        return List.copyOf(results);
    }

    // ==========================================
    // PREVIOUS VERSION FILE PROTECTION
    // ==========================================

    private static Map<Path, byte[]> snapshotReports()
            throws IOException {

        List<Path> required = List.of(

                EDA.resolve(

                        "v15_final_reports/"
                        + "v15_final_test_summary.txt"),

                EDA.resolve(

                        "pin_access_reports/"
                        + "alu_pin_access_summary.txt"),

                EDA.resolve(

                        "pin_escape_reports/"
                        + "alu_pin_escape_summary.txt"),

                EDA.resolve(

                        "routing_resource_reports/"
                        + "alu_routing_resource_summary.txt"),

                EDA.resolve(

                        "access_netlist_reports/"
                        + "alu_access_netlist_summary.txt"),

                EDA.resolve(

                        "access_routing_reports/"
                        + "alu_access_best_routes.csv"),

                EDA.resolve(

                        "resource_optimization_reports/"
                        + "alu_resource_final_routes.csv"),

                EDA.resolve(

                        "resource_optimization_reports/"
                        + "alu_resource_optimization_summary.txt")
        );

        Map<Path, byte[]> files =
                new LinkedHashMap<>();

        for (Path file : required) {

            files.put(

                    file,

                    Files.readAllBytes(file)
            );
        }

        Path existingPng = EDA.resolve(

                "pin_access_visuals/"
                + "alu_pin_access_dashboard.png"
        );

        if (Files.isRegularFile(existingPng)) {

            files.put(

                    existingPng,

                    Files.readAllBytes(existingPng)
            );
        }

        return files;
    }

    private static boolean reportsUnchanged(

            Map<Path, byte[]> snapshots

    ) throws IOException {

        for (var entry : snapshots.entrySet()) {

            if (!Arrays.equals(

                    entry.getValue(),

                    Files.readAllBytes(
                            entry.getKey()))) {

                return false;
            }
        }

        return true;
    }

    // ==========================================
    // FORMATTING UTILITIES
    // ==========================================

    private static String format(double value) {

        return String.format(

                Locale.US,

                "%.4f",

                value
        );
    }

    private static String csv(Object... values) {

        StringJoiner row = new StringJoiner(",");

        for (Object value : values) {

            row.add(

                    "\""

                    + String.valueOf(value)
                    .replace("\"", "\"\"")

                    + "\""
            );
        }

        return row.toString();
    }

    // ==========================================
    // FINAL PROJECT SUMMARY
    // ==========================================

    private static String createSummary(

            List<DesignResult> designs,

            List<Statistics> statistics,

            double elapsedMilliseconds
    ) {

        DesignResult alu = designs.get(4);

        Audit finalAlu = alu.finalAudit();

        StringBuilder report =
                new StringBuilder();

        report.append(

                "==========================================\n"

                + "SILICONROUTE V16 - FINAL INTEGRATION REPORT\n"

                + "==========================================\n\n"
        );

        report.append(

                "REAL HARDWARE DESIGN RESULTS\n"

                + "------------------------------------------\n"
        );

        report.append(String.format(

                "%-22s %5s %5s %10s %10s%n",

                "Module",

                "Gates",

                "Nets",

                "Connected",

                "Final %"
        ));

        for (DesignResult result : designs) {

            report.append(String.format(

                    Locale.US,

                    "%-22s %5d %5d %10d %9.4f%%%n",

                    result.expected().module(),

                    result.netlist().getGateCount(),

                    result.netlist().getNetCount(),

                    result.finalAudit().connectedSinks(),

                    result.finalAudit().connectivity()
            ));
        }

        report.append(

                "\nALU CONNECTIVITY DEVELOPMENT\n"

                + "------------------------------------------\n"

                + "V13 original two-layer routing: 32.6531%\n"

                + "V13 four-layer routing: 40.0000%\n"

                + "V14 negotiated routing: 46.1224%\n"

                + "V15 joint placement routing: 55.9184%\n"

                + "V16 access-aware routing: 60.0000%\n"
        );

        report.append(

                "V16 final optimized routing: "

                + format(finalAlu.connectivity())

                + "%\n"
        );

        report.append(

                "\nFINAL ALU STATISTICS\n"

                + "------------------------------------------\n"
        );

        report.append("Connected sinks: ")
                .append(finalAlu.connectedSinks())
                .append('\n');

        report.append("Disconnected sinks: ")
                .append(finalAlu.disconnectedSinks())
                .append('\n');

        report.append("Complete nets: ")
                .append(finalAlu.fullyRoutedNets())
                .append('\n');

        report.append("Open nets: ")
                .append(finalAlu.openNets())
                .append('\n');

        report.append("Wire length: ")
                .append(finalAlu.wireLength())
                .append('\n');

        report.append("Vias: ")
                .append(finalAlu.vias())
                .append('\n');

        report.append("Over-cell wire nodes: ")
                .append(finalAlu.overCellWireNodes())
                .append('\n');

        report.append("Recovered sinks since Step 5: ")
                .append(alu.recoveredSinks())
                .append('\n');

        report.append("Optimization transactions: ")
                .append(
                        alu.optimization()
                        .transactions().size())
                .append('\n');

        report.append("Original 147 sink identities: ")
                .append(

                        finalAlu.connectedPins()
                        .containsAll(

                                alu.initial().connectedPins())

                        ? "PRESERVED"

                        : "CHANGED"
                )
                .append('\n');

        report.append("Saved optimized route replay: MATCHED\n");

        report.append(

                "\nPREVIOUS VERSION REFERENCE COMPARISON\n"

                + "------------------------------------------\n"
        );

        for (DesignResult result : designs) {

            report.append(String.format(

                    "%-22s V15=%d | V16=%d | %s%n",

                    result.expected().module(),

                    result.expected()
                    .historicalConnected(),

                    result.finalAudit()
                    .connectedSinks(),

                    result.historicalThresholdMet()

                    ? "MATCHED_OR_EXCEEDED"

                    : "BELOW_HISTORICAL_REFERENCE"
            ));
        }

        report.append(

                "Small-design tests use freshly built placements.\n"

                + "Historical comparisons are not identical-placement controls.\n"
        );

        report.append(

                "\nPERFORMANCE BENCHMARK\n"

                + "------------------------------------------\n"

                + "Scope: Independent saved-route audit only\n"

                + "Warm-up runs per design: "

                + WARMUP_RUNS + "\n"

                + "Measured runs per design: "

                + MEASURED_RUNS + "\n"
        );

        for (Statistics stats : statistics) {

            report.append(String.format(

                    Locale.US,

                    "%s | Min=%.4f ms | Max=%.4f ms"

                    + " | Average=%.4f ms | Median=%.4f ms%n",

                    stats.module(),

                    stats.minimum(),

                    stats.maximum(),

                    stats.average(),

                    stats.median()
            ));
        }

        report.append(

                "\nFINAL PROJECT VERIFICATION\n"

                + "------------------------------------------\n"
        );

        report.append("Real designs: ")
                .append(designs.size())
                .append('\n');

        report.append("Combined physical gates: ")
                .append(designs.stream()
                        .mapToInt(result ->
                                result.netlist().getGateCount())
                        .sum())
                .append('\n');

        report.append("Combined electrical nets: ")
                .append(designs.stream()
                        .mapToInt(result ->
                                result.netlist().getNetCount())
                        .sum())
                .append('\n');

        report.append("Combined physical pins: ")
                .append(designs.stream()
                        .mapToInt(result ->
                                result.netlist().getPinCount())
                        .sum())
                .append('\n');

        report.append("Combined cell area: ")
                .append(designs.stream()
                        .mapToLong(DesignResult::cellArea)
                        .sum())
                .append('\n');

        report.append("Measured audit runs: 25\n");

        report.append("ALU short circuits: ")
                .append(finalAlu.shortCircuits())
                .append('\n');

        report.append("ALU integrity errors: ")
                .append(finalAlu.errors().size())
                .append('\n');

        report.append("Dashboard export: 2400 x 1800 pixels\n");

        report.append("ALU routing: ");

        report.append(

                finalAlu.isComplete()

                ? "COMPLETE\n"

                : "INCOMPLETE\n"
        );

        report.append(

                "Previous reports: PRESERVED\n"

                + "Technology legality: NOT ESTABLISHED\n"

                + "Manufacturing sign-off: NOT PERFORMED\n"

                + "Layout units: ABSTRACT\n"
        );

        report.append(

                "Elapsed time before final report export: "

                + format(elapsedMilliseconds / 1000)

                + " seconds\n"
        );

        return report.toString();
    }

    // ==========================================
    // CSV EXPORT
    // ==========================================

    private static void write(

            List<Path> files,

            String name,

            List<String> rows

    ) throws IOException {

        Path file = OUTPUT.resolve(name);

        Files.write(

                file,

                rows,

                StandardCharsets.UTF_8
        );

        files.add(file);
    }

    private static List<Path> exportReports(

            List<DesignResult> designs,

            List<Timing> timings,

            List<Statistics> statistics,

            Path dashboard,

            double elapsedMilliseconds

    ) throws IOException {

        Files.createDirectories(OUTPUT);

        List<Path> files = new ArrayList<>();

        Path summary = OUTPUT.resolve(

                "v16_final_test_summary.txt"
        );

        Files.writeString(

                summary,

                createSummary(

                        designs,

                        statistics,

                        elapsedMilliseconds
                ),

                StandardCharsets.UTF_8
        );

        files.add(summary);

        List<String> hardware = new ArrayList<>();

        hardware.add(

                "Module,Gates,Nets,Pins,Cell_Area,Layers,"

                + "Initial_Connected,Incremental_Connected,"

                + "Final_Connected,Disconnected,Connectivity,"

                + "Complete_Nets,Open_Nets,Wire_Length,Vias,"

                + "Shorts,Integrity_Errors,Status,Elapsed_ms"
        );

        for (DesignResult result : designs) {

            Audit audit = result.finalAudit();

            hardware.add(csv(

                    result.expected().module(),

                    result.netlist().getGateCount(),

                    result.netlist().getNetCount(),

                    result.netlist().getPinCount(),

                    result.cellArea(),

                    result.access().getConfig()
                    .getLayerCount(),

                    result.initial().connectedSinks(),

                    result.incremental().connectedSinks(),

                    audit.connectedSinks(),

                    audit.disconnectedSinks(),

                    audit.connectivity(),

                    audit.fullyRoutedNets(),

                    audit.openNets(),

                    audit.wireLength(),

                    audit.vias(),

                    audit.shortCircuits(),

                    audit.errors().size(),

                    result.status(),

                    result.elapsedMilliseconds()
            ));
        }

        write(

                files,

                "v16_cross_design_benchmark.csv",

                hardware
        );

        List<String> progression = new ArrayList<>();

        progression.add(

                "Version,Stage,Connected_Sinks,Total_Sinks,Connectivity"
        );

        String[][] stages = {

                {"V13", "Two-layer routing", "80"},

                {"V13", "Four-layer routing", "98"},

                {"V14", "Negotiated routing", "113"},

                {"V15", "Joint optimization", "137"},

                {"V16", "Access-aware routing", "147"},

                {"V16", "Protected optimization", "181"},

                {"V16", "Final resource optimization",

                        Integer.toString(

                                designs.get(4)
                                .finalAudit()
                                .connectedSinks())}
        };

        for (String[] stage : stages) {

            int connected =
                    Integer.parseInt(stage[2]);

            progression.add(csv(

                    stage[0],

                    stage[1],

                    connected,

                    245,

                    100.0 * connected / 245
            ));
        }

        write(

                files,

                "v16_alu_development_progression.csv",

                progression
        );

        List<String> performance = new ArrayList<>();

        performance.add(

                "Module,Run,Audit_Elapsed_ms"
        );

        for (Timing timing : timings) {

            performance.add(csv(

                    timing.module(),

                    timing.run(),

                    timing.milliseconds()
            ));
        }

        write(

                files,

                "v16_performance_runs.csv",

                performance
        );

        List<String> performanceStats =
                new ArrayList<>();

        performanceStats.add(

                "Module,Runs,Minimum_ms,Maximum_ms,Average_ms,Median_ms"
        );

        for (Statistics stats : statistics) {

            performanceStats.add(csv(

                    stats.module(),

                    stats.runs(),

                    stats.minimum(),

                    stats.maximum(),

                    stats.average(),

                    stats.median()
            ));
        }

        write(

                files,

                "v16_performance_statistics.csv",

                performanceStats
        );

        List<String> regression = new ArrayList<>();

        regression.add(

                "Module,Historical_V15_Connected,"

                + "Current_Initial_Connected,V16_Final_Connected,"

                + "Historical_Reference_Met,"

                + "Current_Seed_Nonregressive,Integrity_Valid"
        );

        for (DesignResult result : designs) {

            regression.add(csv(

                    result.expected().module(),

                    result.expected()
                    .historicalConnected(),

                    result.initial()
                    .connectedSinks(),

                    result.finalAudit()
                    .connectedSinks(),

                    result.historicalThresholdMet(),

                    result.finalAudit()
                    .connectedSinks()

                    >= result.initial()
                    .connectedSinks(),

                    result.integrityValid()
            ));
        }

        write(

                files,

                "v16_regression_results.csv",

                regression
        );

        files.add(dashboard);

        return List.copyOf(files);
    }

    // ==========================================
    // FINAL INTEGRATION TEST
    // ==========================================

    public static void main(String[] args)
            throws Exception {

        long start = System.nanoTime();

        passedTests = 0;

        TESTS.clear();

        System.out.println(
                "==========================================");

        System.out.println(
                "SILICONROUTE V16 - FINAL INTEGRATION TEST");

        System.out.println(
                "DAY 17 - STEP 8");

        System.out.println(
                "==========================================");

        Map<Path, byte[]> previousReports =
                snapshotReports();

        PinAccessVisualizer.Data visualData =
                PinAccessVisualizer.loadData();

        List<DesignResult> results =
                new ArrayList<>();

        for (int i = 0; i < 4; i++) {

            results.add(

                    evaluateSmallDesign(
                            DESIGNS.get(i))
            );
        }

        DesignResult alu =
                evaluateAlu(visualData);

        results.add(alu);

        Audit finalAlu = alu.finalAudit();

        List<DesignResult> small =
                results.subList(0, 4);

        List<Timing> timings =
                benchmarkAudits(results);

        List<Statistics> statistics =
                calculateStatistics(timings);

        System.out.println(

                "\nRUNNING FINAL V16 REGRESSION TESTS\n"
        );

        // TEST 01

        check(
                results.size() == 5,
                "All five real hardware designs evaluated");

        // TEST 02

        check(

                results.stream().allMatch(result ->

                        result.netlist().getGateCount()
                        == result.expected().gates()

                        && result.netlist().getNetCount()
                        == result.expected().nets()

                        && result.netlist().getPinCount()
                        == result.expected().pins()

                        && result.finalAudit().totalSinks()
                        == result.expected().sinks()),

                "Exact hardware inventories preserved");

        // TEST 03

        check(

                results.stream()
                .mapToInt(result ->
                        result.netlist().getGateCount())
                .sum() == 147

                && results.stream()
                .mapToInt(result ->
                        result.netlist().getNetCount())
                .sum() == 174

                && results.stream()
                .mapToInt(result ->
                        result.netlist().getPinCount())
                .sum() == 485,

                "Combined real hardware inventory");

        // TEST 04

        check(

                results.stream()
                .mapToLong(DesignResult::cellArea)
                .sum() == 1290,

                "Combined physical cell area");

        // TEST 05

        check(

                results.stream().allMatch(result ->

                        result.netlist().isValid()

                        && result.netlist()
                        .getPinCollisionCount() == 0),

                "Physical netlist integrity");

        // TEST 06

        check(

                results.stream()
                .allMatch(DesignResult::integrityValid),

                "All initial and final route audits valid");

        // TEST 07

        check(

                results.stream().allMatch(result ->

                        result.finalAudit().connectedSinks()

                        >= result.initial().connectedSinks()),

                "No aggregate regression against current seeds");

        // TEST 08

        check(

                small.stream().allMatch(result ->

                        result.scenarios().size() == 16)

                && small.stream()
                .mapToInt(result ->
                        result.scenarios().size())
                .sum() == 64,

                "64 small-design routing scenarios");

        // TEST 09

        check(

                small.stream()
                .flatMap(result ->
                        result.scenarios().stream())

                .allMatch(run ->
                        run.finalAudit().isValid()),

                "Every small-design routing scenario valid");

        // TEST 10

        check(

                small.stream().allMatch(result ->

                        result.incremental().connectedPins()

                        .containsAll(

                                result.initial().connectedPins())),

                "Incremental routing preserves seed identities");

        // TEST 11

        check(

                alu.initial().connectedSinks() == 147

                && alu.initial().fullyRoutedNets() == 57

                && alu.initial().wireLength() == 3789

                && alu.initial().vias() == 460,

                "Actual V16 Step 5 reference reproduced");

        // TEST 12

        check(

                finalAlu.connectedSinks() == 182

                && finalAlu.disconnectedSinks() == 63

                && finalAlu.fullyRoutedNets() == 86

                && finalAlu.openNets() == 44,

                "Actual 74.2857% ALU result reproduced");

        // TEST 13

        check(

                finalAlu.wireLength() == 4333

                && finalAlu.vias() == 638

                && finalAlu.overCellWireNodes() == 623,

                "Actual optimized physical routing metrics");

        // TEST 14

        check(

                alu.optimization().protectedPhase()

                .result().audit().connectedSinks()
                == 181

                && finalAlu.connectedPins()

                .containsAll(alu.initial().connectedPins()),

                "Protected recovery and original sink preservation");

        // TEST 15

        check(

                alu.paths().equals(
                        visualData.afterPaths())

                && alu.finalAudit().equals(
                        visualData.after()),

                "Exact saved ALU route reproduction");

        // TEST 16

        check(

                alu.optimization()

                .transactions().size() == 240

                && alu.optimization()

                .rounds().size() == 10

                && alu.optimization()

                .transactions().stream()

                .filter(

                        RoutingResourceOptimizer
                        .Transaction::accepted)

                .count() == 25,

                "Actual ALU optimization transaction reference");

        // TEST 17

        check(

                results.stream().allMatch(result ->

                        result.finalAudit().connectedSinks()

                        + result.finalAudit().disconnectedSinks()

                        == result.expected().sinks()

                        && result.finalAudit().fullyRoutedNets()

                        + result.finalAudit().openNets()

                        == result.expected().nets()),

                "Complete electrical connectivity accounting");

        // TEST 18

        check(

                results.stream().allMatch(result ->

                        AccessAwareNetlistBuilder.audit(

                                result.access(),

                                result.paths()

                        ).equals(result.finalAudit())),

                "All final routes independently revalidated");

        // TEST 19

        check(

                results.stream().allMatch(result ->

                        result.finalAudit().shortCircuits() == 0

                        && result.finalAudit().errors().isEmpty()),

                "Zero routing shorts and integrity errors");

        // TEST 20

        check(

                results.stream().allMatch(

                        DesignResult::originalGridPreserved),

                "Original routing states preserved");

        // TEST 21

        check(

                timings.size() == 25

                && statistics.size() == 5,

                "25 measured independent audit benchmarks");

        // TEST 22

        check(

                statistics.stream().allMatch(stats ->

                        stats.runs() == MEASURED_RUNS

                        && stats.minimum() >= 0

                        && stats.minimum() <= stats.median()

                        && stats.median() <= stats.maximum()

                        && stats.average() >= stats.minimum()

                        && stats.average() <= stats.maximum()),

                "Minimum maximum average median calculations");

        // Export a separate final verification image.

        Files.createDirectories(OUTPUT);

        Path dashboard =
                new PinAccessVisualizer.DashboardCanvas(

                        visualData

                ).exportPng(

                        OUTPUT.resolve(

                                "v16_verified_dashboard.png"
                        )
                );

        BufferedImage image =
                ImageIO.read(dashboard.toFile());

        // TEST 23

        check(

                image != null

                && image.getWidth() == 2400

                && image.getHeight() == 1800,

                "High-resolution dashboard export verified");

        List<Path> exported =
                exportReports(

                        results,

                        timings,

                        statistics,

                        dashboard,

                        (System.nanoTime() - start)

                        / 1_000_000.0
                );

        // TEST 24

        check(

                exported.size() == 7

                && exported.stream()
                .allMatch(Files::isRegularFile),

                "Seven final integration artifacts exported");

        // TEST 25

        check(

                Files.readAllLines(

                        OUTPUT.resolve(

                                "v16_cross_design_benchmark.csv"

                        )

                ).size() == 6

                && Files.readAllLines(

                        OUTPUT.resolve(

                                "v16_performance_runs.csv"

                        )

                ).size() == 26

                && Files.readAllLines(

                        OUTPUT.resolve(

                                "v16_alu_development_progression.csv"

                        )

                ).size() == 8,

                "Complete final CSV export accounting");

        // TEST 26

        check(

                reportsUnchanged(previousReports),

                "All checked previous development reports preserved");

        System.out.println();

        System.out.println(

                createSummary(

                        results,

                        statistics,

                        (System.nanoTime() - start)

                        / 1_000_000.0
                )
        );

        System.out.println(
                "==========================================");

        System.out.println(
                "FINAL SILICONROUTE V16 TEST REPORT");

        System.out.println(
                "==========================================");

        System.out.println(

                "ALL "

                + passedTests

                + " INTEGRATION TESTS PASSED!"
        );

        System.out.println(
                "ALL FIVE REAL HARDWARE DESIGNS: VERIFIED");

        System.out.println(
                "147 PHYSICAL GATES: VERIFIED");

        System.out.println(
                "174 ELECTRICAL NETS: VERIFIED");

        System.out.println(
                "485 PHYSICAL PINS: VERIFIED");

        System.out.println(
                "64 SMALL-DESIGN ROUTING SCENARIOS: VERIFIED");

        System.out.println(
                "25 PERFORMANCE MEASUREMENTS: COMPLETED");

        System.out.println(
                "ACTUAL ALU ROUTING REPRODUCTION: MATCHED");

        System.out.println(
                "ACTUAL ALU CONNECTIVITY: "

                + format(finalAlu.connectivity())

                + "%");

        System.out.println(
                "ALU CONNECTED SINKS: 182 / 245");

        System.out.println(
                "ALU FULLY ROUTED NETS: 86 / 130");

        System.out.println(
                "SHORT CIRCUITS: 0");

        System.out.println(
                "INTEGRITY ERRORS: 0");

        System.out.println(
                "DASHBOARD EXPORT: 2400 x 1800");

        System.out.println(

                "FINAL ARTIFACTS EXPORTED: "

                + exported.size()
        );

        for (Path file : exported) {

            System.out.println(

                    "EXPORTED: "

                    + file.getFileName()
            );
        }

        System.out.printf(

                Locale.US,

                "TOTAL EXECUTION TIME: %.3f seconds%n",

                (System.nanoTime() - start)

                / 1_000_000_000.0
        );

        System.out.println(
                "==========================================");

        System.out.println(
                "ALL EIGHT DAY 17 DEVELOPMENT STEPS COMPLETE!");

        System.out.println(
                "SILICONROUTE V16 DEVELOPMENT COMPLETE!");

        System.out.println(
                "PIN ACCESS OPTIMIZATION ENGINE READY!");

        System.out.println(
                "==========================================");
    }
}