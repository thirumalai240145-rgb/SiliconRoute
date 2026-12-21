package com.siliconroute.timing;

import java.nio.file.Files;
import java.nio.file.Path;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

import com.siliconroute.eda.YosysNetlistImporter;

import com.siliconroute.realrouting.PhysicalNetlistBuilder;
import com.siliconroute.realrouting.RoutingPin.PinKey;

import com.siliconroute.closure.RoutingClosureValidator;

public final class StaticTimingAnalyzer {

    private static final Path ROOT = Path.of(
            System.getProperty("user.home"),
            "Documents",
            "SiliconRoute_EDA"
    );

    private static final Path OUTPUT =
            ROOT.resolve("static_timing_reports");

    private static final double EPSILON = 0.000001;

    private static int passedTests = 0;

    private StaticTimingAnalyzer() {
    }

    // ==========================================
    // TIMING ANALYSIS MODES
    // ==========================================

    public enum Mode {

        LOGICAL_ESTIMATE,

        ROUTED_STRICT
    }

    // ==========================================
    // NODE TIMING RESULT
    // ==========================================

    public record NodeTiming(

            PinKey key,

            double arrivalPs,

            double requiredPs,

            double slackPs

    ) {

        public boolean hasArrival() {

            return Double.isFinite(arrivalPs);
        }

        public boolean hasRequiredTime() {

            return Double.isFinite(requiredPs);
        }

        public boolean hasSlack() {

            return Double.isFinite(slackPs);
        }

        public boolean violatesTiming() {

            return hasSlack()

                    && slackPs < -EPSILON;
        }
    }

    // ==========================================
    // OUTPUT ENDPOINT RESULT
    // ==========================================

    public record EndpointResult(

            PinKey key,

            String name,

            double arrivalPs,

            double requiredPs,

            double slackPs

    ) {

        public boolean available() {

            return Double.isFinite(arrivalPs)

                    && Double.isFinite(requiredPs)

                    && Double.isFinite(slackPs);
        }

        public boolean violatesTiming() {

            return available()

                    && slackPs < -EPSILON;
        }
    }

    // ==========================================
    // CRITICAL PATH MODEL
    // ==========================================

    public record PathStep(

            TimingGraph.Arc arc,

            double delayPs,

            double cumulativeDelayPs

    ) {
    }

    public record CriticalPath(

            PinKey start,

            PinKey end,

            List<PathStep> steps,

            double totalDelayPs,

            double cellDelayPs,

            double wireDelayPs

    ) {

        public CriticalPath {

            steps = List.copyOf(steps);
        }

        public long cellArcCount() {

            return steps.stream()

                    .filter(
                            step -> step.arc().isCellArc()
                    )

                    .count();
        }

        public long netArcCount() {

            return steps.stream()

                    .filter(
                            step -> step.arc().isNetArc()
                    )

                    .count();
        }
    }

    // ==========================================
    // IMMUTABLE STA RESULT
    // ==========================================

    public record Result(

            WireDelayEstimator.Result wireResult,

            Mode mode,

            double budgetPs,

            Map<PinKey, NodeTiming> nodeTimings,

            Map<TimingGraph.Arc, Double> arcDelays,

            List<EndpointResult> endpoints,

            Optional<CriticalPath> criticalPath,

            double elapsedMilliseconds

    ) {

        public Result {

            nodeTimings =
                    Collections.unmodifiableMap(
                            new LinkedHashMap<>(
                                    nodeTimings
                            )
                    );

            arcDelays =
                    Collections.unmodifiableMap(
                            new LinkedHashMap<>(
                                    arcDelays
                            )
                    );

            endpoints = List.copyOf(endpoints);
        }

        public TimingGraph graph() {

            return wireResult.graph();
        }

        public String moduleName() {

            return graph().getModuleName();
        }

        public NodeTiming getNodeTiming(PinKey key) {

            NodeTiming timing =
                    nodeTimings.get(key);

            if (timing == null) {

                throw new IllegalArgumentException(
                        "Unknown timing node: " + key
                );
            }

            return timing;
        }

        public int availableEndpointCount() {

            return (int) endpoints.stream()

                    .filter(EndpointResult::available)

                    .count();
        }

        public int unavailableEndpointCount() {

            return endpoints.size()

                    - availableEndpointCount();
        }

        public long unavailableNodeCount() {

            return nodeTimings.values().stream()

                    .filter(
                            timing -> !timing.hasArrival()
                    )

                    .count();
        }

        public long missingArcCount() {

            return arcDelays.values().stream()

                    .filter(
                            delay -> !Double.isFinite(delay)
                    )

                    .count();
        }

        public int violatingEndpointCount() {

            return (int) endpoints.stream()

                    .filter(
                            EndpointResult::violatesTiming
                    )

                    .count();
        }

        public double maximumDelayPs() {

            return criticalPath

                    .map(CriticalPath::totalDelayPs)

                    .orElse(Double.NaN);
        }

        public double worstOutputSlackPs() {

            return endpoints.stream()

                    .filter(EndpointResult::available)

                    .mapToDouble(
                            EndpointResult::slackPs
                    )

                    .min()

                    .orElse(Double.NaN);
        }

        public double worstNegativeSlackPs() {

            double slack = worstOutputSlackPs();

            if (!Double.isFinite(slack)) {

                return Double.NaN;
            }

            return Math.min(0.0, slack);
        }

        public double totalNegativeSlackPs() {

            if (availableEndpointCount() == 0) {

                return Double.NaN;
            }

            return endpoints.stream()

                    .filter(EndpointResult::available)

                    .mapToDouble(
                            endpoint -> Math.min(
                                    0,
                                    endpoint.slackPs()
                            )
                    )

                    .sum();
        }

        public boolean hasCompleteEndpointTiming() {

            return !endpoints.isEmpty()

                    && unavailableEndpointCount() == 0;
        }

        public double estimatedFrequencyGHz() {

            if (!hasCompleteEndpointTiming()) {

                return Double.NaN;
            }

            if (mode == Mode.ROUTED_STRICT

                    && missingArcCount() > 0) {

                return Double.NaN;
            }

            double delay = maximumDelayPs();

            if (!Double.isFinite(delay)

                    || delay <= 0) {

                return Double.NaN;
            }

            return 1000.0 / delay;
        }

        public String status() {

            if (mode == Mode.ROUTED_STRICT

                    && (

                            missingArcCount() > 0

                            || !hasCompleteEndpointTiming()

                    )) {

                return "INCOMPLETE_PHYSICAL_TIMING";
            }

            if (!hasCompleteEndpointTiming()) {

                return "INCOMPLETE_LOGICAL_TIMING";
            }

            return violatingEndpointCount() > 0

                    ? "MODELED_BUDGET_VIOLATED"

                    : "MODELED_BUDGET_MET";
        }
    }

