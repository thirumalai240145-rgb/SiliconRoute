package com.siliconroute.optimization;

import java.awt.image.BufferedImage;

import java.io.IOException;
import java.io.InputStream;

import java.nio.file.Files;
import java.nio.file.Path;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import javax.imageio.ImageIO;

import com.siliconroute.eda.YosysCell.BitRef;
import com.siliconroute.eda.YosysDesign;
import com.siliconroute.eda.YosysNetlistImporter;

import com.siliconroute.realrouting.RoutingConfig;
import com.siliconroute.realrouting.RoutingPin.GridPoint;

import com.siliconroute.realrouting.PhysicalNetlistBuilder;
import com.siliconroute.realrouting.PhysicalNetlistBuilder.PhysicalNetlist;

import com.siliconroute.realrouting.MultiLayerRouter;
import com.siliconroute.realrouting.MultiLayerRouter.RouterOptions;
import com.siliconroute.realrouting.MultiLayerRouter.DesignRoutingResult;

import com.siliconroute.optimization.RoutingConflictAnalyzer.ConflictReport;
import com.siliconroute.optimization.NetPriorityOptimizer.PriorityResult;

import com.siliconroute.optimization.RipUpRerouteEngine.RoutingState;
import com.siliconroute.optimization.RipUpRerouteEngine.RoutingMetrics;
import com.siliconroute.optimization.RipUpRerouteEngine.RecoveryResult;

public final class OptimizationTest {

    public static final String VERSION = "V14";

    private static final Path EDA_DIRECTORY = Path.of(

            System.getProperty("user.home"),

            "Documents",

            "SiliconRoute_EDA"
    );

    private static final Path REPORT_DIRECTORY =

            EDA_DIRECTORY.resolve("optimization_test_reports");

    private static final int BENCHMARK_REPETITIONS = 3;

    // ==========================================
    // REAL HARDWARE REFERENCES
    // ==========================================

    private record DesignReference(

            String name,

            int gates,

            int nets,

            int pins,

            int sinks

    ) {
    }

    private static final List<DesignReference> DESIGNS = List.of(

            new DesignReference(

                    "simple_and", 1, 3, 6, 3
            ),

            new DesignReference(

                    "half_adder", 2, 4, 10, 6
            ),

            new DesignReference(

                    "full_adder", 5, 8, 20, 12
            ),

            new DesignReference(

                    "ripple_carry_adder", 20, 29, 74, 45
            ),

            new DesignReference(

                    "alu_4bit", 119, 130, 375, 245
            )
    );

    // ==========================================
    // TEST RESULT MODELS
    // ==========================================

    private record TestRecord(

            String design,

            String test,

            boolean passed,

            String detail

    ) {
    }

    private record Stage(

            String name,

            int layers,

            RoutingMetrics metrics,

            double elapsedMilliseconds,

            boolean integrityValid

    ) {
    }

    private record BenchmarkSample(

            int repetition,

            double milliseconds,

            int connectedSinks,

            int completeNets,

            long wireLength,

            long vias,

            long expandedNodes,

            boolean integrityValid,

            boolean deterministic

    ) {
    }

    private record BenchmarkStatistics(

            double minimum,

            double maximum,

            double average,

            double median,

            double standardDeviation

    ) {
    }

    private record RoutePointKey(

            String bit,

            int pathIndex,

            int pointIndex

    ) {
    }

    private record DesignRun(

            DesignReference reference,

            List<Stage> stages,

            List<BenchmarkSample> samples,

            BenchmarkStatistics statistics,

            double importMilliseconds,

            double analysisMilliseconds,

            double priorityMilliseconds,

            String selectedStage,

            RoutingMetrics bestMetrics,

            AdaptiveRoutingOptimizer.Result adaptive,

            NegotiatedCongestionRouter.Result negotiated,

            double totalMilliseconds

    ) {

        private DesignRun {

            stages = List.copyOf(stages);

            samples = List.copyOf(samples);
        }
    }

    private static final List<TestRecord> tests =

            new ArrayList<>();

    // ==========================================
    // BASIC UTILITIES
    // ==========================================

    private static double elapsed(long start) {

        return (System.nanoTime() - start)

                / 1_000_000.0;
    }

    private static String format(double value) {

        return String.format(

                Locale.US,

                "%.4f",

                value
        );
    }

    private static boolean check(

            String design,

            String name,

            boolean condition) {

        return check(

                design,

                name,

                condition,

                condition ? "Verified" : "Mismatch detected"
        );
    }

    private static boolean check(

            String design,

            String name,

            boolean condition,

            String detail) {

        tests.add(

                new TestRecord(

                        design,

                        name,

                        condition,

                        detail
                )
        );

        System.out.printf(

                "TEST %03d %s | %s | %s%n",

                tests.size(),

                condition ? "PASSED" : "FAILED",

                design,

                name
        );

        if (!condition) {

            System.out.println("  Detail: " + detail);
        }

        return condition;
    }

    private static void require(

            String design,

            String name,

            boolean condition) {

        if (!check(design, name, condition)) {

            throw new IllegalStateException(

                    "Critical verification failed: " + name
            );
        }
    }

    private static Stage findStage(

            List<Stage> stages,

            String name) {

        for (Stage stage : stages) {

            if (stage.name().equals(name)) {

                return stage;
            }
        }

        throw new IllegalArgumentException(

                "Missing pipeline stage: " + name
        );
    }

    // ==========================================
    // QUALITY COMPARISON
    // ==========================================

    private static int compare(

            RoutingMetrics a,

            RoutingMetrics b) {

        int result = Integer.compare(

                a.connectedSinks(),

                b.connectedSinks()
        );

        if (result != 0) {
            return result;
        }

        result = Integer.compare(

                a.fullyRoutedNets(),

                b.fullyRoutedNets()
        );

        if (result != 0) {
            return result;
        }

        result = Long.compare(

                b.wireLength(),

                a.wireLength()
        );

        if (result != 0) {
            return result;
        }

        return Long.compare(

                b.viaCount(),

                a.viaCount()
        );
    }

    private static void displayStage(Stage stage) {

        RoutingMetrics metrics = stage.metrics();

        System.out.println(

                stage.name()

                + " | Layers: " + stage.layers()

                + " | Sinks: "

                + metrics.connectedSinks()

                + "/" + metrics.getTotalSinks()

                + " | Connectivity: "

                + format(metrics.getConnectivityPercentage())

                + "% | Complete nets: "

                + metrics.fullyRoutedNets()

                + " | Time: "

                + format(stage.elapsedMilliseconds())

                + " ms"
        );
    }

    // ==========================================
    // BENCHMARK STATISTICS
    // ==========================================

    private static BenchmarkStatistics calculateStatistics(

            List<BenchmarkSample> samples) {

        if (samples.isEmpty()) {

            throw new IllegalArgumentException(

                    "No measured benchmark samples"
            );
        }

        double[] times = samples.stream()

                .mapToDouble(BenchmarkSample::milliseconds)

                .toArray();

        Arrays.sort(times);

        double minimum = times[0];

        double maximum = times[times.length - 1];

        double average = Arrays.stream(times)

                .average()

                .orElseThrow();

        double median;

        if (times.length % 2 == 0) {

            median = (

                    times[times.length / 2 - 1]

                    + times[times.length / 2]

            ) / 2.0;

        } else {

            median = times[times.length / 2];
        }

        double variance = 0;

        for (double time : times) {

            double difference = time - average;

            variance += difference * difference;
        }

        double deviation = Math.sqrt(

                variance / times.length
        );

        return new BenchmarkStatistics(

                minimum,

                maximum,

                average,

                median,

                deviation
        );
    }

