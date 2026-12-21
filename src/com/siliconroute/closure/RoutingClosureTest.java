package com.siliconroute.closure;

import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import javax.imageio.ImageIO;

import com.siliconroute.eda.YosysDesign;
import com.siliconroute.eda.YosysNetlistImporter;

import com.siliconroute.realrouting.MultiLayerRouter;
import com.siliconroute.realrouting.PhysicalNetlistBuilder;
import com.siliconroute.realrouting.PhysicalNetlistBuilder.PhysicalNetlist;
import com.siliconroute.realrouting.RoutingPin.PinKey;

import com.siliconroute.optimization.NegotiatedCongestionRouter;
import com.siliconroute.optimization.NegotiatedCongestionRouter.Layout;
import com.siliconroute.optimization.RipUpRerouteEngine.RoutingState;
import com.siliconroute.optimization.RipUpRerouteEngine.RoutingMetrics;

public final class RoutingClosureTest {

    private static final Path ROOT = Path.of(
            System.getProperty("user.home"),
            "Documents",
            "SiliconRoute_EDA"
    );

    private static final Path OUTPUT =
            ROOT.resolve("v17_final_reports");

    private static final int WARMUP_RUNS = 1;

    private static final int MEASURED_RUNS = 3;

    private static int passedTests = 0;

    private static int failedTests = 0;

    private RoutingClosureTest() {
    }

    // ==========================================
    // REFERENCE HARDWARE DESIGNS
    // ==========================================

    public record DesignReference(
            String module,
            int gates,
            int nets,
            int pins,
            int terminals,
            int sinks,
            long area
    ) {
    }

    private static final List<DesignReference> REFERENCES =
            List.of(
                    new DesignReference(
                            "simple_and",
                            1, 3, 6, 3, 3, 9
                    ),

                    new DesignReference(
                            "half_adder",
                            2, 4, 10, 4, 6, 24
                    ),

                    new DesignReference(
                            "full_adder",
                            5, 8, 20, 5, 12, 48
                    ),

                    new DesignReference(
                            "ripple_carry_adder",
                            20, 29, 74, 14, 45, 192
                    ),

                    new DesignReference(
                            "alu_4bit",
                            119, 130, 375, 18, 245, 1017
                    )
            );

    // ==========================================
    // BENCHMARK RESULT MODEL
    // ==========================================

    public record Measurement(
            String module,
            String scope,
            int run,
            double elapsedMilliseconds,
            int totalSinks,
            int connectedSinks,
            int completeNets,
            int openNets,
            long wireLength,
            long vias,
            int shorts,
            int integrityErrors,
            Set<PinKey> connectedPins
    ) {

        public Measurement {

            connectedPins = Set.copyOf(connectedPins);
        }

        public double connectivity() {

            return totalSinks == 0
                    ? 100.0
                    : connectedSinks * 100.0 / totalSinks;
        }

        public boolean valid() {

            return shorts == 0
                    && integrityErrors == 0;
        }

        public boolean sameRouting(Measurement other) {

            return totalSinks == other.totalSinks
                    && connectedSinks == other.connectedSinks
                    && completeNets == other.completeNets
                    && openNets == other.openNets
                    && wireLength == other.wireLength
                    && vias == other.vias
                    && shorts == other.shorts
                    && integrityErrors == other.integrityErrors
                    && connectedPins.equals(other.connectedPins);
        }
    }

    public record PerformanceStatistics(
            int measuredRuns,
            double minimum,
            double maximum,
            double average,
            double median
    ) {
    }

    // ==========================================
    // TEST INFRASTRUCTURE
    // ==========================================

    private static void title(String message) {

        System.out.println();

        System.out.println(
                "=========================================="
        );

        System.out.println(message);

        System.out.println(
                "=========================================="
        );
    }

    private static void test(
            String description,
            boolean condition
    ) {

        int number = passedTests + failedTests + 1;

        if (condition) {

            passedTests++;

            System.out.printf(
                    "TEST %02d PASSED | %s%n",
                    number,
                    description
            );

        } else {

            failedTests++;

            System.out.printf(
                    "TEST %02d FAILED | %s%n",
                    number,
                    description
            );
        }
    }

    private static double percent(
            int connected,
            int total
    ) {

        return total == 0
                ? 100.0
                : connected * 100.0 / total;
    }

    private static String format(double value) {

        return String.format(
                Locale.US,
                "%.4f",
                value
        );
    }

    private static boolean close(
            double actual,
            double expected
    ) {

        return Math.abs(actual - expected) < 0.0001;
    }

    // ==========================================
    // PREVIOUS FILE PRESERVATION
    // ==========================================

    private static String sha256(Path file)
            throws Exception {

        MessageDigest digest =
                MessageDigest.getInstance("SHA-256");

        byte[] bytes = Files.readAllBytes(file);

        return HexFormat.of().formatHex(
                digest.digest(bytes)
        );
    }

