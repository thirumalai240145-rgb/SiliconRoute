package com.siliconroute.realrouting;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.charset.StandardCharsets;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import com.siliconroute.eda.YosysDesign;
import com.siliconroute.eda.YosysNetlistImporter;
import com.siliconroute.eda.YosysCell.BitRef;

import com.siliconroute.floorplan.FloorplanConfig;

import com.siliconroute.realrouting.RoutingPin.GridPoint;
import com.siliconroute.realrouting.PhysicalNetlistBuilder.PhysicalNetlist;
import com.siliconroute.realrouting.MultiLayerRouter.DesignRoutingResult;
import com.siliconroute.realrouting.MultiLayerRouter.NetRouteResult;
import com.siliconroute.realrouting.MultiLayerRouter.RouterOptions;
import com.siliconroute.realrouting.RoutingValidator.ValidationReport;
import com.siliconroute.realrouting.RoutingValidator.ViolationType;

public final class RoutingTest {

    public static final String VERSION = "V13";

    private static final String[] MODULES = {
            "simple_and",
            "half_adder",
            "full_adder",
            "ripple_carry_adder",
            "alu_4bit"
    };

    private static final int[] EXPECTED_GATES = {
            1, 2, 5, 20, 119
    };

    private static final int[] EXPECTED_NETS = {
            3, 4, 8, 29, 130
    };

    private static final int[] EXPECTED_PINS = {
            6, 10, 20, 74, 375
    };

    private static final Path EDA_DIRECTORY = Path.of(
            System.getProperty("user.home"),
            "Documents",
            "SiliconRoute_EDA"
    );

    private static final Path REPORT_DIRECTORY =
            EDA_DIRECTORY.resolve("benchmark_reports");

    private static int passedTests;
    private static int failedTests;

    private RoutingTest() {
    }

    // =========================================
    // BENCHMARK SCENARIO
    // =========================================

    public record BenchmarkScenario(
            String name,
            int layerCount,
            double expansionFactor,
            int routingPasses,
            int searchLimit,
            int wireCost,
            int viaCost,
            int nonPreferredCost,
            int bendCost,
            int congestionCost
    ) {

        public BenchmarkScenario {

            if (name == null || name.isBlank()) {
                throw new IllegalArgumentException(
                        "Scenario name required"
                );
            }

            if (layerCount < 1
                    || layerCount > RoutingConfig.MAX_SUPPORTED_LAYERS) {

                throw new IllegalArgumentException(
                        "Invalid layer count"
                );
            }

            if (!Double.isFinite(expansionFactor)
                    || expansionFactor < 1.0) {

                throw new IllegalArgumentException(
                        "Invalid expansion factor"
                );
            }

            if (routingPasses < 1 || searchLimit < 1) {
                throw new IllegalArgumentException(
                        "Invalid search limits"
                );
            }

            if (wireCost < 1
                    || viaCost < 1
                    || nonPreferredCost < 0
                    || bendCost < 0
                    || congestionCost < 0) {

                throw new IllegalArgumentException(
                        "Invalid routing costs"
                );
            }
        }

        public RouterOptions createRouterOptions() {

            return new RouterOptions(
                    searchLimit,
                    routingPasses,
                    wireCost,
                    viaCost,
                    nonPreferredCost,
                    bendCost,
                    congestionCost
            );
        }

        public RoutingConfig createConfig(
                FloorplanConfig reference) {

            int width = (int) Math.ceil(
                    reference.getDieWidth()
                            * expansionFactor
            );

            int height = (int) Math.ceil(
                    reference.getDieHeight()
                            * expansionFactor
            );

            FloorplanConfig floorplan =
                    reference.withDieDimensions(
                            width,
                            height
                    );

            return RoutingConfig.createDefault(floorplan)
                    .withLayerCount(layerCount)
                    .withSearchLimits(
                            searchLimit,
                            routingPasses
                    )
                    .withCosts(
                            wireCost,
                            viaCost,
                            nonPreferredCost,
                            congestionCost,
                            bendCost
                    );
        }
    }

    // =========================================
    // BENCHMARK RESULT
    // =========================================

    public record BenchmarkRun(
            BenchmarkScenario scenario,
            DesignRoutingResult routing,
            ValidationReport validation,
            double elapsedMilliseconds
    ) {

        public String getModuleName() {
            return routing.getModuleName();
        }

        public int getWidth() {
            return routing.getNetlist()
                    .getConfig().getGridWidth();
        }

        public int getHeight() {
            return routing.getNetlist()
                    .getConfig().getGridHeight();
        }

        public long getDieArea() {
            return (long) getWidth() * getHeight();
        }

        public int getLayerCount() {
            return routing.getNetlist()
                    .getConfig().getLayerCount();
        }

        public int getRoutedNets() {
            return validation.getFullyConnectedNetCount();
        }

        public int getRoutableNets() {
            return validation.getRoutableNetCount();
        }

        public int getOpenNets() {
            return validation.getOpenNetCount();
        }

        public int getShortCircuits() {
            return validation.getShortCircuitCount();
        }

        public double getSinkConnectivity() {
            return validation.getConnectivityPercentage();
        }

        public double getNetSuccessRate() {

            return getRoutableNets() == 0
                    ? 0.0
                    : getRoutedNets() * 100.0
                            / getRoutableNets();
        }

        public long getWireLength() {
            return routing.getTotalWireLength();
        }

        public int getViaCount() {
            return routing.getGrid().getViaCount();
        }

        public int getIntegrityErrorCount() {

            return (int) validation.getErrors()
                    .stream()
                    .filter(issue ->
                            issue.type() != ViolationType.OPEN_NET)
                    .count();
        }

        public boolean isIntegrityClean() {

            return getIntegrityErrorCount() == 0
                    && getShortCircuits() == 0
                    && routing.getGrid().isValid();
        }

        public boolean isFullyConnected() {
            return validation.isFullyConnected();
        }

        public double getWirePerConnectedSink() {

            int connected =
                    validation.getConnectedSinkCount();

            return connected == 0
                    ? 0.0
                    : getWireLength() * 1.0 / connected;
        }
    }

    // =========================================
    // FAILURE CLASSIFICATION
    // =========================================

    public enum FailureCause {

        DRIVER_ACCESS_BLOCKED,

        SINK_ACCESS_BLOCKED,

        STATIC_TOPOLOGY_DISCONNECTED,

        OCCUPANCY_CONFLICT,

        SEARCH_OR_ROUTING_ORDER_LIMIT
    }

    public record FailedSinkAnalysis(
            String netName,
            String sinkName,
            GridPoint driverLocation,
            GridPoint sinkLocation,
            FailureCause cause,
            int staticDriverNeighbors,
            int staticSinkNeighbors,
            int dynamicDriverNeighbors,
            int dynamicSinkNeighbors
    ) {
    }