    // ==========================================
    // ROUTE DETERMINISM VERIFICATION
    // ==========================================

    private static boolean identicalLayouts(

            NegotiatedCongestionRouter.Layout first,

            NegotiatedCongestionRouter.Layout second) {

        if (!first.getMetrics().equals(second.getMetrics())) {

            return false;
        }

        if (!first.getPlans().keySet().equals(

                second.getPlans().keySet())) {

            return false;
        }

        for (BitRef bit : first.getPlans().keySet()) {

            var a = first.getPlans().get(bit);

            var b = second.getPlans().get(bit);

            if (!a.paths().equals(b.paths())

                    || !a.connected().equals(b.connected())) {

                return false;
            }
        }

        return true;
    }

    private static long searchNodes(

            NegotiatedCongestionRouter.Result result) {

        return result.rounds().stream()

                .mapToLong(

                        NegotiatedCongestionRouter.RoundResult

                                ::expandedNodes
                )

                .sum();
    }

    // ==========================================
    // ACTUAL PERFORMANCE BENCHMARKING
    // ==========================================

    private static List<BenchmarkSample> benchmark(

            String name,

            NegotiatedCongestionRouter.Layout seed,

            Map<GridPoint, Integer> resourceHistory,

            Map<BitRef, Double> priorityHistory,

            NegotiatedCongestionRouter.Result reference) {

        List<BenchmarkSample> samples = new ArrayList<>();

        System.out.println(

                "\nBENCHMARKING: " + name
        );

        System.out.println(

                "Initial optimization run used as warm-up"
        );

        System.out.println(

                "Measured repetitions: " + BENCHMARK_REPETITIONS
        );

        for (int repetition = 1;

                repetition <= BENCHMARK_REPETITIONS;

                repetition++) {

            long start = System.nanoTime();

            NegotiatedCongestionRouter.Result measured =

                    new NegotiatedCongestionRouter()

                            .optimize(

                                    seed,

                                    resourceHistory,

                                    priorityHistory
                            );

            double milliseconds = elapsed(start);

            // Separate independent verification after timing.

            boolean valid =

                    NegotiatedCongestionRouter.validate(

                            measured.best()

                    ).isValid();

            boolean deterministic = identicalLayouts(

                    reference.best(),

                    measured.best()
            );

            RoutingMetrics metrics =

                    measured.best().getMetrics();

            samples.add(

                    new BenchmarkSample(

                            repetition,

                            milliseconds,

                            metrics.connectedSinks(),

                            metrics.fullyRoutedNets(),

                            metrics.wireLength(),

                            metrics.viaCount(),

                            searchNodes(measured),

                            valid,

                            deterministic
                    )
            );

            check(

                    name,

                    "Benchmark " + repetition

                        + " independently valid",

                    valid
            );

            check(

                    name,

                    "Benchmark " + repetition

                        + " deterministic route geometry",

                    deterministic
            );

            System.out.println(

                    "BENCHMARK RUN " + repetition

                    + " | Time: " + format(milliseconds)

                    + " ms | Connected sinks: "

                    + metrics.connectedSinks()
            );
        }

        return List.copyOf(samples);
    }

    // ==========================================
    // COMPLETE HARDWARE OPTIMIZATION PIPELINE
    // ==========================================