    private static Map<String, String> snapshotFiles()
            throws Exception {

        List<String> directories = List.of(
                "benchmark_reports",
                "conflict_reports",
                "adaptive_reports",
                "negotiated_reports",
                "v15_final_reports",
                "joint_optimization_reports",
                "resource_optimization_reports",
                "closure_analysis_reports",
                "negotiated_demand_reports",
                "closure_negotiation_reports",
                "multi_net_recovery_reports",
                "closure_optimizer_reports",
                "closure_validation_reports",
                "closure_visuals"
        );

        Map<String, String> hashes =
                new LinkedHashMap<>();

        for (DesignReference ref : REFERENCES) {

            Path file = ROOT.resolve(
                    ref.module() + ".json"
            );

            hashes.put(
                    ROOT.relativize(file).toString(),
                    sha256(file)
            );
        }

        for (String directory : directories) {

            Path folder = ROOT.resolve(directory);

            if (!Files.isDirectory(folder)) {

                continue;
            }

            try (var stream = Files.walk(folder)) {

                for (Path file : stream
                        .filter(Files::isRegularFile)
                        .sorted()
                        .toList()) {

                    hashes.put(
                            ROOT.relativize(file).toString(),
                            sha256(file)
                    );
                }
            }
        }

        return hashes;
    }

    // ==========================================
    // REAL HARDWARE IMPORT
    // ==========================================

    private static PhysicalNetlist loadDesign(
            DesignReference ref
    ) throws IOException {

        Path file = ROOT.resolve(
                ref.module() + ".json"
        );

        if (!Files.isRegularFile(file)) {

            throw new IOException(
                    "Missing Yosys netlist: " + file
            );
        }

        YosysDesign design =
                new YosysNetlistImporter()
                        .importNetlist(file);

        return PhysicalNetlistBuilder.build(design);
    }

    private static long physicalArea(
            PhysicalNetlist netlist
    ) {

        long area = 0;

        for (var gate : netlist.getPlacedGates()) {

            area += (long) gate.width()
                    * gate.height();
        }

        return area;
    }

    private static int countSinks(
            PhysicalNetlist netlist
    ) {

        int result = 0;

        for (var net : netlist.getNets()) {

            if (net.isRoutable()) {

                result += net.getSinks().size();
            }
        }

        return result;
    }

    // ==========================================
    // STANDARD ROUTING BENCHMARK
    // ==========================================

    private static Measurement standardRouting(
            PhysicalNetlist netlist,
            int run
    ) {

        long started = System.nanoTime();

        var routing =
                new MultiLayerRouter()
                        .route(netlist);

        RoutingState state =
                RoutingState.from(routing);

        Layout layout = Layout.from(state);

        RoutingMetrics metrics =
                layout.getMetrics();

        var validation =
                NegotiatedCongestionRouter.validate(
                        layout
                );

        if (!validation.isValid()) {

            throw new IllegalStateException(
                    "Standard route integrity failure: "
                            + validation.errors()
            );
        }

        if (metrics.connectedSinks()
                != routing.getConnectedSinkCount()

                || metrics.fullyRoutedNets()
                != routing.getRoutedNetCount()) {

            throw new IllegalStateException(
                    "Independent route accounting mismatch"
            );
        }

        double elapsed =
                (System.nanoTime() - started)
                        / 1_000_000.0;

        return new Measurement(
                netlist.getModuleName(),
                "STANDARD_ROUTING_AND_VALIDATION",
                run,
                elapsed,
                metrics.getTotalSinks(),
                metrics.connectedSinks(),
                metrics.fullyRoutedNets(),
                metrics.getOpenNetCount(),
                metrics.wireLength(),
                metrics.viaCount(),
                validation.shortCircuits(),
                validation.integrityErrors(),
                layout.getConnectedPins()
        );
    }

    // ==========================================
    // PERFORMANCE STATISTICS
    // ==========================================

    private static PerformanceStatistics statistics(
            List<Measurement> measurements
    ) {

        double[] values = measurements.stream()
                .mapToDouble(
                        Measurement::elapsedMilliseconds
                )
                .sorted()
                .toArray();

        if (values.length == 0) {

            throw new IllegalArgumentException(
                    "No measured executions"
            );
        }

        double minimum = values[0];

        double maximum =
                values[values.length - 1];

        double average = Arrays.stream(values)
                .average()
                .orElseThrow();

        double median;

        int middle = values.length / 2;

        if (values.length % 2 == 0) {

            median =
                    (values[middle - 1]
                            + values[middle]) / 2.0;

        } else {

            median = values[middle];
        }

        return new PerformanceStatistics(
                values.length,
                minimum,
                maximum,
                average,
                median
        );
    }

    // ==========================================
    // INDEPENDENT V17 VALIDATION REPLAY
    // ==========================================

    private static Measurement replayV17(
            RoutingClosureValidator.Data data,
            int run
    ) {

        long started = System.nanoTime();

        var result =
                RoutingClosureValidator.validate(
                        data.access(),
                        data.finalPaths(),
                        true
                );

        double elapsed =
                (System.nanoTime() - started)
                        / 1_000_000.0;

        return new Measurement(
                "alu_4bit",
                "V17_INDEPENDENT_VALIDATION_REPLAY",
                run,
                elapsed,
                result.totalSinks(),
                result.connectedSinks(),
                result.completeNets(),
                result.openNets(),
                result.wireLength(),
                result.vias(),
                result.shortNodes(),
                result.issues().size(),
                result.connectedPins()
        );
    }