    // =========================================
    // TEST UTILITIES
    // =========================================

    private static void require(
            boolean condition,
            String message) {

        if (!condition) {
            throw new AssertionError(message);
        }
    }

    private static void runTest(
            String name,
            Runnable action) {

        int number = passedTests + failedTests + 1;

        try {

            action.run();

            passedTests++;

            System.out.printf(
                    "TEST %02d PASSED | %s%n",
                    number,
                    name
            );

        } catch (Exception | AssertionError exception) {

            failedTests++;

            System.out.printf(
                    "TEST %02d FAILED | %s%n",
                    number,
                    name
            );

            System.out.println(
                    "Reason: " + exception.getMessage()
            );
        }
    }

    // =========================================
    // LOAD HARDWARE
    // =========================================

    private static YosysDesign loadDesign(
            String module) throws IOException {

        Path path = EDA_DIRECTORY.resolve(
                module + ".json"
        );

        if (!Files.isRegularFile(path)) {

            throw new IOException(
                    "Missing hardware JSON: " + path
            );
        }

        return new YosysNetlistImporter()
                .importNetlist(path);
    }

    // =========================================
    // BASELINE BENCHMARK
    // =========================================

    private static BenchmarkScenario baselineScenario() {

        return new BenchmarkScenario(
                "BASELINE",
                2,
                1.0,
                3,
                250000,
                1,
                8,
                3,
                2,
                5
        );
    }

    private static BenchmarkRun runBaseline(
            YosysDesign design) {

        long start = System.nanoTime();

        MultiLayerRouter router =
                new MultiLayerRouter();

        DesignRoutingResult result =
                router.route(design);

        ValidationReport validation =
                RoutingValidator.validate(result);

        double elapsed =
                (System.nanoTime() - start)
                        / 1_000_000.0;

        return new BenchmarkRun(
                baselineScenario(),
                result,
                validation,
                elapsed
        );
    }

    // =========================================
    // ADVANCED BENCHMARK SCENARIOS
    // =========================================

    public static List<BenchmarkScenario>
            createAdvancedScenarios() {

        return List.of(

                new BenchmarkScenario(
                        "THREE_METAL_LAYERS",
                        3, 1.0,
                        4, 250000,
                        1, 8, 3, 2, 5
                ),

                new BenchmarkScenario(
                        "FOUR_METAL_LAYERS",
                        4, 1.0,
                        4, 250000,
                        1, 8, 3, 2, 5
                ),

                new BenchmarkScenario(
                        "EXPANDED_DIE_25_PERCENT",
                        2, 1.25,
                        4, 250000,
                        1, 8, 3, 2, 5
                ),

                new BenchmarkScenario(
                        "EXPANDED_DIE_50_PERCENT",
                        2, 1.50,
                        4, 250000,
                        1, 8, 3, 2, 5
                ),

                new BenchmarkScenario(
                        "LOW_VIA_COST",
                        2, 1.0,
                        5, 250000,
                        1, 3, 1, 1, 2
                ),

                new BenchmarkScenario(
                        "BALANCED_ADVANCED",
                        4, 1.25,
                        5, 250000,
                        1, 4, 1, 1, 2
                )
        );
    }

    // =========================================
    // EXECUTE CUSTOM SCENARIO
    // =========================================

    private static BenchmarkRun runScenario(
            YosysDesign design,
            FloorplanConfig reference,
            BenchmarkScenario scenario) {

        long start = System.nanoTime();

        RoutingConfig config =
                scenario.createConfig(reference);

        PhysicalNetlist physicalNetlist =
                PhysicalNetlistBuilder.build(
                        design,
                        config
                );

        require(
                physicalNetlist.isReadyForRouting(),
                "Physical netlist is not ready"
        );

        MultiLayerRouter router =
                new MultiLayerRouter(
                        scenario.createRouterOptions()
                );

        DesignRoutingResult result =
                router.route(physicalNetlist);

        ValidationReport validation =
                RoutingValidator.validate(result);

        double elapsed =
                (System.nanoTime() - start)
                        / 1_000_000.0;

        return new BenchmarkRun(
                scenario,
                result,
                validation,
                elapsed
        );
    }

    // =========================================
    // BENCHMARK RANKING
    // =========================================

    public static Comparator<BenchmarkRun>
            createRankingComparator() {

        return Comparator

                .comparing(
                        BenchmarkRun::isIntegrityClean
                ).reversed()

                .thenComparing(
                        Comparator.comparingInt(
                                BenchmarkRun::getRoutedNets
                        ).reversed()
                )

                .thenComparing(
                        Comparator.comparingDouble(
                                BenchmarkRun::getSinkConnectivity
                        ).reversed()
                )

                .thenComparingInt(
                        BenchmarkRun::getOpenNets
                )

                .thenComparingDouble(
                        BenchmarkRun::getWirePerConnectedSink
                )

                .thenComparingInt(
                        BenchmarkRun::getViaCount
                )

                .thenComparingLong(
                        BenchmarkRun::getDieArea
                )

                .thenComparingInt(
                        BenchmarkRun::getLayerCount
                )

                .thenComparing(
                        run -> run.scenario().name()
                );
    }

    public static BenchmarkRun selectBest(
            List<BenchmarkRun> runs) {

        if (runs.isEmpty()) {

            throw new IllegalArgumentException(
                    "No benchmark results"
            );
        }

        return runs.stream()
                .min(createRankingComparator())
                .orElseThrow();
    }

    // =========================================
    // LEGAL NEIGHBOR CHECKING
    // =========================================

    private static List<GridPoint> legalNeighbors(
            RoutingGrid grid,
            GridPoint point,
            BitRef bit) {

        List<GridPoint> result =
                new ArrayList<>();

        RoutingConfig config = grid.getConfig();

        for (GridPoint neighbor
                : grid.getTraversableNeighbors(
                        point,
                        bit
                )) {

            if (RoutingValidator.isLegalStep(
                    point,
                    neighbor,
                    config
            )) {

                result.add(neighbor);
            }
        }

        return result;
    }

    // =========================================
    // INDEPENDENT REACHABILITY SEARCH
    // =========================================

    private static Set<GridPoint> reachable(
            RoutingGrid grid,
            GridPoint start,
            BitRef bit) {

        Set<GridPoint> visited =
                new HashSet<>();

        if (!grid.canTraverse(start, bit)) {
            return visited;
        }

        ArrayDeque<GridPoint> queue =
                new ArrayDeque<>();

        queue.add(start);

        visited.add(start);

        while (!queue.isEmpty()) {

            GridPoint current =
                    queue.removeFirst();

            for (GridPoint neighbor
                    : legalNeighbors(
                            grid,
                            current,
                            bit
                    )) {

                if (visited.add(neighbor)) {

                    queue.addLast(neighbor);
                }
            }
        }

        return visited;
    }