    private static DesignRun runDesign(

            DesignReference reference) throws IOException {

        String name = reference.name();

        long totalStart = System.nanoTime();

        System.out.println(

                "\n=========================================="
        );

        System.out.println(

                "REAL HARDWARE INTEGRATION: "

                + name.toUpperCase(Locale.ROOT)
        );

        System.out.println(

                "=========================================="
        );

        List<Stage> stages = new ArrayList<>();

        // ======================================
        // STAGE 1: YOSYS IMPORT
        // ======================================

        long start = System.nanoTime();

        YosysDesign design =

                new YosysNetlistImporter()

                        .importNetlist(

                                EDA_DIRECTORY.resolve(

                                        name + ".json"
                                )
                        );

        double importMilliseconds = elapsed(start);

        // ======================================
        // STAGE 2: ORIGINAL AUTOMATIC ROUTING
        // ======================================

        start = System.nanoTime();

        DesignRoutingResult baseline =

                new MultiLayerRouter().route(design);

        double baselineMilliseconds = elapsed(start);

        RoutingState baselineState =

                RoutingState.from(baseline);

        boolean baselineValid =

                RipUpRerouteEngine.validateState(

                        baselineState

                ).isIntegrityValid();

        require(

                name,

                "Original baseline integrity",

                baselineValid
        );

        stages.add(

                new Stage(

                        "BASELINE",

                        baseline.getNetlist()

                                .getConfig()

                                .getLayerCount(),

                        baselineState.getMetrics(),

                        baselineMilliseconds,

                        baselineValid
                )
        );

        Map<GridPoint, BitRef> baselineOwners =

                Map.copyOf(

                        baseline.getGrid().getWireOwners()
                );

        // ======================================
        // STAGE 3: FOUR-LAYER ROUTING
        // ======================================

        start = System.nanoTime();

        RoutingConfig config =

                baseline.getNetlist()

                        .getConfig()

                        .withLayerCount(4)

                        .withSearchLimits(250000, 4);

        PhysicalNetlist netlist =

                PhysicalNetlistBuilder.build(

                        design,

                        config
                );

        DesignRoutingResult fourLayers =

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

        double fourLayerMilliseconds = elapsed(start);

        RoutingState fourState =

                RoutingState.from(fourLayers);

        boolean fourValid =

                RipUpRerouteEngine.validateState(

                        fourState

                ).isIntegrityValid();

        require(

                name,

                "Four-layer routing integrity",

                fourValid
        );

        stages.add(

                new Stage(

                        "FOUR_LAYER",

                        config.getLayerCount(),

                        fourState.getMetrics(),

                        fourLayerMilliseconds,

                        fourValid
                )
        );

        require(

                name,

                "Physical gate inventory matches reference",

                netlist.getGateCount() == reference.gates()
        );

        require(

                name,

                "Electrical net inventory matches reference",

                netlist.getNetCount() == reference.nets()
        );

        require(

                name,

                "Physical pin inventory matches reference",

                netlist.getPinCount() == reference.pins()
        );

        require(

                name,

                "Electrical sink accounting matches reference",

                fourState.getMetrics().getTotalSinks()

                        == reference.sinks()
        );

        check(

                name,

                "Four metal layers configured",

                config.getLayerCount() == 4
        );

        Map<GridPoint, BitRef> fourOwners =

                Map.copyOf(

                        fourLayers.getGrid().getWireOwners()
                );

        // ======================================
        // STAGE 4: CONFLICT ANALYSIS
        // ======================================

        start = System.nanoTime();

        ConflictReport conflicts =

                RoutingConflictAnalyzer.analyze(fourLayers);

        CongestionHistory history =

                new CongestionHistory(

                        fourLayers.getModuleName(),

                        config
                );

        history.recordRouting(

                "FOUR_LAYER_RECOVERY",

                fourLayers,

                conflicts
        );

        double analysisMilliseconds = elapsed(start);

        // ======================================
        // STAGE 5: PRIORITY OPTIMIZATION
        // ======================================

        start = System.nanoTime();

        PriorityResult priorities =

                new NetPriorityOptimizer()

                        .optimize(

                                fourLayers,

                                conflicts,

                                history
                        );

        double priorityMilliseconds = elapsed(start);

        require(

                name,

                "Historical priority model valid",

                priorities.isValid()
        );

        // ======================================
        // STAGE 6: RIP-UP AND REROUTE
        // ======================================

        start = System.nanoTime();

        RecoveryResult recovery =

                new RipUpRerouteEngine()

                        .optimize(

                                fourLayers,

                                priorities
                        );

        double recoveryMilliseconds = elapsed(start);

        RoutingState recovered =

                recovery.getFinalState();

        RoutingMetrics recoveredMetrics =

                recovered.getMetrics();

        boolean recoveredValid =

                RipUpRerouteEngine.validateState(

                        recovered

                ).isIntegrityValid();

        require(

                name,

                "Rip-up and reroute integrity",

                recoveredValid
        );

        check(

                name,

                "Recovery does not reduce connectivity",

                recoveredMetrics.connectedSinks()

                        >= fourState.getMetrics().connectedSinks()
        );

        check(

                name,

                "Recovery preserves original sink identities",

                recovered.getConnectedPins()

                        .containsAll(

                                fourState.getConnectedPins()
                        )
        );

        check(

                name,

                "Recovery preserves original complete nets",

                recovered.getFullyRoutedBits()

                        .containsAll(

                                fourState.getFullyRoutedBits()
                        )
        );

        stages.add(

                new Stage(

                        "RIP_UP_RECOVERY",

                        4,

                        recoveredMetrics,

                        recoveryMilliseconds,

                        recoveredValid
                )
        );

        Map<GridPoint, BitRef> recoveredOwners =

                recovered.getWireOwners();

        // ======================================
        // STAGE 7: ADAPTIVE OPTIMIZATION BRANCH
        // ======================================

        start = System.nanoTime();

        AdaptiveRoutingOptimizer.Result adaptive =

                new AdaptiveRoutingOptimizer()

                        .optimize(

                                recovered,

                                priorities
                        );

        double adaptiveMilliseconds = elapsed(start);

        boolean adaptiveValid =

                AdaptiveRoutingOptimizer.validate(

                        adaptive.best(),

                        adaptive.best().createGrid()

                ).isValid();

        require(

                name,

                "Adaptive independently validated",

                adaptiveValid
        );

        check(

                name,

                "Adaptive connectivity non-decreasing",

                adaptive.best().getMetrics().connectedSinks()

                        >= recoveredMetrics.connectedSinks()
        );

        check(

                name,

                "Adaptive preserves recovered sink identities",

                adaptive.best().getConnectedPins()

                        .containsAll(

                                recovered.getConnectedPins()
                        )
        );

        check(

                name,

                "Adaptive preserves recovered complete nets",

                adaptive.best().getCompleteNets()

                        .containsAll(

                                recovered.getFullyRoutedBits()
                        )
        );

        stages.add(

                new Stage(

                        "ADAPTIVE",

                        4,

                        adaptive.best().getMetrics(),

                        adaptiveMilliseconds,

                        adaptiveValid
                )
        );

        // ======================================
        // STAGE 8: NEGOTIATED ROUTING BRANCH
        // ======================================

        Map<GridPoint, Integer> resourceHistory =

                new HashMap<>();

        for (var node : history.getNodeHistory()) {

            resourceHistory.put(

                    node.location(),

                    (int) Math.min(

                            30,

                            Math.round(

                                    Math.max(

                                            0.0,

                                            node.adaptivePenalty()
                                    ) / 10.0
                            )
                    )
            );
        }

        Map<BitRef, Double> priorityHistory =

                new HashMap<>();

        for (var priority : priorities.getPriorities()) {

            priorityHistory.put(

                    priority.bit(),

                    priority.priorityScore()
            );
        }

        resourceHistory = Map.copyOf(resourceHistory);

        priorityHistory = Map.copyOf(priorityHistory);

        NegotiatedCongestionRouter.Layout seed =

                NegotiatedCongestionRouter.Layout.from(

                        recovered
                );

        require(

                name,

                "Negotiated seed integrity",

                NegotiatedCongestionRouter

                        .validate(seed)

                        .isValid()
        );

        start = System.nanoTime();

        NegotiatedCongestionRouter.Result negotiated =

                new NegotiatedCongestionRouter()

                        .optimize(

                                seed,

                                resourceHistory,

                                priorityHistory
                        );

        double negotiatedMilliseconds = elapsed(start);

        boolean negotiatedValid =

                NegotiatedCongestionRouter.validate(

                        negotiated.best()

                ).isValid();

        require(

                name,

                "Negotiated final routing integrity",

                negotiatedValid
        );

        RoutingMetrics finalMetrics =

                negotiated.best().getMetrics();

        check(

                name,

                "Negotiated connectivity non-decreasing",

                finalMetrics.connectedSinks()

                        >= recoveredMetrics.connectedSinks()
        );

        check(

                name,

                "Negotiated complete-net count maintained",

                finalMetrics.fullyRoutedNets()

                        >= recoveredMetrics.fullyRoutedNets()
        );

        check(

                name,

                "Zero negotiated short circuits",

                negotiated.validation().shortCircuits() == 0
        );

        check(

                name,

                "Zero negotiated integrity errors",

                negotiated.validation().integrityErrors() == 0
        );

        stages.add(

                new Stage(

                        "NEGOTIATED",

                        4,

                        finalMetrics,

                        negotiatedMilliseconds,

                        negotiatedValid
                )
        );

        // ======================================
        // STAGE 9: PROTECTED ROUTING FALLBACK
        // ======================================

        boolean protectedValid =

                NegotiatedCongestionRouter.validate(

                        negotiated.protectedBest()

                ).isValid();

        require(

                name,

                "Protected routing independently valid",

                protectedValid
        );

        check(

                name,

                "Protected routing preserves original sinks",

                negotiated.protectedBest().getConnectedPins()

                        .containsAll(seed.getConnectedPins())
        );

        check(

                name,

                "Protected routing preserves complete nets",

                negotiated.protectedBest().getCompleteNets()

                        .containsAll(seed.getCompleteNets())
        );

        stages.add(

                new Stage(

                        "PROTECTED_FALLBACK",

                        4,

                        negotiated.protectedBest().getMetrics(),

                        0.0,

                        protectedValid
                )
        );

        // ======================================
        // STAGE 10: CROSS-STAGE REGRESSION TESTS
        // ======================================

        boolean inventoryPreserved = true;

        for (Stage stage : stages) {

            if (stage.metrics().totalNets()

                        != reference.nets()

                    || stage.metrics().getTotalSinks()

                        != reference.sinks()) {

                inventoryPreserved = false;
            }
        }

        check(

                name,

                "Electrical inventory preserved in every stage",

                inventoryPreserved
        );

        check(

                name,

                "Every routing stage independently valid",

                stages.stream().allMatch(Stage::integrityValid)
        );

        check(

                name,

                "Final routing grid replay valid",

                negotiated.best()

                        .createGrid()

                        .isValid()
        );

        int previousBest = recoveredMetrics.connectedSinks();

        boolean monotonic = true;

        for (var round : negotiated.rounds()) {

            if (round.bestConnected() < previousBest) {

                monotonic = false;
            }

            previousBest = round.bestConnected();
        }

        check(

                name,

                "Best negotiated convergence is monotonic",

                monotonic
        );

        // ======================================
        // STAGE 11: THREE MEASURED BENCHMARKS
        // ======================================

        List<BenchmarkSample> samples = benchmark(

                name,

                seed,

                resourceHistory,

                priorityHistory,

                negotiated
        );

        BenchmarkStatistics statistics =

                calculateStatistics(samples);

        check(

                name,

                "All benchmark repetitions completed",

                samples.size() == BENCHMARK_REPETITIONS
        );

        check(

                name,

                "Benchmark statistics consistent",

                statistics.minimum() <= statistics.median()

                    && statistics.median() <= statistics.maximum()

                    && statistics.average() >= statistics.minimum()

                    && statistics.average() <= statistics.maximum()
        );

        // ======================================
        // STAGE 12: ORIGINAL STATE PROTECTION
        // ======================================

        check(

                name,

                "Original baseline state unchanged",

                baseline.getGrid()

                        .getWireOwners()

                        .equals(baselineOwners)
        );

        check(

                name,

                "Original four-layer state unchanged",

                fourLayers.getGrid()

                        .getWireOwners()

                        .equals(fourOwners)
        );

        check(

                name,

                "Recovered state unchanged",

                recovered.getWireOwners()

                        .equals(recoveredOwners)
        );

        // ======================================
        // SELECT BEST ELIGIBLE FOUR-LAYER CANDIDATE
        // ======================================

        Stage selected = findStage(

                stages,

                "RIP_UP_RECOVERY"
        );

        for (Stage candidate : stages) {

            if (candidate.name().equals("BASELINE")

                    || candidate.name().equals("FOUR_LAYER")

                    || !candidate.integrityValid()) {

                continue;
            }

            if (compare(

                    candidate.metrics(),

                    selected.metrics()) > 0) {

                selected = candidate;
            }
        }

        check(

                name,

                "Best selected candidate meets recovery reference",

                selected.metrics().connectedSinks()

                    >= recoveredMetrics.connectedSinks()

                && selected.metrics().fullyRoutedNets()

                    >= recoveredMetrics.fullyRoutedNets()
        );

        // ======================================
        // DESIGN SUMMARY
        // ======================================

        System.out.println(

                "\n------------------------------------------"
        );

        System.out.println(

                "PIPELINE SUMMARY: " + name
        );

        System.out.println(

                "------------------------------------------"
        );

        for (Stage stage : stages) {

            displayStage(stage);
        }

        System.out.println(

                "Selected stage: " + selected.name()
        );

        System.out.println(

                "Benchmark minimum: "

                + format(statistics.minimum()) + " ms"
        );

        System.out.println(

                "Benchmark maximum: "

                + format(statistics.maximum()) + " ms"
        );

        System.out.println(

                "Benchmark average: "

                + format(statistics.average()) + " ms"
        );

        System.out.println(

                "Benchmark median: "

                + format(statistics.median()) + " ms"
        );

        System.out.println(

                "Benchmark standard deviation: "

                + format(statistics.standardDeviation()) + " ms"
        );

        return new DesignRun(

                reference,

                stages,

                samples,

                statistics,

                importMilliseconds,

                analysisMilliseconds,

                priorityMilliseconds,

                selected.name(),

                selected.metrics(),

                adaptive,

                negotiated,

                elapsed(totalStart)
        );
    }