    // ==========================================
    // HISTORICAL CONNECTIVITY AUDIT
    // ==========================================

    private static String historicalComparison(
            RoutingClosureValidator.Data data
    ) {

        String[] stages = {

                "V16_RESOURCE_OPTIMIZER",

                "V17_NEGOTIATED_CLOSURE",

                "V17_MULTI_NET_RECOVERY",

                "V17_FINAL_OPTIMIZER"
        };

        List<RoutingClosureValidator.Result> results =
                List.of(
                        data.v16(),
                        data.step3(),
                        data.step4(),
                        data.finalResult()
                );

        int[] expectedSinks = {
                182, 185, 195, 195
        };

        int[] expectedNets = {
                86, 95, 96, 96
        };

        StringBuilder csv = new StringBuilder();

        csv.append(
                "Stage,Connected_Sinks,Disconnected_Sinks,"
                + "Complete_Nets,Open_Nets,Connectivity,"
                + "Wire_Length,Vias,Shorts,Integrity_Errors\n"
        );

        for (int i = 0; i < results.size(); i++) {

            var result = results.get(i);

            test(
                    stages[i] + " reference verified",

                    result.totalSinks() == 245
                            && result.connectedSinks()
                            == expectedSinks[i]

                            && result.completeNets()
                            == expectedNets[i]

                            && result.integrityPassed()
            );

            System.out.printf(
                    "%-30s %3d / 245 | %8.4f%%%n",
                    stages[i],
                    result.connectedSinks(),
                    result.connectivity()
            );

            csv.append(stages[i]).append(',')
                    .append(result.connectedSinks()).append(',')
                    .append(result.disconnectedSinks()).append(',')
                    .append(result.completeNets()).append(',')
                    .append(result.openNets()).append(',')
                    .append(format(result.connectivity())).append(',')
                    .append(result.wireLength()).append(',')
                    .append(result.vias()).append(',')
                    .append(result.shortNodes()).append(',')
                    .append(result.issues().size()).append('\n');
        }

        boolean monotonic = true;

        for (int i = 1; i < results.size(); i++) {

            if (results.get(i).connectedSinks()
                    < results.get(i - 1)
                            .connectedSinks()) {

                monotonic = false;
            }
        }

        test(
                "No aggregate connectivity regression",
                monotonic
        );

        return csv.toString();
    }

    // ==========================================
    // FINAL CLOSURE AUDIT
    // ==========================================

    private static void auditFinal(
            RoutingClosureValidator.Data data
    ) {

        var finalResult = data.finalResult();

        var physical = data.access().getNetlist();

        test(
                "Actual ALU module verified",

                physical.getModuleName()
                        .equals("alu_4bit")
        );

        test(
                "119 physical gates preserved",

                physical.getGateCount() == 119
        );

        test(
                "130 electrical nets preserved",

                physical.getNetCount() == 130
                        && finalResult.totalNets() == 130
        );

        test(
                "375 physical pins preserved",

                physical.getPinCount() == 375
        );

        test(
                "18 external terminals preserved",

                physical.getTerminalCount() == 18
        );

        test(
                "Four metal layers preserved",

                physical.getConfig()
                        .getLayerCount() == 4
        );

        test(
                "Optimized die dimensions preserved",

                physical.getConfig().getGridWidth() == 64
                        && physical.getConfig()
                                .getGridHeight() == 45
        );

        test(
                "All 130 electrical nets supported",

                finalResult.supportedNets() == 130
                        && finalResult.unsupportedNets() == 0
        );

        test(
                "Actual 195 connected sinks",

                finalResult.connectedSinks() == 195
        );

        test(
                "50 remaining disconnected sinks",

                finalResult.disconnectedSinks() == 50
        );

        test(
                "245 total sink endpoints",

                finalResult.totalSinks() == 245
        );

        test(
                "Actual 79.5918 percent connectivity",

                close(
                        finalResult.connectivity(),
                        79.5918
                )
        );

        test(
                "96 fully routed electrical nets",

                finalResult.completeNets() == 96
        );

        test(
                "34 open electrical nets",

                finalResult.openNets() == 34
        );

        test(
                "Wire length reference matched",

                finalResult.wireLength() == 5017
        );

        test(
                "Via reference matched",

                finalResult.vias() == 686
        );

        test(
                "Occupied routing resources matched",

                finalResult.owners().size() == 5817
        );

        test(
                "Over-cell resource reference matched",

                finalResult.overCellNodes() == 1185
        );

        test(
                "Zero short circuits",

                finalResult.shortNodes() == 0
        );

        test(
                "Zero routing integrity issues",

                finalResult.issues().isEmpty()
        );

        test(
                "Independent integrity validation passed",

                finalResult.integrityPassed()
        );

        test(
                "Incomplete routing correctly reported",

                finalResult.status().name()
                        .equals("VALID_INCOMPLETE")

                        && !finalResult.isComplete()
        );
    }

    // ==========================================
    // REMAINING FAILURE CLASSIFICATION
    // ==========================================