    // =========================================
    // ROUTING FAILURE ANALYSIS
    // =========================================

    public static List<FailedSinkAnalysis>
            analyzeFailedSinks(
                    DesignRoutingResult routing) {

        List<FailedSinkAnalysis> failures =
                new ArrayList<>();

        RoutingGrid occupiedGrid =
                routing.getGrid();

        RoutingGrid emptyGrid =
                RoutingGrid.fromPhysicalNetlist(
                        routing.getNetlist()
                );

        for (NetRouteResult result
                : routing.getResults()) {

            RoutingNet net = result.net();

            if (!net.isRoutable()
                    || result.getFailedSinkCount() == 0) {

                continue;
            }

            RoutingPin driver =
                    net.getPrimaryDriver()
                            .orElseThrow();

            GridPoint driverPoint =
                    driver.getLocation();

            BitRef bit = net.getBit();

            Set<GridPoint> staticReachability =
                    reachable(
                            emptyGrid,
                            driverPoint,
                            bit
                    );

            Set<GridPoint> dynamicReachability =
                    reachable(
                            occupiedGrid,
                            driverPoint,
                            bit
                    );

            int staticDriverNeighbors =
                    legalNeighbors(
                            emptyGrid,
                            driverPoint,
                            bit
                    ).size();

            int dynamicDriverNeighbors =
                    legalNeighbors(
                            occupiedGrid,
                            driverPoint,
                            bit
                    ).size();

            for (RoutingPin sink
                    : result.failedSinks()) {

                GridPoint sinkPoint =
                        sink.getLocation();

                int staticSinkNeighbors =
                        legalNeighbors(
                                emptyGrid,
                                sinkPoint,
                                bit
                        ).size();

                int dynamicSinkNeighbors =
                        legalNeighbors(
                                occupiedGrid,
                                sinkPoint,
                                bit
                        ).size();

                FailureCause cause;

                if (staticDriverNeighbors == 0) {

                    cause =
                            FailureCause.DRIVER_ACCESS_BLOCKED;

                } else if (staticSinkNeighbors == 0) {

                    cause =
                            FailureCause.SINK_ACCESS_BLOCKED;

                } else if (!staticReachability.contains(
                        sinkPoint)) {

                    cause =
                            FailureCause.STATIC_TOPOLOGY_DISCONNECTED;

                } else if (!dynamicReachability.contains(
                        sinkPoint)) {

                    cause =
                            FailureCause.OCCUPANCY_CONFLICT;

                } else {

                    cause =
                            FailureCause.SEARCH_OR_ROUTING_ORDER_LIMIT;
                }

                failures.add(
                        new FailedSinkAnalysis(
                                net.getName(),
                                sink.getDisplayName(),
                                driverPoint,
                                sinkPoint,
                                cause,
                                staticDriverNeighbors,
                                staticSinkNeighbors,
                                dynamicDriverNeighbors,
                                dynamicSinkNeighbors
                        )
                );
            }
        }

        return List.copyOf(failures);
    }

    // =========================================
    // FAILURE DISTRIBUTION
    // =========================================

    public static Map<FailureCause, Integer>
            calculateFailureDistribution(
                    List<FailedSinkAnalysis> failures) {

        Map<FailureCause, Integer> distribution =
                new LinkedHashMap<>();

        for (FailureCause cause
                : FailureCause.values()) {

            distribution.put(cause, 0);
        }

        for (FailedSinkAnalysis failure : failures) {

            distribution.merge(
                    failure.cause(),
                    1,
                    Integer::sum
            );
        }

        return distribution;
    }

    private static void displayFailureAnalysis(
            String title,
            List<FailedSinkAnalysis> failures) {

        System.out.println();

        System.out.println(
                "=========================================="
        );

        System.out.println(title);

        System.out.println(
                "=========================================="
        );

        for (var entry
                : calculateFailureDistribution(
                        failures
                ).entrySet()) {

            System.out.printf(
                    "%-38s : %d%n",
                    entry.getKey(),
                    entry.getValue()
            );
        }

        System.out.println(
                "Total failed sinks: "
                        + failures.size()
        );

        System.out.println();

        System.out.println(
                "Failure categories are diagnostic indicators."
        );

        System.out.println(
                "Final-grid occupancy is not a complete search history."
        );
    }

    // =========================================
    // HARDWARE SUMMARY
    // =========================================

    private static void displayBaselineSummary(
            List<BenchmarkRun> runs) {

        System.out.println();

        System.out.println(
                "=========================================================================="
        );

        System.out.println(
                "BASELINE HARDWARE PERFORMANCE"
        );

        System.out.println(
                "=========================================================================="
        );

        System.out.printf(
                "%-21s %6s %6s %6s %8s %8s %7s%n",
                "Hardware",
                "Nets",
                "Routed",
                "Open",
                "Sink %",
                "Wire",
                "Vias"
        );

        for (BenchmarkRun run : runs) {

            System.out.printf(
                    Locale.US,
                    "%-21s %6d %6d %6d %7.2f%% %8d %7d%n",
                    run.getModuleName(),
                    run.routing().getTotalNetCount(),
                    run.getRoutedNets(),
                    run.getOpenNets(),
                    run.getSinkConnectivity(),
                    run.getWireLength(),
                    run.getViaCount()
            );
        }

        System.out.println();

        System.out.println(
                "Combined hardware designs: "
                        + runs.size()
        );

        System.out.println(
                "Combined gates: "
                        + runs.stream()
                        .mapToInt(run ->
                                run.routing()
                                        .getNetlist()
                                        .getGateCount())
                        .sum()
        );

        System.out.println(
                "Combined electrical nets: "
                        + runs.stream()
                        .mapToInt(run ->
                                run.routing()
                                        .getTotalNetCount())
                        .sum()
        );

        System.out.println(
                "Combined physical pins: "
                        + runs.stream()
                        .mapToInt(run ->
                                run.routing()
                                        .getNetlist()
                                        .getPinCount())
                        .sum()
        );
    }

    // =========================================
    // ALGORITHM BATTLE TABLE
    // =========================================