    // ==========================================
    // TIMING ARC DELAY
    // ==========================================

    private static double calculateArcDelay(

            WireDelayEstimator.Result wireResult,

            TimingGraph.Arc arc,

            Mode mode

    ) {

        TimingGraph graph =
                wireResult.graph();

        TimingLibrary library =
                graph.getLibrary();

        // ======================================
        // ELECTRICAL NET ARC
        // ======================================

        if (arc.isNetArc()) {

            WireDelayEstimator.ArcEstimate estimate =
                    wireResult.getArcEstimate(arc);

            if (mode == Mode.LOGICAL_ESTIMATE) {

                return estimate.estimatedDelayPs();
            }

            return estimate.hasRoutedDelay()

                    ? estimate.routedDelayPs()

                    : Double.NaN;
        }

        // ======================================
        // INTERNAL CELL ARC
        // ======================================

        var model =
                library.getModel(
                        arc.gateType()
                );

        double outputLoad = 0;

        for (TimingGraph.Arc outputArc :

                graph.getOutgoing(arc.to())) {

            if (!outputArc.isNetArc()) {

                continue;
            }

            WireDelayEstimator.NetEstimate net =
                    wireResult.getNetEstimate(
                            outputArc.bit()
                    );

            outputLoad =

                    mode == Mode.LOGICAL_ESTIMATE

                    ? net.estimatedDriverLoadFf()

                    : net.routedDriverLoadFf();

            // Multiple sink arcs share the same net.
            // Its total driver load is counted once.

            break;
        }

        if (!Double.isFinite(outputLoad)) {

            return Double.NaN;
        }

        return model.worstDelayPs(
                outputLoad
        );
    }

    // ==========================================
    // STATIC TIMING ANALYSIS
    // ==========================================

    public static Result analyze(

            WireDelayEstimator.Result wireResult,

            Mode mode

    ) {

        return analyze(

                wireResult,

                mode,

                wireResult.graph()
                        .getLibrary()
                        .getTechnology()
                        .clockPeriodPs()
        );
    }