    private static void auditFailures(
            RoutingClosureValidator.Result result
    ) {

        usingFailure(
                result,
                RoutingClosureValidator.FailureType.CONNECTED,
                195
        );

        usingFailure(
                result,
                RoutingClosureValidator.FailureType
                        .STATIC_TOPOLOGY_DISCONNECTED,
                0
        );

        usingFailure(
                result,
                RoutingClosureValidator.FailureType
                        .BOTH_ENDPOINTS_ISOLATED,
                6
        );

        usingFailure(
                result,
                RoutingClosureValidator.FailureType
                        .SOURCE_TREE_ISOLATED,
                10
        );

        usingFailure(
                result,
                RoutingClosureValidator.FailureType
                        .SINK_ISOLATED,
                33
        );

        usingFailure(
                result,
                RoutingClosureValidator.FailureType
                        .GLOBAL_OCCUPANCY_CONFLICT,
                1
        );

        usingFailure(
                result,
                RoutingClosureValidator.FailureType
                        .AVAILABLE_BUT_UNROUTED,
                0
        );

        usingFailure(
                result,
                RoutingClosureValidator.FailureType
                        .UNCLASSIFIED,
                0
        );

        long count = 0;

        for (var type :
                RoutingClosureValidator.FailureType.values()) {

            count += result.count(type);
        }

        test(
                "All 245 sink classifications accounted for",

                count == result.totalSinks()
        );

        long accessFailures = 
                result.count(
                        RoutingClosureValidator.FailureType
                                .BOTH_ENDPOINTS_ISOLATED
                )

                + result.count(
                        RoutingClosureValidator.FailureType
                                .SOURCE_TREE_ISOLATED
                )

                + result.count(
                        RoutingClosureValidator.FailureType
                                .SINK_ISOLATED
                );

        test(
                "49 remaining local access failures",

                accessFailures == 49
        );
    }

    private static void usingFailure(
            RoutingClosureValidator.Result result,
            RoutingClosureValidator.FailureType type,
            int expected
    ) {

        test(
                type.name() + " = " + expected,

                result.count(type) == expected
        );
    }

    // ==========================================
    // LAYER RESOURCE AUDIT
    // ==========================================

    private static String auditLayers(
            RoutingClosureValidator.Result result
    ) {

        int[] expectedCapacity = {
                2220, 1863, 2880, 2880
        };

        int[] expectedOccupied = {
                1403, 1075, 1744, 1595
        };

        long totalCapacity = 0;

        long totalOccupied = 0;

        long totalEdges = 0;

        long totalVias = 0;

        StringBuilder csv = new StringBuilder();

        csv.append(
                "Layer,Capacity,Occupied,Free,"
                + "Utilization,Planar_Edges,Upward_Vias\n"
        );

        test(
                "Four independent layer reports",

                result.layers().size() == 4
        );

        for (var layer : result.layers()) {

            int index = layer.layer();

            test(
                    "M" + (index + 1)
                            + " resource accounting",

                    layer.capacity() == expectedCapacity[index]

                            && layer.occupiedNodes()
                            == expectedOccupied[index]

                            && layer.availableNodes()
                            + layer.occupiedNodes()
                            == layer.capacity()
            );

            totalCapacity += layer.capacity();

            totalOccupied += layer.occupiedNodes();

            totalEdges += layer.planarEdges();

            totalVias += layer.upwardVias();

            double utilization =
                    layer.occupiedNodes() * 100.0
                            / layer.capacity();

            csv.append("M").append(index + 1).append(',')
                    .append(layer.capacity()).append(',')
                    .append(layer.occupiedNodes()).append(',')
                    .append(layer.availableNodes()).append(',')
                    .append(format(utilization)).append(',')
                    .append(layer.planarEdges()).append(',')
                    .append(layer.upwardVias()).append('\n');

            System.out.printf(
                    "M%d | Capacity=%d | Occupied=%d"
                    + " | Utilization=%.2f%%%n",

                    index + 1,
                    layer.capacity(),
                    layer.occupiedNodes(),
                    utilization
            );
        }

        test(
                "9843 available routing resources",

                totalCapacity == 9843
        );

        test(
                "Layer occupation matches global occupation",

                totalOccupied == 5817
        );

        test(
                "Layer wire length accounting",

                totalEdges == result.wireLength()
        );

        test(
                "Layer via accounting",

                totalVias == result.vias()
        );

        return csv.toString();
    }

    // ==========================================
    // DASHBOARD PNG VALIDATION
    // ==========================================

    private static void verifyDashboard()
            throws IOException {

        Path imagePath = ROOT.resolve(
                "closure_visuals/"
                + "alu_routing_closure_dashboard.png"
        );

        boolean exists =
                Files.isRegularFile(imagePath);

        test(
                "Dashboard PNG exported",
                exists
        );

        if (!exists) {

            System.out.println(
                    "Run RoutingClosureVisualizer.java first."
            );

            return;
        }

        BufferedImage image =
                ImageIO.read(imagePath.toFile());

        test(
                "Dashboard image is readable",

                image != null
        );

        if (image != null) {

            test(
                    "Dashboard resolution is 2400 x 1800",

                    image.getWidth() == 2400
                            && image.getHeight() == 1800
            );
        }
    }