    private static void displayBenchmarkTable(
            List<BenchmarkRun> runs) {

        List<BenchmarkRun> ranked =
                new ArrayList<>(runs);

        ranked.sort(createRankingComparator());

        System.out.println();

        System.out.println(
                "================================================================================================================"
        );

        System.out.println(
                "ALU ROUTING OPTIMIZATION BATTLE"
        );

        System.out.println(
                "================================================================================================================"
        );

        System.out.printf(
                "%-4s %-29s %-10s %6s %7s %7s %9s %7s %7s %10s%n",
                "Rank",
                "Scenario",
                "Die",
                "Layers",
                "Routed",
                "Open",
                "Sink %",
                "Wire",
                "Vias",
                "Time ms"
        );

        int rank = 1;

        for (BenchmarkRun run : ranked) {

            System.out.printf(
                    Locale.US,
                    "%-4d %-29s %-10s %6d %7d %7d %8.2f%% %7d %7d %10.2f%n",
                    rank++,
                    run.scenario().name(),
                    run.getWidth() + "x" + run.getHeight(),
                    run.getLayerCount(),
                    run.getRoutedNets(),
                    run.getOpenNets(),
                    run.getSinkConnectivity(),
                    run.getWireLength(),
                    run.getViaCount(),
                    run.elapsedMilliseconds()
            );
        }
    }

    // =========================================
    // IMPROVEMENT METRICS
    // =========================================

    public static double calculateOpenNetReduction(
            BenchmarkRun baseline,
            BenchmarkRun candidate) {

        if (baseline.getOpenNets() == 0) {
            return 0.0;
        }

        return (
                baseline.getOpenNets()
                        - candidate.getOpenNets()
        ) * 100.0 / baseline.getOpenNets();
    }

    public static double calculateConnectivityGain(
            BenchmarkRun baseline,
            BenchmarkRun candidate) {

        return candidate.getSinkConnectivity()
                - baseline.getSinkConnectivity();
    }

    public static double calculateAreaIncrease(
            BenchmarkRun baseline,
            BenchmarkRun candidate) {

        return (
                candidate.getDieArea()
                        - baseline.getDieArea()
        ) * 100.0 / baseline.getDieArea();
    }

    private static String createComparisonReport(
            BenchmarkRun baseline,
            BenchmarkRun best) {

        StringBuilder output =
                new StringBuilder();

        output.append(
                "SILICONROUTE V13 - ALU OPTIMIZATION REPORT\n"
        );

        output.append(
                "==========================================\n\n"
        );

        output.append("Baseline: ")
                .append(baseline.scenario().name())
                .append("\n");

        output.append("Best scenario: ")
                .append(best.scenario().name())
                .append("\n\n");

        output.append(String.format(
                Locale.US,
                "%-24s %14s %14s%n",
                "Metric",
                "Baseline",
                "Best"
        ));

        output.append(String.format(
                Locale.US,
                "%-24s %14s %14s%n",
                "Die dimensions",
                baseline.getWidth()
                        + "x" + baseline.getHeight(),
                best.getWidth()
                        + "x" + best.getHeight()
        ));

        output.append(String.format(
                Locale.US,
                "%-24s %14d %14d%n",
                "Metal layers",
                baseline.getLayerCount(),
                best.getLayerCount()
        ));

        output.append(String.format(
                Locale.US,
                "%-24s %14d %14d%n",
                "Routed nets",
                baseline.getRoutedNets(),
                best.getRoutedNets()
        ));

        output.append(String.format(
                Locale.US,
                "%-24s %14d %14d%n",
                "Open nets",
                baseline.getOpenNets(),
                best.getOpenNets()
        ));

        output.append(String.format(
                Locale.US,
                "%-24s %13.2f%% %13.2f%%%n",
                "Sink connectivity",
                baseline.getSinkConnectivity(),
                best.getSinkConnectivity()
        ));

        output.append(String.format(
                Locale.US,
                "%-24s %14d %14d%n",
                "Wire length",
                baseline.getWireLength(),
                best.getWireLength()
        ));

        output.append(String.format(
                Locale.US,
                "%-24s %14d %14d%n",
                "Vias",
                baseline.getViaCount(),
                best.getViaCount()
        ));

        output.append(String.format(
                Locale.US,
                "%-24s %14d %14d%n",
                "Short circuits",
                baseline.getShortCircuits(),
                best.getShortCircuits()
        ));

        output.append(String.format(
                Locale.US,
                "%-24s %14d %14d%n",
                "Integrity errors",
                baseline.getIntegrityErrorCount(),
                best.getIntegrityErrorCount()
        ));

        output.append(String.format(
                Locale.US,
                "%-24s %14.2f %14.2f%n",
                "Elapsed ms",
                baseline.elapsedMilliseconds(),
                best.elapsedMilliseconds()
        ));

        output.append("\nIMPROVEMENT ANALYSIS\n");

        output.append(
                "------------------------------------------\n"
        );

        output.append(String.format(
                Locale.US,
                "Open-net reduction: %.2f%%%n",
                calculateOpenNetReduction(
                        baseline,
                        best
                )
        ));

        output.append(String.format(
                Locale.US,
                "Connectivity gain: %.2f percentage points%n",
                calculateConnectivityGain(
                        baseline,
                        best
                )
        ));

        output.append(String.format(
                Locale.US,
                "Die area increase: %.2f%%%n",
                calculateAreaIncrease(
                        baseline,
                        best
                )
        ));

        output.append("\n");

        output.append("Best validation status: ")
                .append(best.validation().getStatus())
                .append("\n");

        output.append("Fully connected supported nets: ")
                .append(best.isFullyConnected())
                .append("\n");

        if (best.isFullyConnected()) {

            output.append(
                    "Routing completion: ALL SUPPORTED NETS CONNECTED\n"
            );

        } else {

            output.append(
                    "Routing completion: INCOMPLETE\n"
            );

            output.append(
                    "Further optimization required.\n"
            );
        }

        output.append(
                "\nBest means best among tested scenarios only.\n"
        );

        output.append(
                "Timing values are single-run measurements.\n"
        );

        output.append(
                "Expanded die and additional layers consume more resources.\n"
        );

        output.append(
                "Manufacturing sign-off: NOT PERFORMED\n"
        );

        return output.toString();
    }

    // =========================================
    // CSV UTILITIES
    // =========================================

    private static String csv(String value) {

        return "\""
                + value.replace("\"", "\"\"")
                + "\"";
    }

    private static Path writeReport(
            String fileName,
            String content) throws IOException {

        Files.createDirectories(REPORT_DIRECTORY);

        Path path =
                REPORT_DIRECTORY.resolve(fileName);

        Files.writeString(
                path,
                content,
                StandardCharsets.UTF_8
        );

        return path;
    }

    // =========================================
    // BENCHMARK CSV EXPORT
    // =========================================