    // ==========================================
    // PREVIOUS REPORT READER
    // ==========================================

    private static Map<String, String> readSummary(Path file)

            throws IOException {

        Map<String, String> result =

                new LinkedHashMap<>();

        for (String line : Files.readAllLines(file)) {

            int index = line.indexOf(':');

            if (index > 0) {

                result.put(

                        line.substring(0, index).trim(),

                        line.substring(index + 1).trim()
                );
            }
        }

        return result;
    }

    // ==========================================
    // CSV READER
    // ==========================================

    private static List<Map<String, String>> readCSV(Path file)

            throws IOException {

        String content = Files.readString(file);

        List<List<String>> rows = new ArrayList<>();

        List<String> row = new ArrayList<>();

        StringBuilder field = new StringBuilder();

        boolean quoted = false;

        for (int i = 0; i < content.length(); i++) {

            char c = content.charAt(i);

            if (c == '"') {

                if (quoted

                        && i + 1 < content.length()

                        && content.charAt(i + 1) == '"') {

                    field.append('"');

                    i++;

                } else {

                    quoted = !quoted;
                }

            } else if (c == ',' && !quoted) {

                row.add(field.toString());

                field.setLength(0);

            } else if ((c == '\n' || c == '\r') && !quoted) {

                if (c == '\r'

                        && i + 1 < content.length()

                        && content.charAt(i + 1) == '\n') {

                    i++;
                }

                row.add(field.toString());

                field.setLength(0);

                if (!(row.size() == 1

                        && row.get(0).isBlank())) {

                    rows.add(List.copyOf(row));
                }

                row.clear();

            } else {

                field.append(c);
            }
        }

        if (quoted) {

            throw new IOException(

                    "Unterminated CSV quotation"
            );
        }

        if (!row.isEmpty() || field.length() > 0) {

            row.add(field.toString());

            rows.add(List.copyOf(row));
        }

        if (rows.isEmpty()) {

            throw new IOException(

                    "Empty report: " + file
            );
        }

        List<String> header = rows.get(0);

        List<Map<String, String>> result =

                new ArrayList<>();

        for (int i = 1; i < rows.size(); i++) {

            List<String> values = rows.get(i);

            if (values.size() != header.size()) {

                throw new IOException(

                        "CSV column mismatch: " + file
                );
            }

            Map<String, String> record =

                    new LinkedHashMap<>();

            for (int j = 0; j < header.size(); j++) {

                record.put(

                        header.get(j).trim(),

                        values.get(j)
                );
            }

            result.add(

                    Collections.unmodifiableMap(record)
            );
        }

        return List.copyOf(result);
    }

    // ==========================================
    // EXACT EXPORTED ROUTE REPRODUCTION
    // ==========================================

    private static void addPathCoordinates(

            Map<RoutePointKey, GridPoint> result,

            String bit,

            List<List<GridPoint>> paths) {

        for (int path = 0; path < paths.size(); path++) {

            List<GridPoint> points = paths.get(path);

            for (int point = 0;

                    point < points.size();

                    point++) {

                RoutePointKey key = new RoutePointKey(

                        bit,

                        path,

                        point
                );

                if (result.put(key, points.get(point)) != null) {

                    throw new IllegalStateException(

                            "Duplicate runtime routing coordinate"
                    );
                }
            }
        }
    }

    private static Map<RoutePointKey, GridPoint> adaptiveCoordinates(

            AdaptiveRoutingOptimizer.Snapshot snapshot) {

        Map<RoutePointKey, GridPoint> result =

                new HashMap<>();

        for (var entry : snapshot.getRoutes().entrySet()) {

            addPathCoordinates(

                    result,

                    entry.getKey().toString(),

                    entry.getValue().paths()
            );
        }

        return result;
    }