    // ==========================================
    // CSV GENERATION
    // ==========================================

    private static String measurementsCSV(
            List<Measurement> measurements
    ) {

        StringBuilder csv = new StringBuilder();

        csv.append(
                "Module,Scope,Run,Elapsed_ms,"
                + "Total_Sinks,Connected_Sinks,"
                + "Connectivity,Complete_Nets,Open_Nets,"
                + "Wire_Length,Vias,Shorts,Integrity_Errors\n"
        );

        for (Measurement m : measurements) {

            csv.append(m.module()).append(',')
                    .append(m.scope()).append(',')
                    .append(m.run()).append(',')
                    .append(format(
                            m.elapsedMilliseconds()
                    )).append(',')
                    .append(m.totalSinks()).append(',')
                    .append(m.connectedSinks()).append(',')
                    .append(format(m.connectivity())).append(',')
                    .append(m.completeNets()).append(',')
                    .append(m.openNets()).append(',')
                    .append(m.wireLength()).append(',')
                    .append(m.vias()).append(',')
                    .append(m.shorts()).append(',')
                    .append(m.integrityErrors()).append('\n');
        }

        return csv.toString();
    }

    private static String statisticsCSV(
            List<Measurement> measurements
    ) {

        Map<String, List<Measurement>> groups =
                new LinkedHashMap<>();

        for (Measurement m : measurements) {

            String key =
                    m.module() + "," + m.scope();

            groups.computeIfAbsent(
                    key,
                    ignored -> new ArrayList<>()
            ).add(m);
        }

        StringBuilder csv = new StringBuilder();

        csv.append(
                "Module,Scope,Measured_Runs,"
                + "Minimum_ms,Maximum_ms,"
                + "Average_ms,Median_ms\n"
        );

        for (var entry : groups.entrySet()) {

            PerformanceStatistics s =
                    statistics(entry.getValue());

            csv.append(entry.getKey()).append(',')
                    .append(s.measuredRuns()).append(',')
                    .append(format(s.minimum())).append(',')
                    .append(format(s.maximum())).append(',')
                    .append(format(s.average())).append(',')
                    .append(format(s.median())).append('\n');

            System.out.printf(
                    "%s | Min=%.3f | Max=%.3f"
                    + " | Avg=%.3f | Median=%.3f ms%n",

                    entry.getKey(),
                    s.minimum(),
                    s.maximum(),
                    s.average(),
                    s.median()
            );

            test(
                    entry.getKey() + " timing statistics",

                    s.measuredRuns() == MEASURED_RUNS

                            && s.minimum() >= 0

                            && s.minimum() <= s.average()

                            && s.average() <= s.maximum()

                            && s.minimum() <= s.median()

                            && s.median() <= s.maximum()
            );
        }

        return csv.toString();
    }

    private static String manifestCSV(
            Map<String, String> hashes
    ) {

        StringBuilder csv = new StringBuilder();

        csv.append("File,SHA256\n");

        for (var entry : hashes.entrySet()) {

            csv.append('"')
                    .append(
                            entry.getKey()
                                    .replace("\"", "\"\"")
                    )
                    .append('"')
                    .append(',')
                    .append(entry.getValue())
                    .append('\n');
        }

        return csv.toString();
    }

    private static void export(
            String filename,
            String content
    ) throws IOException {

        Path file = OUTPUT.resolve(filename);

        Files.writeString(file, content);

        System.out.println(
                "EXPORTED: " + file.getFileName()
        );
    }

    // ==========================================
    // MAIN INTEGRATION PROGRAM
    // ==========================================