    public static Result analyze(

            WireDelayEstimator.Result wireResult,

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

        TimingGraph graph =
                wireResult.graph();

        if (!graph.isTopologicallyValid()) {

            throw new IllegalArgumentException(
                    "Timing graph contains a cycle"
            );
        }

        if (mode == null) {

            throw new IllegalArgumentException(
                    "Analysis mode cannot be null"
            );
        }

        if (mode == Mode.ROUTED_STRICT

                && !graph.isPhysicalStatusKnown()) {

            throw new IllegalArgumentException(
                    "Routed analysis requires validated routes"
            );
        }

        Map<PinKey, Double> arrivals =
                new LinkedHashMap<>();

        Map<PinKey, Double> required =
                new LinkedHashMap<>();

        Map<TimingGraph.Arc, Double> delays =
                new LinkedHashMap<>();

        Map<PinKey, TimingGraph.Arc> predecessor =
                new LinkedHashMap<>();

        // ======================================
        // INITIALIZE TIMING
        // ======================================

        for (PinKey key :

                graph.getNodes().keySet()) {

            arrivals.put(
                    key,
                    Double.NaN
            );

            required.put(
                    key,
                    Double.NaN
            );
        }

        for (TimingGraph.Arc arc :

                graph.getArcs()) {

            delays.put(

                    arc,

                    calculateArcDelay(

                            wireResult,

                            arc,

                            mode
                    )
            );
        }

        // ======================================
        // FORWARD ARRIVAL TIME PROPAGATION
        // ======================================

        for (PinKey key :

                graph.getTopologicalOrder()) {

            if (graph.getPrimaryInputs()
                    .contains(key)) {

                arrivals.put(
                        key,
                        0.0
                );

                continue;
            }

            List<TimingGraph.Arc> incoming =
                    graph.getIncoming(key);

            if (incoming.isEmpty()) {

                continue;
            }

            double best =
                    Double.NEGATIVE_INFINITY;

            TimingGraph.Arc bestArc = null;

            boolean allInputsAvailable = true;

            for (TimingGraph.Arc arc :

                    incoming) {

                double sourceArrival =
                        arrivals.get(arc.from());

                double delay =
                        delays.get(arc);

                // Do not propagate through a gate when
                // any required predecessor is unavailable.

                if (!Double.isFinite(sourceArrival)

                        || !Double.isFinite(delay)) {

                    allInputsAvailable = false;

                    break;
                }

                double candidate =
                        sourceArrival + delay;

                if (candidate > best) {

                    best = candidate;

                    bestArc = arc;
                }
            }

            if (allInputsAvailable

                    && bestArc != null

                    && Double.isFinite(best)) {

                arrivals.put(
                        key,
                        best
                );

                predecessor.put(
                        key,
                        bestArc
                );
            }
        }

        // ======================================
        // ASSIGN OUTPUT REQUIRED TIMES
        // ======================================

        for (PinKey key :

                graph.getPrimaryOutputs()) {

            if (Double.isFinite(
                    arrivals.get(key)
            )) {

                required.put(
                        key,
                        budgetPs
                );
            }
        }

        // ======================================
        // BACKWARD REQUIRED TIME PROPAGATION
        // ======================================

        List<PinKey> order =
                graph.getTopologicalOrder();

        for (int i = order.size() - 1;
                i >= 0;
                i--) {

            PinKey key =
                    order.get(i);

            if (!Double.isFinite(
                    arrivals.get(key)
            )) {

                continue;
            }

            double best =
                    required.get(key);

            for (TimingGraph.Arc arc :

                    graph.getOutgoing(key)) {

                double targetRequired =
                        required.get(arc.to());

                double delay =
                        delays.get(arc);

                if (!Double.isFinite(targetRequired)

                        || !Double.isFinite(delay)

                        || !Double.isFinite(
                                arrivals.get(arc.to())
                        )) {

                    continue;
                }

                double candidate =
                        targetRequired - delay;

                if (!Double.isFinite(best)

                        || candidate < best) {

                    best = candidate;
                }
            }

            required.put(
                    key,
                    best
            );
        }

        // ======================================
        // SLACK CALCULATION
        // ======================================

        Map<PinKey, NodeTiming> nodeResults =
                new LinkedHashMap<>();

        for (PinKey key :

                graph.getNodes().keySet()) {

            double arrival =
                    arrivals.get(key);

            double requiredTime =
                    required.get(key);

            double slack =

                    Double.isFinite(arrival)

                    && Double.isFinite(requiredTime)

                    ? requiredTime - arrival

                    : Double.NaN;

            nodeResults.put(

                    key,

                    new NodeTiming(

                            key,

                            arrival,

                            requiredTime,

                            slack
                    )
            );
        }

        // ======================================
        // OUTPUT ENDPOINT ACCOUNTING
        // ======================================

        List<EndpointResult> endpoints =
                new ArrayList<>();

        PinKey criticalEndpoint = null;

        double maximumDelay =
                Double.NEGATIVE_INFINITY;

        for (PinKey key :

                graph.getPrimaryOutputs()) {

            NodeTiming timing =
                    nodeResults.get(key);

            EndpointResult endpoint =
                    new EndpointResult(

                            key,

                            graph.getNode(key).name(),

                            timing.arrivalPs(),

                            timing.requiredPs(),

                            timing.slackPs()
                    );

            endpoints.add(endpoint);

            if (endpoint.available()

                    && endpoint.arrivalPs()
                    > maximumDelay) {

                maximumDelay =
                        endpoint.arrivalPs();

                criticalEndpoint =
                        key;
            }
        }

        // ======================================
        // CRITICAL PATH RECONSTRUCTION
        // ======================================

        Optional<CriticalPath> path =
                Optional.empty();

        if (criticalEndpoint != null) {

            path = Optional.of(

                    reconstructPath(

                            graph,

                            criticalEndpoint,

                            predecessor,

                            delays
                    )
            );
        }

        double elapsed =

                (System.nanoTime() - started)

                / 1_000_000.0;

        return new Result(

                wireResult,

                mode,

                budgetPs,

                nodeResults,

                delays,

                endpoints,

                path,

                elapsed
        );
    }

    // ==========================================
    // RECONSTRUCT CRITICAL PATH
    // ==========================================

    private static CriticalPath reconstructPath(

            TimingGraph graph,

            PinKey endpoint,

            Map<PinKey, TimingGraph.Arc> predecessor,

            Map<TimingGraph.Arc, Double> delays

    ) {

        List<TimingGraph.Arc> reverse =
                new ArrayList<>();

        PinKey current = endpoint;

        while (predecessor.containsKey(current)) {

            TimingGraph.Arc arc =
                    predecessor.get(current);

            reverse.add(arc);

            current = arc.from();
        }

        if (!graph.getPrimaryInputs()
                .contains(current)) {

            throw new IllegalStateException(
                    "Critical path has no primary input"
            );
        }

        PinKey start = current;

        Collections.reverse(reverse);

        double total = 0;

        double cellDelay = 0;

        double wireDelay = 0;

        List<PathStep> steps =
                new ArrayList<>();

        for (TimingGraph.Arc arc : reverse) {

            double delay =
                    delays.get(arc);

            total += delay;

            if (arc.isCellArc()) {

                cellDelay += delay;

            } else {

                wireDelay += delay;
            }

            steps.add(

                    new PathStep(

                            arc,

                            delay,

                            total
                    )
            );
        }

        return new CriticalPath(

                start,

                endpoint,

                steps,

                total,

                cellDelay,

                wireDelay
        );
    }

    // ==========================================
    // INDEPENDENT TIMING VALIDATION
    // ==========================================