    private static Map<RoutePointKey, GridPoint> negotiatedCoordinates(

            NegotiatedCongestionRouter.Layout layout) {

        Map<RoutePointKey, GridPoint> result =

                new HashMap<>();

        for (var entry : layout.getPlans().entrySet()) {

            addPathCoordinates(

                    result,

                    entry.getKey().toString(),

                    entry.getValue().paths()
            );
        }

        return result;
    }

    private static Map<RoutePointKey, GridPoint> exportedCoordinates(

            Path file) throws IOException {

        Map<RoutePointKey, GridPoint> result =

                new HashMap<>();

        for (var row : readCSV(file)) {

            RoutePointKey key = new RoutePointKey(

                    row.get("Electrical_Net"),

                    Integer.parseInt(row.get("Path_Index")),

                    Integer.parseInt(row.get("Point_Index"))
            );

            GridPoint point = new GridPoint(

                    Integer.parseInt(row.get("X")),

                    Integer.parseInt(row.get("Y")),

                    Integer.parseInt(row.get("Layer"))
            );

            if (result.put(key, point) != null) {

                throw new IOException(

                        "Duplicate exported route coordinate"
                );
            }
        }

        return result;
    }

    // ==========================================
    // ACTUAL ALU REFERENCE REGRESSION TESTS
    // ==========================================

    private static void verifyALUReference(

            DesignRun run) throws IOException {

        String name = "ALU_REFERENCE";

        System.out.println(

                "\n=========================================="
        );

        System.out.println(

                "ACTUAL 46.1224% ALU REFERENCE VERIFICATION"
        );

        System.out.println(

                "=========================================="
        );

        RoutingMetrics baseline =

                findStage(run.stages(), "BASELINE").metrics();

        RoutingMetrics four =

                findStage(run.stages(), "FOUR_LAYER").metrics();

        RoutingMetrics recovery =

                findStage(

                        run.stages(),

                        "RIP_UP_RECOVERY"

                ).metrics();

        RoutingMetrics adaptive =

                run.adaptive().best().getMetrics();

        RoutingMetrics negotiated =

                run.negotiated().best().getMetrics();

        check(

                name,

                "Day 14 two-layer baseline reproduced",

                baseline.connectedSinks() == 80

                    && baseline.fullyRoutedNets() == 25
        );

        check(

                name,

                "Day 14 four-layer baseline reproduced",

                four.connectedSinks() == 98

                    && four.fullyRoutedNets() == 36
        );

        check(

                name,

                "Day 15 recovery reference reproduced",

                recovery.connectedSinks() == 99

                    && recovery.fullyRoutedNets() == 36

                    && recovery.wireLength() == 2549

                    && recovery.viaCount() == 202
        );

        check(

                name,

                "Adaptive 40.4082 percent reference reproduced",

                adaptive.connectedSinks() == 99

                    && format(

                            adaptive.getConnectivityPercentage()

                    ).equals("40.4082")
        );

        check(

                name,

                "Negotiated 113 connected sinks reproduced",

                negotiated.connectedSinks() == 113
        );

        check(

                name,

                "Negotiated 46.1224 percent reference reproduced",

                format(

                        negotiated.getConnectivityPercentage()

                ).equals("46.1224")
        );

        check(

                name,

                "39 completely routed nets reproduced",

                negotiated.fullyRoutedNets() == 39
        );

        check(

                name,

                "132 disconnected sinks reproduced",

                negotiated.failedSinks() == 132
        );

        check(

                name,

                "91 remaining open nets reproduced",

                negotiated.getOpenNetCount() == 91
        );

        check(

                name,

                "2851 wire length reproduced",

                negotiated.wireLength() == 2851
        );

        check(

                name,

                "314 vias reproduced",

                negotiated.viaCount() == 314
        );

        check(

                name,

                "14 net additional connected sinks reproduced",

                negotiated.connectedSinks()

                    - adaptive.connectedSinks() == 14
        );

        check(

                name,

                "Global legalization round 2 reproduced",

                run.negotiated()

                        .selectedStrategy()

                        .equals("GLOBAL_LEGALIZATION_ROUND_2")
        );

        // ======================================
        // VERIFY PREVIOUS CSV EXPORTS
        // ======================================

        Path adaptiveDirectory =

                EDA_DIRECTORY.resolve("adaptive_reports");

        Path negotiatedDirectory =

                EDA_DIRECTORY.resolve("negotiated_reports");

        Map<String, String> summary = readSummary(

                negotiatedDirectory.resolve(

                        "alu_negotiated_summary.txt"
                )
        );

        check(

                name,

                "Previous summary matches rerun connectivity",

                Integer.parseInt(

                        summary.get("Final connected sinks")

                ) == negotiated.connectedSinks()
        );

        check(

                name,

                "Previous summary confirms independent validation",

                "PASSED".equals(

                        summary.get("Independent validation")
                )
        );

        check(

                name,

                "Adaptive exported geometry exactly reproduced",

                adaptiveCoordinates(

                        run.adaptive().best()

                ).equals(

                        exportedCoordinates(

                                adaptiveDirectory.resolve(

                                        "alu_adaptive_final_routes.csv"
                                )
                        )
                )
        );

        check(

                name,

                "Negotiated exported geometry exactly reproduced",

                negotiatedCoordinates(

                        run.negotiated().best()

                ).equals(

                        exportedCoordinates(

                                negotiatedDirectory.resolve(

                                        "alu_negotiated_final_routes.csv"
                                )
                        )
                )
        );

        check(

                name,

                "Protected exported geometry exactly reproduced",

                negotiatedCoordinates(

                        run.negotiated().protectedBest()

                ).equals(

                        exportedCoordinates(

                                negotiatedDirectory.resolve(

                                        "alu_negotiated_protected_routes.csv"
                                )
                        )
                )
        );

        check(

                name,

                "Previous failed sink CSV matches actual final routing",

                readCSV(

                        negotiatedDirectory.resolve(

                                "alu_negotiated_failed_sinks.csv"
                        )

                ).size() == negotiated.failedSinks()
        );

        // ======================================
        // VERIFY THE STEP 7 DASHBOARD PNG
        // ======================================

        Path png = EDA_DIRECTORY.resolve(

                "optimization_visuals"

        ).resolve(

                "alu_optimization_dashboard.png"
        );

        check(

                name,

                "Optimization dashboard PNG exists",

                Files.isRegularFile(png)
        );

        if (Files.isRegularFile(png)) {

            BufferedImage image = ImageIO.read(png.toFile());

            check(

                    name,

                    "Optimization PNG resolution verified",

                    image != null

                        && image.getWidth() == 2400

                        && image.getHeight() == 1800
            );
        }

        System.out.println(

                "ALU REFERENCE CONNECTIVITY: "

                + format(

                        negotiated.getConnectivityPercentage()

                ) + "%"
        );
    }

    // ==========================================
    // PREVIOUS FILE INTEGRITY VERIFICATION
    // ==========================================

    private static String checksum(Path file)