    public static void main(String[] args)
            throws Exception {

        Locale.setDefault(Locale.US);

        passedTests = 0;

        failedTests = 0;

        long started = System.nanoTime();

        title(
                "SILICONROUTE V17 - FINAL INTEGRATION TEST"
        );

        System.out.println("DAY 18 - STEP 8");

        System.out.println(
                "Netlist directory: " + ROOT
        );

        Map<String, String> originalFiles =
                snapshotFiles();

        List<Measurement> allMeasurements =
                new ArrayList<>();

        StringBuilder crossDesignCSV =
                new StringBuilder();

        crossDesignCSV.append(
                "Module,Gates,Nets,Pins,Terminals,"
                + "Cell_Area,Layers,Standard_Connected,"
                + "Total_Sinks,Standard_Connectivity,"
                + "Complete_Nets,Open_Nets,"
                + "Shorts,Integrity_Errors\n"
        );

        StringBuilder designSummary =
                new StringBuilder();

        int combinedGates = 0;

        int combinedNets = 0;

        int combinedPins = 0;

        int combinedTerminals = 0;

        int combinedSinks = 0;

        long combinedArea = 0;

        // ======================================
        // PHASE 1
        // ======================================

        title("PHASE 1: FIVE REAL HARDWARE DESIGNS");

        for (DesignReference ref : REFERENCES) {

            System.out.println();

            System.out.println(
                    "MODULE: " + ref.module()
            );

            PhysicalNetlist physical =
                    loadDesign(ref);

            long area = physicalArea(physical);

            int sinks = countSinks(physical);

            test(
                    ref.module() + " module imported",

                    physical.getModuleName()
                            .equals(ref.module())
            );

            test(
                    ref.module() + " physical inventory",

                    physical.getGateCount() == ref.gates()

                            && physical.getNetCount()
                            == ref.nets()

                            && physical.getPinCount()
                            == ref.pins()

                            && physical.getTerminalCount()
                            == ref.terminals()
            );

            test(
                    ref.module() + " area and sink accounting",

                    area == ref.area()
                            && sinks == ref.sinks()
            );

            test(
                    ref.module() + " physical netlist integrity",

                    physical.isValid()

                            && physical.isReadyForRouting()

                            && physical.getPinCollisionCount() == 0

                            && physical.getRoutableNetCount()
                            == ref.nets()
            );

            combinedGates += physical.getGateCount();

            combinedNets += physical.getNetCount();

            combinedPins += physical.getPinCount();

            combinedTerminals +=
                    physical.getTerminalCount();

            combinedSinks += sinks;

            combinedArea += area;

            Measurement warmup = null;

            for (int i = 0; i < WARMUP_RUNS; i++) {

                warmup = standardRouting(
                        physical,
                        0
                );
            }

            List<Measurement> measured =
                    new ArrayList<>();

            for (int i = 1; i <= MEASURED_RUNS; i++) {

                Measurement result =
                        standardRouting(
                                physical,
                                i
                        );

                measured.add(result);

                allMeasurements.add(result);

                System.out.printf(
                        "Run %d | Connected=%d/%d"
                        + " | Time=%.3f ms%n",

                        i,
                        result.connectedSinks(),
                        result.totalSinks(),
                        result.elapsedMilliseconds()
                );
            }

            Measurement first = measured.get(0);

            final Measurement warmupReference = warmup;

            test(
                    ref.module() + " routing integrity",

                    measured.stream().allMatch(
                            m -> m.valid()

                                    && m.totalSinks()
                                    == ref.sinks()

                                    && m.connectedSinks() >= 0

                                    && m.connectedSinks()
                                    <= m.totalSinks()

                                    && m.completeNets()
                                    + m.openNets()
                                    == ref.nets()
                    )
            );

            test(
                    ref.module() + " deterministic routing",

                    measured.stream().allMatch(
                            m -> m.sameRouting(first)
                    )

                            && warmupReference != null

                            && first.sameRouting(
                                    warmupReference
                            )
            );

            crossDesignCSV
                    .append(ref.module()).append(',')
                    .append(ref.gates()).append(',')
                    .append(ref.nets()).append(',')
                    .append(ref.pins()).append(',')
                    .append(ref.terminals()).append(',')
                    .append(area).append(',')
                    .append(
                            physical.getConfig()
                                    .getLayerCount()
                    ).append(',')
                    .append(first.connectedSinks()).append(',')
                    .append(first.totalSinks()).append(',')
                    .append(format(
                            first.connectivity()
                    )).append(',')
                    .append(first.completeNets()).append(',')
                    .append(first.openNets()).append(',')
                    .append(first.shorts()).append(',')
                    .append(first.integrityErrors()).append('\n');

            designSummary.append(
                    String.format(
                            Locale.US,
                            "%-24s %5d %5d %8.4f%%%n",

                            ref.module(),
                            ref.gates(),
                            ref.nets(),
                            first.connectivity()
                    )
            );
        }

        // ======================================
        // PHASE 2
        // ======================================

        title("PHASE 2: COMBINED HARDWARE REGRESSION");

        test(
                "All five real designs evaluated",

                REFERENCES.size() == 5
        );

        test(
                "147 combined physical gates",

                combinedGates == 147
        );

        test(
                "174 combined electrical nets",

                combinedNets == 174
        );

        test(
                "485 combined physical pins",

                combinedPins == 485
        );

        test(
                "44 combined external terminals",

                combinedTerminals == 44
        );

        test(
                "311 combined sink endpoints",

                combinedSinks == 311
        );

        test(
                "1290 combined physical cell area",

                combinedArea == 1290
        );

        // ======================================
        // PHASE 3
        // ======================================

        title("PHASE 3: ACTUAL V17 ROUTING REPLAY");

        RoutingClosureValidator.Data data =
                RoutingClosureValidator.loadData();

        String history =
                historicalComparison(data);

        auditFinal(data);

        // ======================================
        // PHASE 4
        // ======================================

        title("PHASE 4: FAILURE CLASSIFICATION");

        auditFailures(data.finalResult());

        // ======================================
        // PHASE 5
        // ======================================

        title("PHASE 5: LAYER RESOURCE VALIDATION");

        String layerCSV =
                auditLayers(data.finalResult());

        // ======================================
        // PHASE 6
        // ======================================

        title("PHASE 6: VALIDATION PERFORMANCE");

        for (int i = 0; i < WARMUP_RUNS; i++) {

            replayV17(data, 0);
        }

        List<Measurement> replayMeasurements =
                new ArrayList<>();

        for (int i = 1; i <= MEASURED_RUNS; i++) {

            Measurement m = replayV17(data, i);

            replayMeasurements.add(m);

            allMeasurements.add(m);

            System.out.printf(
                    "V17 replay %d"
                    + " | Connected=%d/%d"
                    + " | Time=%.3f ms%n",

                    i,
                    m.connectedSinks(),
                    m.totalSinks(),
                    m.elapsedMilliseconds()
            );
        }

        Measurement replayReference =
                replayMeasurements.get(0);

        test(
                "Repeated V17 validation is deterministic",

                replayMeasurements.stream().allMatch(
                        m -> m.sameRouting(replayReference)
                )
        );

        test(
                "Repeated V17 connected sink identities match",

                replayMeasurements.stream().allMatch(
                        m -> m.connectedPins().equals(
                                data.finalResult()
                                        .connectedPins()
                        )
                )
        );

        test(
                "Repeated V17 integrity validation",

                replayMeasurements.stream().allMatch(
                        Measurement::valid
                )
        );

        test(
                "Final V17 reference independently reproduced",

                replayReference.connectedSinks() == 195

                        && replayReference.completeNets() == 96

                        && replayReference.openNets() == 34

                        && replayReference.wireLength() == 5017

                        && replayReference.vias() == 686
        );

        test(
                "18 measured benchmark executions",

                allMeasurements.size() == 18
        );

        // ======================================
        // PHASE 7
        // ======================================

        title("PHASE 7: GUI EXPORT VERIFICATION");

        verifyDashboard();

        // ======================================
        // PHASE 8
        // ======================================

        title("PHASE 8: PERFORMANCE STATISTICS");

        String performanceCSV =
                statisticsCSV(allMeasurements);

        // ======================================
        // PHASE 9
        // ======================================

        title("PHASE 9: PREVIOUS FILE PRESERVATION");

        Map<String, String> finalFiles =
                snapshotFiles();

        test(
                "Original netlists and reports unchanged",

                originalFiles.equals(finalFiles)
        );

        System.out.println(
                "Protected files: " + originalFiles.size()
        );

        // ======================================
        // FINAL REPORT CONSTRUCTION
        // ======================================

        var finalResult = data.finalResult();

        int connected =
                finalResult.connectedSinks();

        int total =
                finalResult.totalSinks();

        double v13Baseline =
                percent(80, 245);

        double v16 =
                data.v16().connectivity();

        double v17 =
                finalResult.connectivity();

        double totalGain =
                v17 - v13Baseline;

        double v17Gain =
                v17 - v16;

        StringBuilder summary =
                new StringBuilder();

        summary.append(
                "==========================================\n"
                + "SILICONROUTE V17 - FINAL INTEGRATION REPORT\n"
                + "==========================================\n\n"
        );

        summary.append(
                "STANDARD ROUTING REGRESSION\n"
                + "------------------------------------------\n"
        );

        summary.append(
                String.format(
                        "%-24s %5s %5s %10s%n",
                        "Module",
                        "Gates",
                        "Nets",
                        "Standard %"
                )
        );

        summary.append(designSummary);

        summary.append(
                "\nACTUAL ALU V17 CLOSURE RESULT\n"
                + "------------------------------------------\n"
        );

        summary.append(
                "Physical gates: 119\n"
                + "Electrical nets: 130\n"
                + "Physical pins: 375\n"
                + "External terminals: 18\n"
                + "Die dimensions: 64 x 45\n"
                + "Metal layers: 4\n"
                + "Total sinks: " + total + "\n"
                + "Connected sinks: " + connected + "\n"
                + "Disconnected sinks: "
                + finalResult.disconnectedSinks() + "\n"
                + "Complete nets: "
                + finalResult.completeNets() + "\n"
                + "Open nets: "
                + finalResult.openNets() + "\n"
                + "Wire length: "
                + finalResult.wireLength() + "\n"
                + "Vias: "
                + finalResult.vias() + "\n"
                + "Occupied routing resources: "
                + finalResult.owners().size() + "\n"
                + "Over-cell routing resources: "
                + finalResult.overCellNodes() + "\n"
        );

        summary.append(
                "\nCONNECTIVITY PROGRESSION\n"
                + "------------------------------------------\n"
                + "V13 two-layer baseline: "
                + format(v13Baseline) + "%\n"

                + "V13 four-layer baseline: 40.0000%\n"
                + "V14 negotiated routing: 46.1224%\n"
                + "V15 joint optimization: 55.9184%\n"
                + "V16 access-aware routing: 60.0000%\n"

                + "V16 resource optimization: "
                + format(v16) + "%\n"

                + "V17 negotiated closure: "
                + format(data.step3().connectivity()) + "%\n"

                + "V17 multi-net recovery: "
                + format(data.step4().connectivity()) + "%\n"

                + "V17 final closure: "
                + format(v17) + "%\n"

                + "Gain over V16: "
                + format(v17Gain)
                + " percentage points\n"

                + "Gain over original V13: "
                + format(totalGain)
                + " percentage points\n"

                + "Net additional connected sinks "
                + "over V13: " + (connected - 80) + "\n"
        );

        summary.append(
                "\nREMAINING FAILURES\n"
                + "------------------------------------------\n"
        );

        for (var type :
                RoutingClosureValidator.FailureType.values()) {

            summary.append(type.name())
                    .append(": ")
                    .append(finalResult.count(type))
                    .append('\n');
        }

        summary.append(
                "\nCOMBINED HARDWARE STATISTICS\n"
                + "------------------------------------------\n"
                + "Real hardware designs: 5\n"
                + "Combined physical gates: "
                + combinedGates + "\n"
                + "Combined electrical nets: "
                + combinedNets + "\n"
                + "Combined physical pins: "
                + combinedPins + "\n"
                + "Combined external terminals: "
                + combinedTerminals + "\n"
                + "Combined sink endpoints: "
                + combinedSinks + "\n"
                + "Combined physical cell area: "
                + combinedArea + "\n"
        );

        summary.append(
                "\nPERFORMANCE BENCHMARKING\n"
                + "------------------------------------------\n"
                + "Warm-up executions per group: "
                + WARMUP_RUNS + "\n"

                + "Measured executions per group: "
                + MEASURED_RUNS + "\n"

                + "Total measured executions: "
                + allMeasurements.size() + "\n"

                + "Standard benchmark scope: "
                + "Routing and independent validation\n"

                + "V17 benchmark scope: "
                + "Saved-route independent validation replay\n"

                + "Full V17 optimization runtime "
                + "not measured in this test.\n"
        );

        summary.append(
                "\nFINAL VALIDATION\n"
                + "------------------------------------------\n"

                + "Short circuits: "
                + finalResult.shortNodes() + "\n"

                + "Integrity errors: "
                + finalResult.issues().size() + "\n"

                + "Closure status: "
                + finalResult.status().name() + "\n"

                + "Routing completion: "
                + (finalResult.isComplete()
                        ? "COMPLETE"
                        : "INCOMPLETE") + "\n"

                + "Previous tracked files preserved: "
                + (originalFiles.equals(finalFiles)
                        ? "YES"
                        : "NO") + "\n"

                + "Technology-specific DRC: NOT PERFORMED\n"
                + "Manufacturing sign-off: NOT PERFORMED\n"
                + "Layout units: ABSTRACT\n"
        );

        summary.append(
                "\nINTEGRATION TEST RESULTS\n"
                + "------------------------------------------\n"
                + "Total tests: "
                + (passedTests + failedTests) + "\n"
                + "Passed tests: "
                + passedTests + "\n"
                + "Failed tests: "
                + failedTests + "\n"
        );

        double elapsedSeconds =
                (System.nanoTime() - started)
                        / 1_000_000_000.0;

        summary.append(
                "Execution time before exports: "
                + format(elapsedSeconds)
                + " seconds\n"
        );

        // ======================================
        // FINAL CSV EXPORTS
        // ======================================

        title("PHASE 10: FINAL REPORT EXPORTS");

        Files.createDirectories(OUTPUT);

        export(
                "v17_final_test_summary.txt",
                summary.toString()
        );

        export(
                "v17_cross_design_benchmark.csv",
                crossDesignCSV.toString()
        );

        export(
                "v17_alu_reference_comparison.csv",
                history
        );

        export(
                "v17_performance_runs.csv",
                measurementsCSV(allMeasurements)
        );

        export(
                "v17_performance_statistics.csv",
                performanceCSV
        );

        export(
                "v17_layer_resource_validation.csv",
                layerCSV
        );

        export(
                "v17_previous_file_manifest.csv",
                manifestCSV(originalFiles)
        );

        // ======================================
        // FINAL CONSOLE SUMMARY
        // ======================================

        title("FINAL SILICONROUTE V17 TEST REPORT");

        System.out.println(summary);

        System.out.println(
                "Final reports exported: 7"
        );

        System.out.println(
                "Report directory: " + OUTPUT
        );

        System.out.println(
                "=========================================="
        );

        if (failedTests > 0) {

            System.out.println(
                    "INTEGRATION TEST FAILURES: "
                    + failedTests
            );

            throw new AssertionError(
                    "SiliconRoute V17 verification failed"
            );
        }

        System.out.println(
                "ALL " + passedTests
                + " ROUTING CLOSURE TESTS PASSED!"
        );

        System.out.println();

        System.out.println(
                "ALL FIVE REAL HARDWARE DESIGNS VERIFIED!"
        );

        System.out.println(
                "18 MEASURED BENCHMARK EXECUTIONS COMPLETED!"
        );

        System.out.println(
                "ACTUAL ALU CONNECTIVITY: "
                + format(v17) + "%"
        );

        System.out.println(
                "SHORT CIRCUITS: 0"
        );

        System.out.println(
                "INTEGRITY ERRORS: 0"
        );

        System.out.println(
                "ROUTING STATUS: "
                + finalResult.status().name()
        );

        System.out.println(
                "PREVIOUS TRACKED REPORTS: PRESERVED"
        );

        System.out.println(
                "FINAL V17 REPORTS: EXPORTED"
        );

        System.out.println();

        System.out.println(
                "DAY 18 - ALL 8 STEPS COMPLETE!"
        );

        System.out.println(
                "SILICONROUTE V17 DEVELOPMENT COMPLETE!"
        );

        System.out.println();

        System.out.println(
                "NEXT: DAY 19 - TIMING AND POWER ANALYSIS"
        );

        System.out.println(
                "=========================================="
        );
    }
}