    public static boolean verifyRecurrence(
            Result result
    ) {

        TimingGraph graph =
                result.graph();

        for (PinKey key :

                graph.getTopologicalOrder()) {

            NodeTiming actual =
                    result.getNodeTiming(key);

            if (graph.getPrimaryInputs()
                    .contains(key)) {

                if (!close(
                        actual.arrivalPs(),
                        0
                )) {

                    return false;
                }

            } else {

                double expected =
                        Double.NEGATIVE_INFINITY;

                boolean available =

                        !graph.getIncoming(key)
                                .isEmpty();

                for (TimingGraph.Arc arc :

                        graph.getIncoming(key)) {

                    double previous =
                            result.getNodeTiming(
                                    arc.from()
                            ).arrivalPs();

                    double delay =
                            result.arcDelays()
                                    .get(arc);

                    if (!Double.isFinite(previous)

                            || !Double.isFinite(delay)) {

                        available = false;

                        break;
                    }

                    expected = Math.max(

                            expected,

                            previous + delay
                    );
                }

                if (available) {

                    if (!close(
                            actual.arrivalPs(),
                            expected
                    )) {

                        return false;
                    }

                } else if (actual.hasArrival()) {

                    return false;
                }
            }

            double expectedRequired =
                    Double.NaN;

            if (actual.hasArrival()) {

                if (graph.getPrimaryOutputs()
                        .contains(key)) {

                    expectedRequired =
                            result.budgetPs();
                }

                for (TimingGraph.Arc arc :

                        graph.getOutgoing(key)) {

                    NodeTiming target =
                            result.getNodeTiming(
                                    arc.to()
                            );

                    double delay =
                            result.arcDelays()
                                    .get(arc);

                    if (!target.hasArrival()

                            || !target.hasRequiredTime()

                            || !Double.isFinite(delay)) {

                        continue;
                    }

                    double candidate =

                            target.requiredPs() - delay;

                    if (!Double.isFinite(expectedRequired)

                            || candidate
                            < expectedRequired) {

                        expectedRequired = candidate;
                    }
                }
            }

            if (Double.isFinite(expectedRequired)) {

                if (!close(

                        actual.requiredPs(),

                        expectedRequired
                )) {

                    return false;
                }

            } else if (actual.hasRequiredTime()) {

                return false;
            }

            if (actual.hasArrival()

                    && actual.hasRequiredTime()) {

                if (!close(

                        actual.slackPs(),

                        actual.requiredPs()
                        - actual.arrivalPs()
                )) {

                    return false;
                }

            } else if (actual.hasSlack()) {

                return false;
            }
        }

        return true;
    }

    public static boolean verifyCriticalPath(
            Result result
    ) {

        if (result.criticalPath().isEmpty()) {

            return result.availableEndpointCount()
                    == 0;
        }

        CriticalPath path =
                result.criticalPath()
                        .orElseThrow();

        if (!result.graph()
                .getPrimaryInputs()
                .contains(path.start())

                || !result.graph()
                        .getPrimaryOutputs()
                        .contains(path.end())) {

            return false;
        }

        PinKey current = path.start();

        double total = 0;

        double cell = 0;

        double wire = 0;

        for (PathStep step : path.steps()) {

            if (!current.equals(
                    step.arc().from()
            )) {

                return false;
            }

            if (!close(

                    step.delayPs(),

                    result.arcDelays()
                            .get(step.arc())
            )) {

                return false;
            }

            total += step.delayPs();

            if (step.arc().isCellArc()) {

                cell += step.delayPs();

            } else {

                wire += step.delayPs();
            }

            if (!close(

                    total,

                    step.cumulativeDelayPs()
            )) {

                return false;
            }

            current = step.arc().to();
        }

        return current.equals(path.end())

                && close(total, path.totalDelayPs())

                && close(cell, path.cellDelayPs())

                && close(wire, path.wireDelayPs())

                && close(

                        total,

                        result.getNodeTiming(
                                path.end()
                        ).arrivalPs()
                )

                && close(

                        total,

                        cell + wire
                );
    }

    // ==========================================
    // TEST UTILITIES
    // ==========================================

    private static boolean close(

            double first,

            double second

    ) {

        return Double.isFinite(first)

                && Double.isFinite(second)

                && Math.abs(first - second)
                < EPSILON;
    }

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

    private static String decimal(double value) {

        return Double.isFinite(value)

                ? String.format(
                        Locale.US,
                        "%.6f",
                        value
                )

                : "";
    }

    private static String display(double value) {

        return Double.isFinite(value)

                ? String.format(
                        Locale.US,
                        "%.4f",
                        value
                )

                : "UNAVAILABLE";
    }

    private static String quote(Object value) {

        if (value == null) {

            return "\"\"";
        }

        return "\""

                + value.toString()
                        .replace("\"", "\"\"")

                + "\"";
    }

    // ==========================================
    // CSV GENERATION
    // ==========================================

    private static String designCSV(
            List<Result> results
    ) {

        StringBuilder csv =
                new StringBuilder();

        csv.append(
                "Module,Mode,Budget_ps,"
                + "Endpoints,Available_Endpoints,"
                + "Unavailable_Endpoints,"
                + "Maximum_Delay_ps,"
                + "Worst_Output_Slack_ps,"
                + "WNS_ps,TNS_ps,"
                + "Violating_Endpoints,"
                + "Estimated_Frequency_GHz,"
                + "Missing_Arc_Delays,"
                + "Status,Elapsed_ms\n"
        );

        for (Result result : results) {

            csv.append(result.moduleName()).append(',')
                    .append(result.mode()).append(',')
                    .append(decimal(result.budgetPs())).append(',')
                    .append(result.endpoints().size()).append(',')
                    .append(
                            result.availableEndpointCount()
                    ).append(',')
                    .append(
                            result.unavailableEndpointCount()
                    ).append(',')
                    .append(decimal(
                            result.maximumDelayPs()
                    )).append(',')
                    .append(decimal(
                            result.worstOutputSlackPs()
                    )).append(',')
                    .append(decimal(
                            result.worstNegativeSlackPs()
                    )).append(',')
                    .append(decimal(
                            result.totalNegativeSlackPs()
                    )).append(',')
                    .append(
                            result.violatingEndpointCount()
                    ).append(',')
                    .append(decimal(
                            result.estimatedFrequencyGHz()
                    )).append(',')
                    .append(result.missingArcCount()).append(',')
                    .append(result.status()).append(',')
                    .append(decimal(
                            result.elapsedMilliseconds()
                    )).append('\n');
        }

        return csv.toString();
    }