            throws IOException {

        try {

            MessageDigest digest =

                    MessageDigest.getInstance("SHA-256");

            try (InputStream input = Files.newInputStream(file)) {

                byte[] buffer = new byte[8192];

                int count;

                while ((count = input.read(buffer)) != -1) {

                    digest.update(buffer, 0, count);
                }
            }

            return HexFormat.of().formatHex(

                    digest.digest()
            );

        } catch (NoSuchAlgorithmException exception) {

            throw new IOException(exception);
        }
    }

    private static Map<String, String> snapshotPreviousFiles()

            throws IOException {

        Map<String, String> result =

                new LinkedHashMap<>();

        List<Path> files;

        try (var paths = Files.walk(EDA_DIRECTORY)) {

            files = paths

                    .filter(Files::isRegularFile)

                    .filter(path ->

                            !path.startsWith(REPORT_DIRECTORY)
                    )

                    .filter(path -> {

                        String name = path.getFileName()

                                .toString()

                                .toLowerCase(Locale.ROOT);

                        return name.endsWith(".csv")

                                || name.endsWith(".txt")

                                || name.endsWith(".json")

                                || name.endsWith(".png")

                                || name.endsWith(".v");
                    })

                    .sorted()

                    .toList();
        }

        for (Path file : files) {

            result.put(

                    EDA_DIRECTORY.relativize(file).toString(),

                    checksum(file)
            );
        }

        return Collections.unmodifiableMap(result);
    }

    // ==========================================
    // CSV EXPORT UTILITIES
    // ==========================================

    private static String csv(Object... values) {

        StringBuilder result = new StringBuilder();

        for (int i = 0; i < values.length; i++) {

            if (i > 0) {

                result.append(',');
            }

            Object value = values[i];

            if (value instanceof Number

                    || value instanceof Boolean) {

                result.append(value);

            } else {

                result.append('"')

                        .append(

                                String.valueOf(value)

                                        .replace("\"", "\"\"")

                        )

                        .append('"');
            }
        }

        return result.append('\n').toString();
    }

    private static Path export(

            String name,

            String content) throws IOException {

        Path output = REPORT_DIRECTORY.resolve(name);

        Files.writeString(output, content);

        return output;
    }

    // ==========================================
    // FINAL INTEGRATION REPORT
    // ==========================================

    private static String createSummary(

            List<DesignRun> runs,

            int previousFileCount,

            double elapsedMilliseconds) {

        long passed = tests.stream()

                .filter(TestRecord::passed)

                .count();

        StringBuilder report = new StringBuilder();

        report.append("""

                ==========================================

                SILICONROUTE V14 - FINAL OPTIMIZATION REPORT

                DAY 15 - STEP 8

                ==========================================
                """);

        report.append("\nHardware designs evaluated: ")

                .append(runs.size());

        report.append("\nTotal regression tests: ")

                .append(tests.size());

        report.append("\nPassed tests: ")

                .append(passed);

        report.append("\nFailed tests: ")

                .append(tests.size() - passed);

        int sampleCount = runs.stream()

                .mapToInt(run -> run.samples().size())

                .sum();

        report.append("\nMeasured benchmark runs: ")

                .append(sampleCount);

        report.append("\nPrevious files audited: ")

                .append(previousFileCount);

        report.append("\nTotal physical gates: ")

                .append(

                        runs.stream()

                            .mapToInt(

                                    run -> run.reference().gates()
                            )

                            .sum()
                );

        report.append("\nTotal electrical nets: ")

                .append(

                        runs.stream()

                            .mapToInt(

                                    run -> run.reference().nets()
                            )

                            .sum()
                );

        report.append("\nTotal physical pins: ")

                .append(

                        runs.stream()

                            .mapToInt(

                                    run -> run.reference().pins()
                            )

                            .sum()
                );

        report.append("\n\nDESIGN PERFORMANCE SUMMARY\n");

        report.append("------------------------------------------\n");

        for (DesignRun run : runs) {

            report.append("\nModule: ")

                    .append(run.reference().name());

            for (Stage stage : run.stages()) {

                report.append("\n  ")

                        .append(stage.name())

                        .append(": ")

                        .append(

                                format(

                                        stage.metrics()

                                            .getConnectivityPercentage()
                                )
                        )

                        .append("% connectivity");
            }

            report.append("\n  Selected candidate: ")

                    .append(run.selectedStage());

            report.append("\n  Best connected sinks: ")

                    .append(run.bestMetrics().connectedSinks());

            report.append("\n  Remaining disconnected sinks: ")

                    .append(run.bestMetrics().failedSinks());

            report.append("\n  Average benchmark time: ")

                    .append(format(run.statistics().average()))

                    .append(" ms\n");
        }

        report.append("\nALU REFERENCE\n");

        report.append("------------------------------------------\n");

        for (DesignRun run : runs) {

            if (run.reference().name().equals("alu_4bit")) {

                RoutingMetrics metrics =

                        run.negotiated().best().getMetrics();

                report.append("Negotiated ALU connectivity: ")

                        .append(

                                format(

                                        metrics.getConnectivityPercentage()
                                )
                        )

                        .append("%\n");

                report.append("Connected sinks: ")

                        .append(metrics.connectedSinks())

                        .append("/")

                        .append(metrics.getTotalSinks())

                        .append('\n');

                report.append("Fully routed nets: ")

                        .append(metrics.fullyRoutedNets())

                        .append('\n');

                report.append("Remaining open nets: ")

                        .append(metrics.getOpenNetCount())

                        .append('\n');

                report.append("Short circuits: ")

                        .append(

                                run.negotiated()

                                    .validation()

                                    .shortCircuits()
                        )

                        .append('\n');

                report.append("Integrity errors: ")

                        .append(

                                run.negotiated()

                                    .validation()

                                    .integrityErrors()
                        )

                        .append('\n');

                report.append("Routing completion: ")

                        .append(

                                run.negotiated()

                                    .validation()

                                    .isComplete()

                                    ? "COMPLETE"

                                    : "INCOMPLETE"
                        )

                        .append('\n');
            }
        }

        report.append("\nBenchmark method: ")

                .append(

                        "One initial run plus three measured "

                        + "negotiated-routing repetitions per design."
                );

        report.append("\nAdaptive and negotiated optimization: ")

                .append(

                        "Independent branches from the same "

                        + "validated recovery state."
                );

        report.append("\nProtected fallback timing: ")

                .append(

                        "Included in negotiated optimization; "

                        + "not separately measured."
                );

        report.append("\nManufacturing sign-off: NOT PERFORMED");

        report.append("\nTotal execution time: ")

                .append(format(elapsedMilliseconds / 1000.0))

                .append(" seconds\n");

        return report.toString();
    }

    // ==========================================
    // EIGHT FINAL REPORT EXPORTS
    // ==========================================