    private static String createBenchmarkCSV(
            List<BenchmarkRun> runs) {

        StringBuilder output =
                new StringBuilder();

        output.append(
                "Module,Scenario,Die_Width,Die_Height,"
                + "Die_Area,Layers,Gates,Nets,Pins,"
                + "Routable_Nets,Routed_Nets,Open_Nets,"
                + "Connected_Sinks,Disconnected_Sinks,"
                + "Net_Success_Percent,Sink_Connectivity_Percent,"
                + "Wire_Length,Vias,Short_Circuits,"
                + "Integrity_Errors,Validation_Errors,"
                + "Validation_Status,Completed_Passes,"
                + "Expanded_Nodes,Elapsed_ms\n"
        );

        for (BenchmarkRun run : runs) {

            output.append(
                    csv(run.getModuleName())
            ).append(",");

            output.append(
                    csv(run.scenario().name())
            ).append(",");

            output.append(run.getWidth())
                    .append(",");

            output.append(run.getHeight())
                    .append(",");

            output.append(run.getDieArea())
                    .append(",");

            output.append(run.getLayerCount())
                    .append(",");

            output.append(
                    run.routing()
                            .getNetlist()
                            .getGateCount()
            ).append(",");

            output.append(
                    run.routing().getTotalNetCount()
            ).append(",");

            output.append(
                    run.routing()
                            .getNetlist()
                            .getPinCount()
            ).append(",");

            output.append(run.getRoutableNets())
                    .append(",");

            output.append(run.getRoutedNets())
                    .append(",");

            output.append(run.getOpenNets())
                    .append(",");

            output.append(
                    run.validation()
                            .getConnectedSinkCount()
            ).append(",");

            output.append(
                    run.validation()
                            .getDisconnectedSinkCount()
            ).append(",");

            output.append(String.format(
                    Locale.US,
                    "%.4f,%.4f,",
                    run.getNetSuccessRate(),
                    run.getSinkConnectivity()
            ));

            output.append(run.getWireLength())
                    .append(",");

            output.append(run.getViaCount())
                    .append(",");

            output.append(run.getShortCircuits())
                    .append(",");

            output.append(run.getIntegrityErrorCount())
                    .append(",");

            output.append(
                    run.validation().getErrorCount()
            ).append(",");

            output.append(
                    run.validation().getStatus()
            ).append(",");

            output.append(
                    run.routing().getCompletedPasses()
            ).append(",");

            output.append(
                    run.routing().getTotalExpandedNodes()
            ).append(",");

            output.append(String.format(
                    Locale.US,
                    "%.3f%n",
                    run.elapsedMilliseconds()
            ));
        }

        return output.toString();
    }

    // =========================================
    // FAILED SINK CSV EXPORT
    // =========================================

    private static String createFailureCSV(
            List<FailedSinkAnalysis> failures) {

        StringBuilder output =
                new StringBuilder();

        output.append(
                "Net,Sink,Driver_Location,Sink_Location,"
                + "Diagnostic_Cause,"
                + "Static_Driver_Neighbors,"
                + "Static_Sink_Neighbors,"
                + "Dynamic_Driver_Neighbors,"
                + "Dynamic_Sink_Neighbors\n"
        );

        for (FailedSinkAnalysis failure : failures) {

            output.append(csv(failure.netName()))
                    .append(",");

            output.append(csv(failure.sinkName()))
                    .append(",");

            output.append(
                    csv(failure.driverLocation().toString())
            ).append(",");

            output.append(
                    csv(failure.sinkLocation().toString())
            ).append(",");

            output.append(failure.cause())
                    .append(",");

            output.append(
                    failure.staticDriverNeighbors()
            ).append(",");

            output.append(
                    failure.staticSinkNeighbors()
            ).append(",");

            output.append(
                    failure.dynamicDriverNeighbors()
            ).append(",");

            output.append(
                    failure.dynamicSinkNeighbors()
            ).append("\n");
        }

        return output.toString();
    }

    // =========================================
    // FINAL DEVELOPMENT REPORT
    // =========================================

    private static String createFinalReport(
            List<BenchmarkRun> baselineRuns,
            List<BenchmarkRun> aluRuns,
            BenchmarkRun best) {

        StringBuilder output =
                new StringBuilder();

        output.append(
                "SILICONROUTE V13 - DEVELOPMENT REPORT\n"
        );

        output.append(
                "==========================================\n\n"
        );

        output.append("Development day: 14\n");

        output.append("Hardware designs: ")
                .append(baselineRuns.size())
                .append("\n");

        output.append("ALU scenarios tested: ")
                .append(aluRuns.size())
                .append("\n");

        output.append("Integration tests: ")
                .append(passedTests + failedTests)
                .append("\n");

        output.append("Passed tests: ")
                .append(passedTests)
                .append("\n");

        output.append("Failed tests: ")
                .append(failedTests)
                .append("\n\n");

        output.append("IMPLEMENTED FEATURES\n");

        output.append(
                "------------------------------------------\n"
        );

        output.append("Yosys JSON integration\n");
        output.append("Physical netlist construction\n");
        output.append("Dynamic floorplanning\n");
        output.append("Gate and terminal placement\n");
        output.append("Multilayer A-star routing\n");
        output.append("Via-aware path search\n");
        output.append("Electrical connectivity validation\n");
        output.append("Short-circuit detection\n");
        output.append("Open-net detection\n");
        output.append("Interactive Swing visualization\n");
        output.append("Net highlighting and layer controls\n");
        output.append("Projected usage heatmap\n");
        output.append("High-resolution PNG export\n");
        output.append("Routing performance benchmarking\n");
        output.append("Failed sink diagnostic analysis\n\n");

        output.append("BEST ALU CONFIGURATION\n");

        output.append(
                "------------------------------------------\n"
        );

        output.append(
                createComparisonReport(
                        aluRuns.get(0),
                        best
                )
        );

        output.append("\nPROJECT STATUS\n");

        output.append(
                "------------------------------------------\n"
        );

        output.append("Integration testing: ")
                .append(
                        failedTests == 0
                                ? "PASSED"
                                : "FAILED"
                )
                .append("\n");

        output.append("Best ALU electrical routing: ")
                .append(
                        best.isFullyConnected()
                                ? "COMPLETE FOR SUPPORTED NETS"
                                : "INCOMPLETE"
                )
                .append("\n");

        output.append(
                "Foundry-level DRC: NOT PERFORMED\n"
        );

        output.append(
                "Timing sign-off: NOT PERFORMED\n"
        );

        output.append(
                "Physical fabrication readiness: NOT ESTABLISHED\n"
        );

        return output.toString();
    }

    // =========================================
    // MAIN PROGRAM
    // =========================================