    private static String endpointCSV(
            List<Result> results
    ) {

        StringBuilder csv =
                new StringBuilder();

        csv.append(
                "Module,Mode,Pin_Key,Output,"
                + "Arrival_ps,Required_ps,Slack_ps,"
                + "Available,Violation\n"
        );

        for (Result result : results) {

            for (EndpointResult endpoint :

                    result.endpoints()) {

                csv.append(result.moduleName()).append(',')
                        .append(result.mode()).append(',')
                        .append(quote(endpoint.key())).append(',')
                        .append(quote(endpoint.name())).append(',')
                        .append(decimal(
                                endpoint.arrivalPs()
                        )).append(',')
                        .append(decimal(
                                endpoint.requiredPs()
                        )).append(',')
                        .append(decimal(
                                endpoint.slackPs()
                        )).append(',')
                        .append(endpoint.available()).append(',')
                        .append(
                                endpoint.available()

                                ? Boolean.toString(
                                        endpoint.violatesTiming()
                                )

                                : "UNKNOWN"

                        ).append('\n');
            }
        }

        return csv.toString();
    }

    private static String nodeCSV(
            List<Result> results
    ) {

        StringBuilder csv =
                new StringBuilder();

        csv.append(
                "Module,Mode,Pin_Key,Pin_Name,Node_Type,"
                + "Arrival_ps,Required_ps,Slack_ps\n"
        );

        for (Result result : results) {

            for (NodeTiming timing :

                    result.nodeTimings().values()) {

                TimingGraph.Node node =
                        result.graph()
                                .getNode(timing.key());

                csv.append(result.moduleName()).append(',')
                        .append(result.mode()).append(',')
                        .append(quote(timing.key())).append(',')
                        .append(quote(node.name())).append(',')
                        .append(node.type()).append(',')
                        .append(decimal(
                                timing.arrivalPs()
                        )).append(',')
                        .append(decimal(
                                timing.requiredPs()
                        )).append(',')
                        .append(decimal(
                                timing.slackPs()
                        )).append('\n');
            }
        }

        return csv.toString();
    }

    private static String criticalPathCSV(
            List<Result> results
    ) {

        StringBuilder csv =
                new StringBuilder();

        csv.append(
                "Module,Mode,Step,From_Pin,To_Pin,"
                + "Arc_Type,Description,Delay_ps,"
                + "Cumulative_Delay_ps\n"
        );

        for (Result result : results) {

            if (result.criticalPath().isEmpty()) {

                continue;
            }

            CriticalPath path =
                    result.criticalPath()
                            .orElseThrow();

            int stepNumber = 0;

            for (PathStep step :

                    path.steps()) {

                stepNumber++;

                csv.append(result.moduleName()).append(',')
                        .append(result.mode()).append(',')
                        .append(stepNumber).append(',')
                        .append(quote(
                                result.graph()
                                        .getNode(
                                                step.arc().from()
                                        ).name()
                        )).append(',')
                        .append(quote(
                                result.graph()
                                        .getNode(
                                                step.arc().to()
                                        ).name()
                        )).append(',')
                        .append(step.arc().type()).append(',')
                        .append(quote(
                                step.arc().description()
                        )).append(',')
                        .append(decimal(
                                step.delayPs()
                        )).append(',')
                        .append(decimal(
                                step.cumulativeDelayPs()
                        )).append('\n');
            }
        }

        return csv.toString();
    }

    private static String arcCSV(
            List<Result> results
    ) {

        StringBuilder csv =
                new StringBuilder();

        csv.append(
                "Module,Mode,From_Pin,To_Pin,"
                + "Arc_Type,Route_Status,Delay_ps,"
                + "Delay_Available\n"
        );

        for (Result result : results) {

            for (var entry :

                    result.arcDelays().entrySet()) {

                TimingGraph.Arc arc =
                        entry.getKey();

                double delay =
                        entry.getValue();

                csv.append(result.moduleName()).append(',')
                        .append(result.mode()).append(',')
                        .append(quote(arc.from())).append(',')
                        .append(quote(arc.to())).append(',')
                        .append(arc.type()).append(',')
                        .append(arc.routeStatus()).append(',')
                        .append(decimal(delay)).append(',')
                        .append(
                                Double.isFinite(delay)
                        ).append('\n');
            }
        }

        return csv.toString();
    }

    // ==========================================
    // CONSOLE RESULTS
    // ==========================================

    private static void printResult(
            Result result
    ) {

        System.out.println();

        System.out.println(
                "Module: " + result.moduleName()
        );

        System.out.println(
                "Analysis mode: " + result.mode()
        );

        System.out.println(
                "Timing reference budget: "

                + display(result.budgetPs())

                + " ps"
        );

        System.out.println(
                "Available output endpoints: "

                + result.availableEndpointCount()

                + " / "

                + result.endpoints().size()
        );

        System.out.println(
                "Unavailable output endpoints: "

                + result.unavailableEndpointCount()
        );

        System.out.println(
                "Maximum analyzed delay: "

                + display(result.maximumDelayPs())
        );

        System.out.println(
                "Worst output slack: "

                + display(
                        result.worstOutputSlackPs()
                )
        );

        System.out.println(
                "WNS: "

                + display(
                        result.worstNegativeSlackPs()
                )
        );

        System.out.println(
                "TNS: "

                + display(
                        result.totalNegativeSlackPs()
                )
        );

        System.out.println(
                "Violating available endpoints: "

                + result.violatingEndpointCount()
        );

        System.out.println(
                "Estimated frequency (GHz): "

                + display(
                        result.estimatedFrequencyGHz()
                )
        );

        System.out.println(
                "Timing status: "

                + result.status()
        );
    }