    private static List<Path> exportReports(

            List<DesignRun> runs,

            Map<String, String> previousFiles,

            Map<String, String> finalFiles,

            double elapsedMilliseconds) throws IOException {

        Files.createDirectories(REPORT_DIRECTORY);

        List<Path> exported = new ArrayList<>();

        // REPORT 1: FINAL SUMMARY

        exported.add(

                export(

                        "v14_final_optimization_summary.txt",

                        createSummary(

                                runs,

                                previousFiles.size(),

                                elapsedMilliseconds
                        )
                )
        );

        // REPORT 2: DESIGN COMPARISON

        StringBuilder designs = new StringBuilder(

                "Module,Gates,Nets,Pins,Total_Sinks,"

                + "Baseline_Connected,Four_Layer_Connected,"

                + "Recovered_Connected,Adaptive_Connected,"

                + "Negotiated_Connected,Protected_Connected,"

                + "Selected_Stage,Best_Connected,"

                + "Best_Connectivity,Best_Complete_Nets,"

                + "Remaining_Sinks,Import_ms,Analysis_ms,"

                + "Priority_ms,Total_ms\n"
        );

        for (DesignRun run : runs) {

            designs.append(csv(

                    run.reference().name(),

                    run.reference().gates(),

                    run.reference().nets(),

                    run.reference().pins(),

                    run.reference().sinks(),

                    findStage(

                            run.stages(),

                            "BASELINE"

                    ).metrics().connectedSinks(),

                    findStage(

                            run.stages(),

                            "FOUR_LAYER"

                    ).metrics().connectedSinks(),

                    findStage(

                            run.stages(),

                            "RIP_UP_RECOVERY"

                    ).metrics().connectedSinks(),

                    run.adaptive().best().getMetrics()

                            .connectedSinks(),

                    run.negotiated().best().getMetrics()

                            .connectedSinks(),

                    run.negotiated().protectedBest()

                            .getMetrics().connectedSinks(),

                    run.selectedStage(),

                    run.bestMetrics().connectedSinks(),

                    run.bestMetrics().getConnectivityPercentage(),

                    run.bestMetrics().fullyRoutedNets(),

                    run.bestMetrics().failedSinks(),

                    run.importMilliseconds(),

                    run.analysisMilliseconds(),

                    run.priorityMilliseconds(),

                    run.totalMilliseconds()
            ));
        }

        exported.add(

                export(

                        "v14_design_comparison.csv",

                        designs.toString()
                )
        );

        // REPORT 3: PIPELINE STAGES

        StringBuilder stages = new StringBuilder(

                "Module,Stage,Layers,Connected_Sinks,"

                + "Disconnected_Sinks,Connectivity_Percent,"

                + "Complete_Nets,Open_Nets,Wire_Length,"

                + "Vias,Integrity_Valid,Elapsed_ms\n"
        );

        for (DesignRun run : runs) {

            for (Stage stage : run.stages()) {

                RoutingMetrics m = stage.metrics();

                stages.append(csv(

                        run.reference().name(),

                        stage.name(),

                        stage.layers(),

                        m.connectedSinks(),

                        m.failedSinks(),

                        m.getConnectivityPercentage(),

                        m.fullyRoutedNets(),

                        m.getOpenNetCount(),

                        m.wireLength(),

                        m.viaCount(),

                        stage.integrityValid(),

                        stage.name().equals("PROTECTED_FALLBACK")

                                ? "INCLUDED_IN_NEGOTIATED"

                                : format(stage.elapsedMilliseconds())
                ));
            }
        }

        exported.add(

                export(

                        "v14_pipeline_stages.csv",

                        stages.toString()
                )
        );

        // REPORT 4: INDIVIDUAL PERFORMANCE SAMPLES

        StringBuilder samples = new StringBuilder(

                "Module,Repetition,Elapsed_ms,Connected_Sinks,"

                + "Complete_Nets,Wire_Length,Vias,Expanded_Nodes,"

                + "Integrity_Valid,Deterministic\n"
        );

        for (DesignRun run : runs) {

            for (BenchmarkSample sample : run.samples()) {

                samples.append(csv(

                        run.reference().name(),

                        sample.repetition(),

                        sample.milliseconds(),

                        sample.connectedSinks(),

                        sample.completeNets(),

                        sample.wireLength(),

                        sample.vias(),

                        sample.expandedNodes(),

                        sample.integrityValid(),

                        sample.deterministic()
                ));
            }
        }

        exported.add(

                export(

                        "v14_benchmark_samples.csv",

                        samples.toString()
                )
        );

        // REPORT 5: PERFORMANCE STATISTICS

        StringBuilder statistics = new StringBuilder(

                "Module,Repetitions,Minimum_ms,Maximum_ms,"

                + "Average_ms,Median_ms,Population_Std_Dev_ms\n"
        );

        for (DesignRun run : runs) {

            BenchmarkStatistics s = run.statistics();

            statistics.append(csv(

                    run.reference().name(),

                    run.samples().size(),

                    s.minimum(),

                    s.maximum(),

                    s.average(),

                    s.median(),

                    s.standardDeviation()
            ));
        }

        exported.add(

                export(

                        "v14_benchmark_statistics.csv",

                        statistics.toString()
                )
        );

        // REPORT 6: CONVERGENCE ACROSS DESIGNS

        StringBuilder convergence = new StringBuilder(

                "Module,Round,Ordering,Soft_Connected,"

                + "Overused_Nodes,Excess_Demand,"

                + "Global_Connected,Protected_Connected,"

                + "Best_Connected,Best_Complete_Nets,"

                + "Global_Valid,Protected_Valid,Elapsed_ms\n"
        );

        for (DesignRun run : runs) {

            for (var round : run.negotiated().rounds()) {

                convergence.append(csv(

                        run.reference().name(),

                        round.round(),

                        round.ordering(),

                        round.softConnected(),

                        round.overusedNodes(),

                        round.excessDemand(),

                        round.globalConnected(),

                        round.protectedConnected(),

                        round.bestConnected(),

                        round.bestCompleteNets(),

                        round.globalValid(),

                        round.protectedValid(),

                        round.elapsedMilliseconds()
                ));
            }
        }

        exported.add(

                export(

                        "v14_optimization_convergence.csv",

                        convergence.toString()
                )
        );

        // REPORT 7: ALL REGRESSION TEST RESULTS

        StringBuilder regression = new StringBuilder(

                "Test_Number,Design,Test,Result,Detail\n"
        );

        int index = 1;

        for (TestRecord test : tests) {

            regression.append(csv(

                    index++,

                    test.design(),

                    test.test(),

                    test.passed() ? "PASSED" : "FAILED",

                    test.detail()
            ));
        }

        exported.add(

                export(

                        "v14_regression_tests.csv",

                        regression.toString()
                )
        );

        // REPORT 8: PREVIOUS FILE INTEGRITY

        StringBuilder integrity = new StringBuilder(

                "File,Initial_SHA256,Final_SHA256,Unchanged\n"
        );

        for (var entry : previousFiles.entrySet()) {

            String after = finalFiles.getOrDefault(

                    entry.getKey(),

                    "MISSING"
            );

            integrity.append(csv(

                    entry.getKey(),

                    entry.getValue(),

                    after,

                    entry.getValue().equals(after)
            ));
        }

        exported.add(

                export(

                        "v14_previous_file_integrity.csv",

                        integrity.toString()
                )
        );

        return List.copyOf(exported);
    }

    // ==========================================
    // FINAL MAIN PROGRAM
    // ==========================================

    public static void main(String[] args)