    public static void main(String[] args)
            throws IOException {

        passedTests = 0;
        failedTests = 0;

        long programStart = System.nanoTime();

        System.out.println(
                "=========================================="
        );

        System.out.println(
                "SILICONROUTE V13 - ROUTING TEST"
        );

        System.out.println(
                "Development: Day 14 - Step 10"
        );

        System.out.println(
                "FINAL INTEGRATION AND BENCHMARK"
        );

        System.out.println(
                "=========================================="
        );

        Map<String, YosysDesign> designs =
                new LinkedHashMap<>();

        List<BenchmarkRun> baselineRuns =
                new ArrayList<>();

        List<BenchmarkRun> aluRuns =
                new ArrayList<>();

        // =====================================
        // PHASE 1: BASELINE ROUTING
        // =====================================

        System.out.println();

        System.out.println(
                "PHASE 1: FIVE HARDWARE BASELINES"
        );

        for (String module : MODULES) {

            System.out.println();

            System.out.println(
                    "Loading hardware: " + module
            );

            YosysDesign design =
                    loadDesign(module);

            designs.put(module, design);

            BenchmarkRun run =
                    runBaseline(design);

            baselineRuns.add(run);

            System.out.printf(
                    Locale.US,
                    "Completed: %s | Routed: %d/%d"
                    + " | Open: %d | Sink connectivity: %.2f%%%n",
                    module,
                    run.getRoutedNets(),
                    run.getRoutableNets(),
                    run.getOpenNets(),
                    run.getSinkConnectivity()
            );
        }

        displayBaselineSummary(baselineRuns);

        BenchmarkRun aluBaseline =
                baselineRuns.get(4);

        aluRuns.add(aluBaseline);

        // =====================================
        // PHASE 2: FAILURE DIAGNOSIS
        // =====================================

        System.out.println();

        System.out.println(
                "PHASE 2: ALU BASELINE FAILURE ANALYSIS"
        );

        List<FailedSinkAnalysis> baselineFailures =
                analyzeFailedSinks(
                        aluBaseline.routing()
                );

        displayFailureAnalysis(
                "ALU BASELINE FAILED SINK DIAGNOSIS",
                baselineFailures
        );

        // =====================================
        // PHASE 3: ROUTING OPTIMIZATION
        // =====================================

        System.out.println();

        System.out.println(
                "PHASE 3: ADVANCED ALU BENCHMARKS"
        );

        YosysDesign aluDesign =
                designs.get("alu_4bit");

        FloorplanConfig reference =
                aluBaseline.routing()
                        .getNetlist()
                        .getConfig()
                        .getFloorplan();

        for (BenchmarkScenario scenario
                : createAdvancedScenarios()) {

            System.out.println();

            System.out.println(
                    "Running scenario: "
                            + scenario.name()
            );

            BenchmarkRun run =
                    runScenario(
                            aluDesign,
                            reference,
                            scenario
                    );

            aluRuns.add(run);

            System.out.printf(
                    Locale.US,
                    "Finished: %s | Open: %d"
                    + " | Connectivity: %.2f%%"
                    + " | Time: %.2f ms%n",
                    scenario.name(),
                    run.getOpenNets(),
                    run.getSinkConnectivity(),
                    run.elapsedMilliseconds()
            );
        }

        displayBenchmarkTable(aluRuns);

        BenchmarkRun best =
                selectBest(aluRuns);

        List<FailedSinkAnalysis> bestFailures =
                analyzeFailedSinks(
                        best.routing()
                );

        displayFailureAnalysis(
                "BEST SCENARIO FAILED SINK DIAGNOSIS",
                bestFailures
        );

        System.out.println();

        System.out.println(
                createComparisonReport(
                        aluBaseline,
                        best
                )
        );

        // =====================================
        // PHASE 4: INTEGRATION TESTING
        // =====================================

        System.out.println(
                "=========================================="
        );

        System.out.println(
                "PHASE 4: FINAL INTEGRATION TESTS"
        );

        System.out.println(
                "=========================================="
        );

        // Tests 1-25: five tests per hardware.

        for (int i = 0; i < MODULES.length; i++) {

            final int index = i;

            BenchmarkRun run =
                    baselineRuns.get(index);

            String module = MODULES[index];

            runTest(
                    module + " gate count",
                    () -> require(
                            run.routing()
                                    .getNetlist()
                                    .getGateCount()
                                    == EXPECTED_GATES[index],
                            "Gate count mismatch"
                    )
            );

            runTest(
                    module + " net count",
                    () -> require(
                            run.routing()
                                    .getTotalNetCount()
                                    == EXPECTED_NETS[index],
                            "Net count mismatch"
                    )
            );

            runTest(
                    module + " physical pin count",
                    () -> require(
                            run.routing()
                                    .getNetlist()
                                    .getPinCount()
                                    == EXPECTED_PINS[index],
                            "Pin count mismatch"
                    )
            );

            runTest(
                    module + " grid integrity",
                    () -> require(
                            run.routing()
                                    .getGrid()
                                    .isValid(),
                            "Invalid routing grid"
                    )
            );

            runTest(
                    module + " zero short circuits",
                    () -> require(
                            run.getShortCircuits() == 0,
                            "Short circuit detected"
                    )
            );
        }

        // Test 26

        runTest(
                "Combined 147 gates preserved",
                () -> require(
                        baselineRuns.stream()
                                .mapToInt(run ->
                                        run.routing()
                                                .getNetlist()
                                                .getGateCount())
                                .sum() == 147,
                        "Combined gate count mismatch"
                )
        );

        // Test 27

        runTest(
                "Combined 174 electrical nets preserved",
                () -> require(
                        baselineRuns.stream()
                                .mapToInt(run ->
                                        run.routing()
                                                .getTotalNetCount())
                                .sum() == 174,
                        "Combined net count mismatch"
                )
        );

        // Test 28

        runTest(
                "Combined 485 physical pins preserved",
                () -> require(
                        baselineRuns.stream()
                                .mapToInt(run ->
                                        run.routing()
                                                .getNetlist()
                                                .getPinCount())
                                .sum() == 485,
                        "Combined pin count mismatch"
                )
        );

        // Test 29

        runTest(
                "Simple AND fully connected",
                () -> require(
                        baselineRuns.get(0)
                                .isFullyConnected(),
                        "Simple AND has open nets"
                )
        );

        // Test 30

        runTest(
                "Seven ALU scenarios executed",
                () -> require(
                        aluRuns.size() == 7,
                        "Missing benchmark scenario"
                )
        );

        // Test 31

        runTest(
                "ALU logical net preservation",
                () -> {

                    for (BenchmarkRun run : aluRuns) {

                        require(
                                run.routing()
                                        .getTotalNetCount()
                                        == 130,
                                "ALU net count changed"
                        );
                    }
                }
        );

        // Test 32

        runTest(
                "ALU gate and pin preservation",
                () -> {

                    for (BenchmarkRun run : aluRuns) {

                        require(
                                run.routing()
                                        .getNetlist()
                                        .getGateCount()
                                        == 119,
                                "ALU gate count changed"
                        );

                        require(
                                run.routing()
                                        .getNetlist()
                                        .getPinCount()
                                        == 375,
                                "ALU pin count changed"
                        );
                    }
                }
        );

        // Test 33

        runTest(
                "All ALU scenarios short-circuit free",
                () -> {

                    for (BenchmarkRun run : aluRuns) {

                        require(
                                run.getShortCircuits() == 0,
                                "Short circuit in "
                                        + run.scenario().name()
                        );
                    }
                }
        );

        // Test 34

        runTest(
                "All ALU scenario grids valid",
                () -> {

                    for (BenchmarkRun run : aluRuns) {

                        require(
                                run.routing()
                                        .getGrid()
                                        .isValid(),
                                "Invalid benchmark grid"
                        );
                    }
                }
        );

        // Test 35

        runTest(
                "Independent sink accounting",
                () -> {

                    for (BenchmarkRun run : aluRuns) {

                        ValidationReport report =
                                run.validation();

                        require(
                                report.getExpectedSinkCount()
                                        == report.getConnectedSinkCount()
                                        + report.getDisconnectedSinkCount(),
                                "Sink accounting mismatch"
                        );
                    }
                }
        );

        // Test 36

        runTest(
                "Baseline failed sink diagnosis coverage",
                () -> require(
                        baselineFailures.size()
                                == aluBaseline.routing()
                                        .getFailedSinkCount(),
                        "Missing failed sink diagnosis"
                )
        );

        // Test 37

        runTest(
                "Best scenario diagnosis coverage",
                () -> require(
                        bestFailures.size()
                                == best.routing()
                                        .getFailedSinkCount(),
                        "Missing best scenario diagnosis"
                )
        );

        // Test 38

        runTest(
                "Failure distribution accounting",
                () -> {

                    int total =
                            calculateFailureDistribution(
                                    baselineFailures
                            ).values()
                            .stream()
                            .mapToInt(Integer::intValue)
                            .sum();

                    require(
                            total == baselineFailures.size(),
                            "Failure distribution mismatch"
                    );
                }
        );

        // Test 39

        runTest(
                "Independent wire length consistency",
                () -> {

                    for (BenchmarkRun run : aluRuns) {

                        require(
                                run.validation()
                                        .getVerifiedWireLength()
                                        == run.getWireLength(),
                                "Wire length mismatch"
                        );
                    }
                }
        );

        // Test 40

        runTest(
                "Independent via count consistency",
                () -> {

                    for (BenchmarkRun run : aluRuns) {

                        require(
                                run.validation()
                                        .getVerifiedViaCount()
                                        == run.getViaCount(),
                                "Via count mismatch"
                        );
                    }
                }
        );

        // Test 41

        runTest(
                "Legal wire and via geometry",
                () -> {

                    for (BenchmarkRun run : aluRuns) {

                        require(
                                run.validation()
                                        .getIllegalWireCount() == 0,
                                "Illegal wire detected"
                        );

                        require(
                                run.validation()
                                        .getIllegalViaCount() == 0,
                                "Illegal via detected"
                        );
                    }
                }
        );

        // Test 42

        runTest(
                "Obstacle violation prevention",
                () -> {

                    for (BenchmarkRun run : aluRuns) {

                        require(
                                run.validation()
                                        .getObstacleViolationCount()
                                        == 0,
                                "Obstacle violation detected"
                        );
                    }
                }
        );

        // Test 43

        runTest(
                "No hidden routing integrity errors",
                () -> {

                    for (BenchmarkRun run : aluRuns) {

                        require(
                                run.isIntegrityClean(),
                                "Integrity error in "
                                        + run.scenario().name()
                        );
                    }
                }
        );

        // Test 44

        runTest(
                "Connectivity percentage range",
                () -> {

                    for (BenchmarkRun run : aluRuns) {

                        require(
                                run.getSinkConnectivity() >= 0.0
                                        && run.getSinkConnectivity()
                                                <= 100.0,
                                "Invalid connectivity percentage"
                        );
                    }
                }
        );

        // Test 45

        runTest(
                "Incomplete routing not marked complete",
                () -> {

                    for (BenchmarkRun run : aluRuns) {

                        if (run.getOpenNets() > 0) {

                            require(
                                    !run.isFullyConnected(),
                                    "Open nets incorrectly accepted"
                            );
                        }
                    }
                }
        );

        // Test 46

        runTest(
                "Benchmark ranking correctness",
                () -> {

                    Comparator<BenchmarkRun> comparator =
                            createRankingComparator();

                    for (BenchmarkRun run : aluRuns) {

                        require(
                                comparator.compare(best, run)
                                        <= 0,
                                "Incorrect best scenario selection"
                        );
                    }
                }
        );

        // Test 47

        runTest(
                "Previous routing analysis preserved",
                () -> {

                    for (BenchmarkRun run : baselineRuns) {

                        RoutingResult analysis =
                                RoutingResult.analyze(
                                        run.routing()
                                );

                        require(
                                analysis.isValid(),
                                analysis.getErrors().toString()
                        );
                    }
                }
        );

        // Test 48

        runTest(
                "Failure analysis does not mutate routing",
                () -> {

                    var grid =
                            aluBaseline.routing().getGrid();

                    Map<GridPoint, BitRef> before =
                            new LinkedHashMap<>(
                                    grid.getWireOwners()
                            );

                    int viasBefore =
                            grid.getViaCount();

                    analyzeFailedSinks(
                            aluBaseline.routing()
                    );

                    require(
                            before.equals(
                                    grid.getWireOwners()
                            ),
                            "Routing ownership changed"
                    );

                    require(
                            viasBefore == grid.getViaCount(),
                            "Via count changed"
                    );
                }
        );

        // Test 49

        runTest(
                "Baseline floorplan remains unchanged",
                () -> {

                    require(
                            aluBaseline.getWidth()
                                    == reference.getDieWidth(),
                            "Baseline width modified"
                    );

                    require(
                            aluBaseline.getHeight()
                                    == reference.getDieHeight(),
                            "Baseline height modified"
                    );

                    require(
                            aluBaseline.getLayerCount() == 2,
                            "Baseline layer count modified"
                    );
                }
        );

        // Test 50

        runTest(
                "Benchmark timing measurements valid",
                () -> {

                    for (BenchmarkRun run : aluRuns) {

                        require(
                                Double.isFinite(
                                        run.elapsedMilliseconds()
                                )
                                && run.elapsedMilliseconds() >= 0,
                                "Invalid elapsed time"
                        );
                    }
                }
        );

        // =====================================
        // PHASE 5: REPORT EXPORT
        // =====================================

        System.out.println();

        System.out.println(
                "PHASE 5: BENCHMARK REPORT EXPORT"
        );

        List<Path> exported =
                new ArrayList<>();

        exported.add(
                writeReport(
                        "hardware_baseline_benchmark.csv",
                        createBenchmarkCSV(baselineRuns)
                )
        );

        exported.add(
                writeReport(
                        "alu_optimization_benchmark.csv",
                        createBenchmarkCSV(aluRuns)
                )
        );

        exported.add(
                writeReport(
                        "alu_baseline_failed_sinks.csv",
                        createFailureCSV(baselineFailures)
                )
        );

        exported.add(
                writeReport(
                        "alu_best_failed_sinks.csv",
                        createFailureCSV(bestFailures)
                )
        );

        exported.add(
                writeReport(
                        "alu_optimization_report.txt",
                        createComparisonReport(
                                aluBaseline,
                                best
                        )
                )
        );

        exported.add(
                best.validation().exportReport(
                        REPORT_DIRECTORY.resolve(
                                "alu_best_validation_report.txt"
                        )
                )
        );

        // Test 51

        runTest(
                "Benchmark report files exported",
                () -> {

                    require(
                            exported.size() == 6,
                            "Unexpected report count"
                    );

                    for (Path path : exported) {

                        require(
                                Files.isRegularFile(path),
                                "Missing report: " + path
                        );

                        try {

                            require(
                                    Files.size(path) > 0,
                                    "Empty report: " + path
                            );

                        } catch (IOException exception) {

                            throw new AssertionError(
                                    exception
                            );
                        }
                    }
                }
        );

        // Test 52

        runTest(
                "Previous export folders preserved",
                () -> {

                    require(
                            Files.isDirectory(
                                    EDA_DIRECTORY.resolve(
                                            "routing_reports"
                                    )
                            ),
                            "Routing report folder missing"
                    );

                    require(
                            Files.isDirectory(
                                    EDA_DIRECTORY.resolve(
                                            "validation_reports"
                                    )
                            ),
                            "Validation report folder missing"
                    );

                    require(
                            Files.isDirectory(
                                    EDA_DIRECTORY.resolve(
                                            "routing_images"
                                    )
                            ),
                            "Routing image folder missing"
                    );
                }
        );

        exported.add(
                writeReport(
                        "SiliconRoute_V13_development_report.txt",
                        createFinalReport(
                                baselineRuns,
                                aluRuns,
                                best
                        )
                )
        );

        // =====================================
        // FINAL CONSOLE SUMMARY
        // =====================================

        System.out.println();

        System.out.println(
                "=========================================="
        );

        System.out.println(
                "FINAL ROUTING INTEGRATION TEST REPORT"
        );

        System.out.println(
                "=========================================="
        );

        int totalTests =
                passedTests + failedTests;

        System.out.println(
                "Total tests: " + totalTests
        );

        System.out.println(
                "Passed tests: " + passedTests
        );

        System.out.println(
                "Failed tests: " + failedTests
        );

        System.out.printf(
                Locale.US,
                "Pass rate: %.2f%%%n",
                passedTests * 100.0 / totalTests
        );

        System.out.println();

        System.out.println(
                "Hardware designs tested: "
                        + baselineRuns.size()
        );

        System.out.println(
                "ALU scenarios tested: "
                        + aluRuns.size()
        );

        System.out.println(
                "Total benchmark executions: "
                        + (baselineRuns.size()
                                + aluRuns.size() - 1)
        );

        System.out.println(
                "Best ALU scenario: "
                        + best.scenario().name()
        );

        System.out.println(
                "Baseline open nets: "
                        + aluBaseline.getOpenNets()
        );

        System.out.println(
                "Best open nets: "
                        + best.getOpenNets()
        );

        System.out.printf(
                Locale.US,
                "Baseline connectivity: %.2f%%%n",
                aluBaseline.getSinkConnectivity()
        );

        System.out.printf(
                Locale.US,
                "Best connectivity: %.2f%%%n",
                best.getSinkConnectivity()
        );

        System.out.printf(
                Locale.US,
                "Connectivity improvement: %.2f percentage points%n",
                calculateConnectivityGain(
                        aluBaseline,
                        best
                )
        );

        System.out.printf(
                Locale.US,
                "Open-net reduction: %.2f%%%n",
                calculateOpenNetReduction(
                        aluBaseline,
                        best
                )
        );

        System.out.println(
                "Best validation status: "
                        + best.validation().getStatus()
        );

        System.out.println(
                "Best ALU fully connected: "
                        + best.isFullyConnected()
        );

        System.out.println();

        System.out.println(
                "Benchmark reports exported: "
                        + exported.size()
        );

        for (Path path : exported) {

            System.out.println(
                    "EXPORTED: " + path.getFileName()
            );
        }

        System.out.println(
                "Report directory: "
                        + REPORT_DIRECTORY
        );

        double elapsed =
                (System.nanoTime() - programStart)
                        / 1_000_000_000.0;

        System.out.printf(
                Locale.US,
                "Total execution time: %.3f seconds%n",
                elapsed
        );

        System.out.println();

        if (failedTests == 0) {

            System.out.println(
                    "ALL 52 ROUTING INTEGRATION TESTS PASSED!"
            );

            System.out.println(
                    "REAL HARDWARE INTEGRATION: VERIFIED"
            );

            System.out.println(
                    "MULTILAYER ROUTING: VERIFIED"
            );

            System.out.println(
                    "ELECTRICAL VALIDATION: VERIFIED"
            );

            System.out.println(
                    "ROUTING FAILURE ANALYSIS: VERIFIED"
            );

            System.out.println(
                    "PERFORMANCE BENCHMARKING: VERIFIED"
            );

            System.out.println(
                    "147 GATES: PRESERVED"
            );

            System.out.println(
                    "174 ELECTRICAL NETS: PRESERVED"
            );

            System.out.println(
                    "485 PHYSICAL PINS: PRESERVED"
            );

            System.out.println(
                    "7 BENCHMARK REPORTS: EXPORTED"
            );

            System.out.println(
                    "PREVIOUS FUNCTIONALITY: PRESERVED"
            );

            if (best.isFullyConnected()) {

                System.out.println(
                        "BEST ALU SUPPORTED ROUTING: COMPLETE"
                );

            } else {

                System.out.println(
                        "BEST ALU ROUTING: FURTHER OPTIMIZATION REQUIRED"
                );
            }

            System.out.println(
                    "MANUFACTURING SIGN-OFF: NOT PERFORMED"
            );

            System.out.println();

            System.out.println(
                    "DAY 14 STEP 10 COMPLETE!"
            );

            System.out.println(
                    "SILICONROUTE V13 DEVELOPMENT MILESTONE COMPLETE!"
            );

        } else {

            System.out.println(
                    "INTEGRATION TEST FAILURES REQUIRE ATTENTION"
            );

            throw new AssertionError(
                    "Routing integration tests failed"
            );
        }

        System.out.println(
                "=========================================="
        );
    }
}