    // ==========================================
    // MAIN PROGRAM
    // ==========================================

    public static void main(String[] args)
            throws Exception {

        Locale.setDefault(Locale.US);

        passedTests = 0;

        long started = System.nanoTime();

        title(
                "SILICONROUTE V18 - STATIC TIMING ANALYZER"
        );

        System.out.println("DAY 19 - STEP 4");

        TimingLibrary library =
                TimingLibrary.defaults();

        double budget =
                library.getTechnology()
                        .clockPeriodPs();

        // ======================================
        // PHASE 1: LOAD ACTUAL V17 REFERENCE
        // ======================================

        title("V17 ROUTING REFERENCE");

        RoutingClosureValidator.Data v17 =
                RoutingClosureValidator.loadData();

        var reference =
                v17.finalResult();

        test(
                "Actual V17 routing reference verified",

                reference.integrityPassed()

                        && reference.connectedSinks() == 195

                        && reference.disconnectedSinks() == 50

                        && reference.totalSinks() == 245
        );

        // ======================================
        // PHASE 2: FIVE DESIGN LOGICAL STA
        // ======================================

        title("REAL HARDWARE LOGICAL TIMING ANALYSIS");

        String[] modules = {

                "simple_and",

                "half_adder",

                "full_adder",

                "ripple_carry_adder",

                "alu_4bit"
        };

        int[] expectedOutputs = {
                1, 2, 2, 5, 7
        };

        int[] expectedArcs = {
                5, 10, 22, 85, 483
        };

        Map<String, Result> logicalResults =
                new LinkedHashMap<>();

        List<Result> allResults =
                new ArrayList<>();

        for (int i = 0;
                i < modules.length;
                i++) {

            String module =
                    modules[i];

            TimingGraph graph;

            WireDelayEstimator.Result wire;

            if (module.equals("alu_4bit")) {

                graph = TimingGraph.build(

                        v17.access().getNetlist(),

                        library,

                        reference.connectedPins()
                );

                wire = WireDelayEstimator.estimate(

                        graph,

                        v17.finalPaths()
                );

            } else {

                var design =
                        new YosysNetlistImporter()
                                .importNetlist(

                                        ROOT.resolve(
                                                module
                                                + ".json"
                                        )
                                );

                graph = TimingGraph.build(

                        PhysicalNetlistBuilder.build(
                                design
                        ),

                        library
                );

                wire =
                        WireDelayEstimator.estimate(
                                graph
                        );
            }

            Result result = analyze(

                    wire,

                    Mode.LOGICAL_ESTIMATE,

                    budget
            );

            logicalResults.put(
                    module,
                    result
            );

            allResults.add(result);

            test(
                    module + " output endpoint inventory",

                    result.endpoints().size()
                            == expectedOutputs[i]
            );

            test(
                    module + " logical timing coverage",

                    result.hasCompleteEndpointTiming()

                            && result.unavailableNodeCount()
                            == 0
            );

            test(
                    module + " all logical arc delays modeled",

                    result.arcDelays().size()
                            == expectedArcs[i]

                            && result.missingArcCount() == 0
            );

            test(
                    module + " independent timing recurrence",

                    verifyRecurrence(result)
            );

            test(
                    module + " critical path independently verified",

                    verifyCriticalPath(result)
            );

            test(
                    module + " frequency and slack accounting",

                    Double.isFinite(
                            result.estimatedFrequencyGHz()
                    )

                            && close(

                                    result.worstOutputSlackPs(),

                                    result.budgetPs()

                                    - result.maximumDelayPs()
                            )
            );

            printResult(result);
        }

        // ======================================
        // PHASE 3: SYNTHETIC STA REGRESSION
        // ======================================

        title("TIMING EQUATION REGRESSION TESTS");

        Result simple =
                logicalResults.get("simple_and");

        TimingGraph simpleGraph =
                simple.graph();

        double manualDelay =

                Double.NEGATIVE_INFINITY;

        for (PinKey input :

                simpleGraph.getPrimaryInputs()) {

            for (TimingGraph.Arc first :

                    simpleGraph.getOutgoing(input)) {

                for (TimingGraph.Arc second :

                        simpleGraph.getOutgoing(
                                first.to()
                        )) {

                    for (TimingGraph.Arc third :

                            simpleGraph.getOutgoing(
                                    second.to()
                            )) {

                        if (simpleGraph
                                .getPrimaryOutputs()
                                .contains(third.to())) {

                            double pathDelay =

                                    simple.arcDelays()
                                            .get(first)

                                    + simple.arcDelays()
                                            .get(second)

                                    + simple.arcDelays()
                                            .get(third);

                            manualDelay = Math.max(

                                    manualDelay,

                                    pathDelay
                            );
                        }
                    }
                }
            }
        }

        test(
                "Simple AND manually calculated critical delay",

                close(

                        manualDelay,

                        simple.maximumDelayPs()
                )
        );

        test(
                "Primary inputs begin at zero arrival time",

                simpleGraph.getPrimaryInputs()

                        .stream()

                        .allMatch(

                                key -> close(

                                        simple.getNodeTiming(key)
                                                .arrivalPs(),

                                        0.0
                                )
                        )
        );

        Result tightBudget = analyze(

                simple.wireResult(),

                Mode.LOGICAL_ESTIMATE,

                simple.maximumDelayPs() - 1.0
        );

        test(
                "Artificial timing violation correctly detected",

                tightBudget.violatingEndpointCount() == 1

                        && close(

                                tightBudget
                                        .worstNegativeSlackPs(),

                                -1.0
                        )

                        && close(

                                tightBudget
                                        .totalNegativeSlackPs(),

                                -1.0
                        )

                        && tightBudget.status()
                                .equals(
                                        "MODELED_BUDGET_VIOLATED"
                                )
        );

        boolean rejected = false;

        try {

            analyze(

                    simple.wireResult(),

                    Mode.ROUTED_STRICT,

                    budget
            );

        } catch (IllegalArgumentException exception) {

            rejected = true;
        }

        test(
                "Strict STA rejects unverified routing geometry",

                rejected
        );

        // ======================================
        // PHASE 4: ACTUAL ALU STRICT ROUTED STA
        // ======================================

        title("ALU STRICT ROUTED TIMING ANALYSIS");

        Result aluLogical =
                logicalResults.get("alu_4bit");

        Result aluStrict = analyze(

                aluLogical.wireResult(),

                Mode.ROUTED_STRICT,

                budget
        );

        allResults.add(aluStrict);

        test(
                "Actual ALU routed and open sink inventory",

                aluStrict.wireResult()
                        .routedArcCount() == 195

                        && aluStrict.wireResult()
                                .missingRoutedArcCount() == 50
        );

        test(
                "50 missing physical arc delays preserved",

                aluStrict.missingArcCount()
                        == 50
        );

        boolean statusesMatched = true;

        for (TimingGraph.Arc arc :

                aluStrict.graph().getArcs()) {

            if (arc.isNetArc()) {

                boolean expectedAvailable =

                        arc.routeStatus()

                        == TimingGraph.RouteStatus
                                .CONNECTED_IN_V17;

                boolean actualAvailable =

                        Double.isFinite(

                                aluStrict.arcDelays()
                                        .get(arc)
                        );

                if (expectedAvailable
                        != actualAvailable) {

                    statusesMatched = false;
                }
            }
        }

        test(
                "Strict delay availability matches V17 routes",

                statusesMatched
        );

        test(
                "Incomplete dependencies propagate correctly",

                verifyRecurrence(aluStrict)
        );

        test(
                "Available strict critical path validated",

                verifyCriticalPath(aluStrict)
        );

        test(
                "All seven ALU output endpoints accounted for",

                aluStrict.availableEndpointCount()

                + aluStrict.unavailableEndpointCount()

                == 7
        );

        test(
                "Physical timing incompleteness correctly reported",

                aluStrict.status().equals(

                        "INCOMPLETE_PHYSICAL_TIMING"
                )
        );

        test(
                "Incomplete physical design frequency unavailable",

                Double.isNaN(

                        aluStrict.estimatedFrequencyGHz()
                )
        );

        printResult(aluStrict);

        // ======================================
        // PHASE 5: ALU CRITICAL PATH DISPLAY
        // ======================================

        title("ALU LOGICAL CRITICAL PATH");

        CriticalPath critical =
                aluLogical.criticalPath()
                        .orElseThrow();

        System.out.println(
                "Start: "

                + aluLogical.graph()

                        .getNode(critical.start())

                        .name()
        );

        System.out.println(
                "End: "

                + aluLogical.graph()

                        .getNode(critical.end())

                        .name()
        );

        System.out.printf(

                "Total critical path delay: %.6f ps%n",

                critical.totalDelayPs()
        );

        System.out.printf(

                "Cell delay contribution: %.6f ps%n",

                critical.cellDelayPs()
        );

        System.out.printf(

                "Wire delay contribution: %.6f ps%n",

                critical.wireDelayPs()
        );

        int number = 0;

        for (PathStep step :

                critical.steps()) {

            number++;

            String from =
                    aluLogical.graph()

                            .getNode(step.arc().from())

                            .name();

            String to =
                    aluLogical.graph()

                            .getNode(step.arc().to())

                            .name();

            System.out.printf(

                    "%02d | %-4s | %s -> %s"
                    + " | Delay=%.4f ps"
                    + " | Total=%.4f ps%n",

                    number,

                    step.arc().type(),

                    from,

                    to,

                    step.delayPs(),

                    step.cumulativeDelayPs()
            );
        }

        // ======================================
        // PHASE 6: FINAL REPORT
        // ======================================

        int totalLogicalEndpoints =
                logicalResults.values()

                        .stream()

                        .mapToInt(
                                Result::availableEndpointCount
                        )

                        .sum();

        StringBuilder summary =
                new StringBuilder();

        summary.append(

                """
                ==========================================
                SILICONROUTE V18 - STATIC TIMING REPORT
                ==========================================

                ANALYSIS SCOPE

                Educational combinational timing analysis.
                Logic delays use illustrative cell models.
                Net delays use simplified RC estimates.
                Timing budget is an assumed input-output budget.

                """
        );

        summary.append(
                "Reference timing budget: "

                + display(budget)

                + " ps\n"
        );

        summary.append(
                "Real hardware designs: 5\n"

                + "Logical timing endpoints: "

                + totalLogicalEndpoints

                + "\n"
        );

        summary.append(
                "\nLOGICAL TIMING BENCHMARK\n"

                + "------------------------------------------\n"
        );

        for (Result result :

                logicalResults.values()) {

            summary.append(

                    String.format(

                            Locale.US,

                            "%-24s Delay=%10.4f ps"
                            + " | Slack=%10.4f ps"
                            + " | Freq=%10.4f GHz%n",

                            result.moduleName(),

                            result.maximumDelayPs(),

                            result.worstOutputSlackPs(),

                            result.estimatedFrequencyGHz()
                    )
            );
        }

        summary.append(
                "\nALU LOGICAL TIMING RESULT\n"

                + "------------------------------------------\n"

                + "Physical gates: 119\n"

                + "Electrical nets: 130\n"

                + "Timing nodes: 375\n"

                + "Total timing arcs: 483\n"

                + "Output timing endpoints: 7\n"

                + "Critical path delay: "

                + display(
                        aluLogical.maximumDelayPs()
                )

                + " ps\n"

                + "Critical path cell delay: "

                + display(
                        critical.cellDelayPs()
                )

                + " ps\n"

                + "Critical path wire delay: "

                + display(
                        critical.wireDelayPs()
                )

                + " ps\n"

                + "Critical path cell arcs: "

                + critical.cellArcCount()

                + "\n"

                + "Critical path net arcs: "

                + critical.netArcCount()

                + "\n"

                + "Worst output slack: "

                + display(
                        aluLogical.worstOutputSlackPs()
                )

                + " ps\n"

                + "WNS: "

                + display(
                        aluLogical.worstNegativeSlackPs()
                )

                + " ps\n"

                + "TNS: "

                + display(
                        aluLogical.totalNegativeSlackPs()
                )

                + " ps\n"

                + "Estimated reciprocal-delay frequency: "

                + display(
                        aluLogical.estimatedFrequencyGHz()
                )

                + " GHz\n"

                + "Logical status: "

                + aluLogical.status()

                + "\n"
        );

        summary.append(
                "\nALU STRICT ROUTED TIMING RESULT\n"

                + "------------------------------------------\n"

                + "V17 routing connectivity: 79.5918%\n"

                + "Physically connected sink paths: 195\n"

                + "Missing physical sink paths: 50\n"

                + "Strict available output endpoints: "

                + aluStrict.availableEndpointCount()

                + "\n"

                + "Strict unavailable output endpoints: "

                + aluStrict.unavailableEndpointCount()

                + "\n"

                + "Strict available maximum delay: "

                + display(
                        aluStrict.maximumDelayPs()
                )

                + "\n"

                + "Strict unavailable timing nodes: "

                + aluStrict.unavailableNodeCount()

                + "\n"

                + "Strict missing arc delays: "

                + aluStrict.missingArcCount()

                + "\n"

                + "Complete physical design frequency: "

                + display(
                        aluStrict.estimatedFrequencyGHz()
                )

                + "\n"

                + "Physical timing status: "

                + aluStrict.status()

                + "\n"
        );

        summary.append(
                "\nFINAL VALIDATION\n"

                + "------------------------------------------\n"

                + "Arrival recurrence: VERIFIED\n"

                + "Required-time recurrence: VERIFIED\n"

                + "Slack accounting: VERIFIED\n"

                + "Critical path reconstruction: VERIFIED\n"

                + "Incomplete physical dependencies: VERIFIED\n"

                + "V17 routing modification: NOT PERFORMED\n"

                + "Technology-specific sign-off: NOT PERFORMED\n"

                + "Setup and hold analysis: NOT PERFORMED\n"

                + "Clock tree timing: NOT PERFORMED\n"

                + "Logical timing estimates are not measured timing.\n"

                + "Incomplete routes prevent physical timing closure.\n"
        );

        summary.append(

                "\nPassed tests: "

                + passedTests

                + "\nFailed tests: 0\n"
        );

        double elapsed =

                (System.nanoTime() - started)

                / 1_000_000.0;

        summary.append(
                "Execution time: "

                + display(elapsed)

                + " ms\n"
        );

        System.out.println();

        System.out.println(summary);

        // ======================================
        // PHASE 7: CSV EXPORT
        // ======================================

        title("STATIC TIMING REPORT EXPORT");

        Files.createDirectories(OUTPUT);

        List<Result> aluResults = List.of(

                aluLogical,

                aluStrict
        );

        Map<String, String> reports =
                new LinkedHashMap<>();

        reports.put(

                "sta_summary.txt",

                summary.toString()
        );

        reports.put(

                "sta_design_comparison.csv",

                designCSV(allResults)
        );

        reports.put(

                "sta_endpoint_results.csv",

                endpointCSV(allResults)
        );

        reports.put(

                "alu_sta_node_results.csv",

                nodeCSV(aluResults)
        );

        reports.put(

                "sta_critical_paths.csv",

                criticalPathCSV(allResults)
        );

        reports.put(

                "alu_sta_arc_delays.csv",

                arcCSV(aluResults)
        );

        for (var entry : reports.entrySet()) {

            Files.writeString(

                    OUTPUT.resolve(
                            entry.getKey()
                    ),

                    entry.getValue()
            );

            System.out.println(
                    "EXPORTED: " + entry.getKey()
            );
        }

        // ======================================
        // FINAL TEST REPORT
        // ======================================

        title("FINAL STATIC TIMING VERIFICATION");

        System.out.println(
                "ALL " + passedTests
                + " STATIC TIMING TESTS PASSED!"
        );

        System.out.println(
                "ALL FIVE REAL HARDWARE DESIGNS ANALYZED!"
        );

        System.out.println(
                totalLogicalEndpoints
                + " LOGICAL OUTPUT TIMING ENDPOINTS!"
        );

        System.out.println(
                "ALU LOGICAL TIMING GRAPH: VERIFIED"
        );

        System.out.println(
                "CRITICAL PATH ANALYSIS: VERIFIED"
        );

        System.out.println(
                "ARRIVAL AND REQUIRED TIMES: VERIFIED"
        );

        System.out.println(
                "WNS AND TNS ACCOUNTING: VERIFIED"
        );

        System.out.println(
                "ACTUAL V17 CONNECTIVITY: 79.5918%"
        );

        System.out.println(
                "50 OPEN CONNECTIONS: PRESERVED"
        );

        System.out.println(
                "PHYSICAL TIMING STATUS: "

                + aluStrict.status()
        );

        System.out.println(
                "FINAL REPORTS EXPORTED: "

                + reports.size()
        );

        System.out.println();

        System.out.println(
                "DAY 19 STEP 4 COMPLETE!"
        );

        System.out.println();

        System.out.println(
                "NEXT: PowerEstimator.java"
        );

        System.out.println(
                "=========================================="
        );
    }
}