            throws IOException {

        tests.clear();

        long totalStart = System.nanoTime();

        System.out.println(

                "=========================================="
        );

        System.out.println(

                "SILICONROUTE V14 - OPTIMIZATION INTEGRATION TEST"
        );

        System.out.println(

                "DAY 15 - STEP 8"
        );

        System.out.println(

                "=========================================="
        );

        System.out.println(

                "\nPHASE 1: PREVIOUS FILE PROTECTION"
        );

        Map<String, String> previousFiles =

                snapshotPreviousFiles();

        System.out.println(

                "Previous hardware and report files captured: "

                + previousFiles.size()
        );

        check(

                "SYSTEM",

                "Previous artifact inventory captured",

                !previousFiles.isEmpty()
        );

        // ======================================
        // PHASE 2: ALL FIVE REAL DESIGNS
        // ======================================

        List<DesignRun> runs = new ArrayList<>();

        for (DesignReference reference : DESIGNS) {

            try {

                DesignRun run = runDesign(reference);

                runs.add(run);

            } catch (Exception | AssertionError exception) {

                check(

                        reference.name(),

                        "Complete optimization integration",

                        false,

                        exception.getClass().getSimpleName()

                                + ": "

                                + exception.getMessage()
                );

                exception.printStackTrace();
            }
        }

        check(

                "SYSTEM",

                "All five real designs evaluated",

                runs.size() == DESIGNS.size()
        );

        // ======================================
        // PHASE 3: ALU REFERENCE REGRESSION
        // ======================================

        DesignRun alu = null;

        for (DesignRun run : runs) {

            if (run.reference().name().equals("alu_4bit")) {

                alu = run;

                break;
            }
        }

        if (alu != null) {

            try {

                verifyALUReference(alu);

            } catch (Exception exception) {

                check(

                        "ALU_REFERENCE",

                        "Previous report reference verification",

                        false,

                        exception.getMessage()
                );
            }

        } else {

            check(

                    "ALU_REFERENCE",

                    "ALU evaluated successfully",

                    false
            );
        }

        // ======================================
        // PHASE 4: COMBINED HARDWARE ACCOUNTING
        // ======================================

        System.out.println(

                "\nPHASE 4: COMBINED HARDWARE ACCOUNTING"
        );

        int gates = 0;

        int nets = 0;

        int pins = 0;

        int sinks = 0;

        int samples = 0;

        for (DesignRun run : runs) {

            gates += run.reference().gates();

            nets += run.reference().nets();

            pins += run.reference().pins();

            sinks += run.bestMetrics().getTotalSinks();

            samples += run.samples().size();
        }

        check(

                "SYSTEM",

                "147 combined physical gates verified",

                gates == 147
        );

        check(

                "SYSTEM",

                "174 combined electrical nets verified",

                nets == 174
        );

        check(

                "SYSTEM",

                "485 combined physical pins verified",

                pins == 485
        );

        check(

                "SYSTEM",

                "311 combined sink endpoints verified",

                sinks == 311
        );

        check(

                "SYSTEM",

                "15 measured performance benchmarks completed",

                samples == 15
        );

        check(

                "SYSTEM",

                "Every benchmark independently valid",

                runs.size() == 5

                    && runs.stream()

                        .flatMap(run -> run.samples().stream())

                        .allMatch(BenchmarkSample::integrityValid)
        );

        check(

                "SYSTEM",

                "Every benchmark route deterministic",

                runs.size() == 5

                    && runs.stream()

                        .flatMap(run -> run.samples().stream())

                        .allMatch(BenchmarkSample::deterministic)
        );

        // ======================================
        // PHASE 5: PREVIOUS FILE REGRESSION
        // ======================================

        System.out.println(

                "\nPHASE 5: PREVIOUS FILE INTEGRITY"
        );

        Map<String, String> finalFiles = snapshotPreviousFiles();

        check(

                "SYSTEM",

                "Existing hardware and reports unchanged",

                previousFiles.equals(finalFiles)
        );

        // ======================================
        // PHASE 6: FINAL EXPORT
        // ======================================

        System.out.println(

                "\nPHASE 6: FINAL V14 REPORT EXPORT"
        );

        List<Path> reports = exportReports(

                runs,

                previousFiles,

                finalFiles,

                elapsed(totalStart)
        );

        check(

                "SYSTEM",

                "Eight final reports exported",

                reports.size() == 8
        );

        boolean filesValid = true;

        for (Path file : reports) {

            if (!Files.isRegularFile(file)

                    || Files.size(file) == 0) {

                filesValid = false;
            }

            System.out.println(

                    "EXPORTED: " + file.getFileName()
            );
        }

        check(

                "SYSTEM",

                "All final report files contain data",

                filesValid
        );

        // Rewrite only the new integration reports so
        // the export verification tests are included.

        exportReports(

                runs,

                previousFiles,

                finalFiles,

                elapsed(totalStart)
        );

        // ======================================
        // FINAL VERIFICATION REPORT
        // ======================================

        long passed = tests.stream()

                .filter(TestRecord::passed)

                .count();

        long failed = tests.size() - passed;

        System.out.println(

                createSummary(

                        runs,

                        previousFiles.size(),

                        elapsed(totalStart)
                )
        );

        System.out.println(

                "=========================================="
        );

        System.out.println(

                "SILICONROUTE V14 - FINAL TEST RESULTS"
        );

        System.out.println(

                "=========================================="
        );

        System.out.println(

                "TOTAL TESTS: " + tests.size()
        );

        System.out.println(

                "PASSED TESTS: " + passed
        );

        System.out.println(

                "FAILED TESTS: " + failed
        );

        System.out.println(

                "HARDWARE DESIGNS EVALUATED: " + runs.size()
        );

        System.out.println(

                "TOTAL PHYSICAL GATES: " + gates
        );

        System.out.println(

                "TOTAL ELECTRICAL NETS: " + nets
        );

        System.out.println(

                "TOTAL PHYSICAL PINS: " + pins
        );

        System.out.println(

                "TOTAL SINK ENDPOINTS: " + sinks
        );

        System.out.println(

                "MEASURED BENCHMARK RUNS: " + samples
        );

        System.out.println(

                "FINAL REPORT DIRECTORY: " + REPORT_DIRECTORY
        );

        System.out.println(

                "TOTAL EXECUTION TIME: "

                + format(elapsed(totalStart) / 1000.0)

                + " seconds"
        );

        System.out.println(

                "MANUFACTURING SIGN-OFF: NOT PERFORMED"
        );

        if (failed == 0) {

            System.out.println(

                    "=========================================="
            );

            System.out.println(

                    "ALL " + passed

                    + " OPTIMIZATION INTEGRATION TESTS PASSED!"
            );

            System.out.println(

                    "ALL 5 REAL HARDWARE DESIGNS VERIFIED!"
            );

            System.out.println(

                    "15 MEASURED BENCHMARKS COMPLETED!"
            );

            System.out.println(

                    "ACTUAL 46.1224% ALU RESULT REPRODUCED!"
            );

            System.out.println(

                    "PREVIOUS HARDWARE AND REPORT FILES PRESERVED!"
            );

            System.out.println(

                    "SILICONROUTE V14 COMPLETED SUCCESSFULLY!"
            );

            System.out.println(

                    "DAY 15 - ALL 8 STEPS COMPLETE!"
            );

            System.out.println(

                    "NEXT: DAY 16 - PLACEMENT OPTIMIZATION"
            );

            System.out.println(

                    "=========================================="
            );

        } else {

            System.out.println(

                    "INTEGRATION REGRESSION FAILURES DETECTED"
            );

            System.out.println(

                    "Inspect v14_regression_tests.csv"
            );

            throw new AssertionError(

                    failed + " optimization tests failed"
            );
        }
    }
}