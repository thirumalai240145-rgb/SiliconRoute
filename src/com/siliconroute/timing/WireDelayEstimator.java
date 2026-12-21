package com.siliconroute.timing;

import java.nio.file.Files;
import java.nio.file.Path;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Set;

import com.siliconroute.eda.YosysCell.BitRef;
import com.siliconroute.eda.YosysNetlistImporter;

import com.siliconroute.realrouting.PhysicalNetlistBuilder;
import com.siliconroute.realrouting.RoutingPin.GridPoint;
import com.siliconroute.realrouting.RoutingPin.PinKey;

import com.siliconroute.closure.RoutingClosureValidator;

public final class WireDelayEstimator {

    private static final Path ROOT = Path.of(
            System.getProperty("user.home"),
            "Documents",
            "SiliconRoute_EDA"
    );

    private static final Path OUTPUT =
            ROOT.resolve("wire_delay_reports");

    // Assumed external output load.

    private static final double OUTPUT_LOAD_FF = 2.0;

    private static int passedTests = 0;

    private WireDelayEstimator() {
    }

    // ==========================================
    // UNDIRECTED ROUTING EDGE
    // ==========================================

    public record Edge(
            GridPoint first,
            GridPoint second
    ) {

        public Edge {

            if (first == null || second == null) {

                throw new IllegalArgumentException(
                        "Null routing point"
                );
            }

            int distance =

                    Math.abs(first.x() - second.x())

                    + Math.abs(first.y() - second.y())

                    + Math.abs(first.layer()
                            - second.layer());

            if (distance != 1) {

                throw new IllegalArgumentException(
                        "Illegal routing edge"
                );
            }

            if (compare(first, second) > 0) {

                GridPoint temporary = first;

                first = second;

                second = temporary;
            }
        }

        public boolean isVia() {

            return first.layer() != second.layer();
        }
    }

    private static int compare(
            GridPoint first,
            GridPoint second
    ) {

        int result = Integer.compare(
                first.layer(),
                second.layer()
        );

        if (result != 0) {

            return result;
        }

        result = Integer.compare(
                first.x(),
                second.x()
        );

        if (result != 0) {

            return result;
        }

        return Integer.compare(
                first.y(),
                second.y()
        );
    }

    // ==========================================
    // ROUTING PATH METRIC
    // ==========================================

    public record PathMetric(

            int wireLength,

            int vias

    ) {

        public PathMetric {

            if (wireLength < 0 || vias < 0) {

                throw new IllegalArgumentException(
                        "Negative routing metric"
                );
            }
        }

        public PathMetric extend(Edge edge) {

            return edge.isVia()

                    ? new PathMetric(
                            wireLength,
                            vias + 1
                    )

                    : new PathMetric(
                            wireLength + 1,
                            vias
                    );
        }
    }

    private record Visit(

            GridPoint point,

            PathMetric metric,

            double resistance

    ) {
    }

    // ==========================================
    // ROUTING NETWORK
    // ==========================================

    public static final class RouteNetwork {

        private final Set<Edge> edges;

        private final Map<GridPoint, Set<GridPoint>>
                neighbors;

        public RouteNetwork(
                List<List<GridPoint>> paths
        ) {

            Set<Edge> uniqueEdges =
                    new LinkedHashSet<>();

            Map<GridPoint, Set<GridPoint>> adjacency =
                    new LinkedHashMap<>();

            for (List<GridPoint> path : paths) {

                for (GridPoint point : path) {

                    adjacency.computeIfAbsent(
                            point,
                            ignored -> new LinkedHashSet<>()
                    );
                }

                for (int i = 1; i < path.size(); i++) {

                    GridPoint first =
                            path.get(i - 1);

                    GridPoint second =
                            path.get(i);

                    Edge edge = new Edge(
                            first,
                            second
                    );

                    uniqueEdges.add(edge);

                    adjacency.get(first).add(second);

                    adjacency.get(second).add(first);
                }
            }

            this.edges =
                    Collections.unmodifiableSet(
                            uniqueEdges
                    );

            Map<GridPoint, Set<GridPoint>> immutable =
                    new LinkedHashMap<>();

            for (var entry : adjacency.entrySet()) {

                immutable.put(

                        entry.getKey(),

                        Collections.unmodifiableSet(
                                new LinkedHashSet<>(
                                        entry.getValue()
                                )
                        )
                );
            }

            this.neighbors =
                    Collections.unmodifiableMap(
                            immutable
                    );
        }

        public Set<Edge> getEdges() {

            return edges;
        }

        public int wireLength() {

            return (int) edges.stream()

                    .filter(edge -> !edge.isVia())

                    .count();
        }

        public int vias() {

            return (int) edges.stream()

                    .filter(Edge::isVia)

                    .count();
        }

        public int nodeCount() {

            return neighbors.size();
        }

        // ======================================
        // MINIMUM RESISTANCE PATH SEARCH
        // ======================================

        public Map<GridPoint, PathMetric> search(

                GridPoint source,

                TimingLibrary library

        ) {

            Map<GridPoint, PathMetric> best =
                    new HashMap<>();

            Map<GridPoint, Double> distances =
                    new HashMap<>();

            PriorityQueue<Visit> queue =
                    new PriorityQueue<>(

                            Comparator.comparingDouble(
                                    Visit::resistance
                            )

                            .thenComparing(
                                    Visit::point,
                                    WireDelayEstimator::compare
                            )
                    );

            PathMetric start =
                    new PathMetric(0, 0);

            best.put(source, start);

            distances.put(source, 0.0);

            queue.add(
                    new Visit(
                            source,
                            start,
                            0
                    )
            );

            while (!queue.isEmpty()) {

                Visit current = queue.poll();

                if (!current.metric().equals(
                        best.get(current.point())
                )) {

                    continue;
                }

                for (GridPoint next :
                        neighbors.getOrDefault(
                                current.point(),
                                Set.of()
                        )) {

                    Edge edge = new Edge(
                            current.point(),
                            next
                    );

                    PathMetric candidate =
                            current.metric().extend(edge);

                    double resistance =

                            library.wireResistanceOhms(

                                    candidate.wireLength(),

                                    candidate.vias()
                            );

                    double existing =
                            distances.getOrDefault(

                                    next,

                                    Double.POSITIVE_INFINITY
                            );

                    if (resistance < existing) {

                        distances.put(
                                next,
                                resistance
                        );

                        best.put(
                                next,
                                candidate
                        );

                        queue.add(
                                new Visit(

                                        next,

                                        candidate,

                                        resistance
                                )
                        );
                    }
                }
            }

            return Collections.unmodifiableMap(best);
        }
    }

    // ==========================================
    // PER-SINK DELAY ESTIMATION
    // ==========================================

    public record ArcEstimate(

            TimingGraph.Arc arc,

            double receiverLoadFf,

            int estimatedWireLength,

            int estimatedVias,

            double estimatedResistanceOhms,

            double estimatedCapacitanceFf,

            double estimatedDelayPs,

            int routedWireLength,

            int routedVias,

            double routedResistanceOhms,

            double routedCapacitanceFf,

            double routedDelayPs

    ) {

        public boolean hasRoutedDelay() {

            return Double.isFinite(routedDelayPs);
        }

        public double routedToEstimatedDelayRatio() {

            if (!hasRoutedDelay()

                    || estimatedDelayPs <= 0) {

                return Double.NaN;
            }

            return routedDelayPs / estimatedDelayPs;
        }
    }

    // ==========================================
    // WHOLE-NET LOAD ESTIMATION
    // ==========================================

    public record NetEstimate(

            BitRef bit,

            String netName,

            int sinkCount,

            int connectedSinks,

            int routedWireLength,

            int routedVias,

            double totalReceiverLoadFf,

            double connectedReceiverLoadFf,

            double estimatedWireCapacitanceFf,

            double routedWireCapacitanceFf,

            boolean physicalStatusKnown

    ) {

        public double estimatedDriverLoadFf() {

            return totalReceiverLoadFf
                    + estimatedWireCapacitanceFf;
        }

        public double routedDriverLoadFf() {

            if (!physicalStatusKnown) {

                return Double.NaN;
            }

            return connectedReceiverLoadFf
                    + routedWireCapacitanceFf;
        }
    }

    // ==========================================
    // IMMUTABLE ESTIMATION RESULT
    // ==========================================

    public record Result(

            TimingGraph graph,

            Map<TimingGraph.Arc, ArcEstimate>
                    arcEstimates,

            Map<BitRef, NetEstimate>
                    netEstimates,

            double elapsedMilliseconds

    ) {

        public Result {

            arcEstimates =
                    Collections.unmodifiableMap(
                            new LinkedHashMap<>(
                                    arcEstimates
                            )
                    );

            netEstimates =
                    Collections.unmodifiableMap(
                            new LinkedHashMap<>(
                                    netEstimates
                            )
                    );
        }

        public ArcEstimate getArcEstimate(
                TimingGraph.Arc arc
        ) {

            ArcEstimate estimate =
                    arcEstimates.get(arc);

            if (estimate == null) {

                throw new IllegalArgumentException(
                        "No delay model for this arc"
                );
            }

            return estimate;
        }

        public NetEstimate getNetEstimate(
                BitRef bit
        ) {

            NetEstimate estimate =
                    netEstimates.get(bit);

            if (estimate == null) {

                throw new IllegalArgumentException(
                        "Unknown net: " + bit
                );
            }

            return estimate;
        }

        public long routedArcCount() {

            return arcEstimates.values().stream()

                    .filter(ArcEstimate::hasRoutedDelay)

                    .count();
        }

        public long missingRoutedArcCount() {

            return arcEstimates.size()
                    - routedArcCount();
        }

        public long totalRoutedWireLength() {

            return netEstimates.values().stream()

                    .filter(NetEstimate::physicalStatusKnown)

                    .mapToLong(
                            NetEstimate::routedWireLength
                    )

                    .sum();
        }

        public long totalRoutedVias() {

            return netEstimates.values().stream()

                    .filter(NetEstimate::physicalStatusKnown)

                    .mapToLong(
                            NetEstimate::routedVias
                    )

                    .sum();
        }

        public double totalRoutedCapacitanceFf() {

            return netEstimates.values().stream()

                    .filter(NetEstimate::physicalStatusKnown)

                    .mapToDouble(
                            NetEstimate::routedWireCapacitanceFf
                    )

                    .sum();
        }

        public double maximumEstimatedDelayPs() {

            return arcEstimates.values().stream()

                    .mapToDouble(
                            ArcEstimate::estimatedDelayPs
                    )

                    .max()

                    .orElse(0);
        }

        public double maximumRoutedDelayPs() {

            return arcEstimates.values().stream()

                    .filter(ArcEstimate::hasRoutedDelay)

                    .mapToDouble(
                            ArcEstimate::routedDelayPs
                    )

                    .max()

                    .orElse(Double.NaN);
        }

        public double averageRoutedDelayPs() {

            return arcEstimates.values().stream()

                    .filter(ArcEstimate::hasRoutedDelay)

                    .mapToDouble(
                            ArcEstimate::routedDelayPs
                    )

                    .average()

                    .orElse(Double.NaN);
        }
    }

    // ==========================================
    // RECEIVER LOAD
    // ==========================================

    public static double receiverLoadFf(

            TimingGraph graph,

            PinKey sink

    ) {

        TimingGraph.Node node =
                graph.getNode(sink);

        if (node.type()
                == TimingGraph.NodeType.PRIMARY_OUTPUT) {

            return OUTPUT_LOAD_FF;
        }

        if (node.type()
                == TimingGraph.NodeType.CELL_INPUT) {

            return graph.getLibrary()

                    .getModel(node.gateType())

                    .inputCapacitanceFf();
        }

        throw new IllegalArgumentException(
                "Node is not a timing receiver"
        );
    }

    // ==========================================
    // MANHATTAN GEOMETRY ESTIMATE
    // ==========================================

    public static PathMetric estimateGeometry(

            GridPoint driver,

            GridPoint sink

    ) {

        int wire =

                Math.abs(driver.x() - sink.x())

                + Math.abs(driver.y() - sink.y());

        int vias = Math.abs(
                driver.layer()
                - sink.layer()
        );

        return new PathMetric(
                wire,
                vias
        );
    }

    // ==========================================
    // LOGICAL ESTIMATION
    // ==========================================

    public static Result estimate(
            TimingGraph graph
    ) {

        return estimate(
                graph,
                null
        );
    }

    // ==========================================
    // ACTUAL ROUTING GEOMETRY ESTIMATION
    // ==========================================

    public static Result estimate(

            TimingGraph graph,

            Map<BitRef, List<List<GridPoint>>> routedPaths

    ) {

        long started = System.nanoTime();

        TimingLibrary library =
                graph.getLibrary();

        boolean physicalKnown =
                routedPaths != null;

        if (physicalKnown
                != graph.isPhysicalStatusKnown()) {

            throw new IllegalArgumentException(
                    "Physical timing data mismatch"
            );
        }

        Map<PinKey, TimingGraph.Arc> arcsBySink =
                new LinkedHashMap<>();

        for (TimingGraph.Arc arc :
                graph.getArcs()) {

            if (arc.isNetArc()) {

                if (arcsBySink.putIfAbsent(
                        arc.to(),
                        arc
                ) != null) {

                    throw new IllegalArgumentException(
                            "Duplicate sink timing arc"
                    );
                }
            }
        }

        Map<TimingGraph.Arc, ArcEstimate> arcResults =
                new LinkedHashMap<>();

        Map<BitRef, NetEstimate> netResults =
                new LinkedHashMap<>();

        if (physicalKnown

                && !graph.getNetlist()
                        .getNetIndex()
                        .keySet()
                        .containsAll(
                                routedPaths.keySet()
                        )) {

            throw new IllegalArgumentException(
                    "Unknown electrical route net"
            );
        }

        for (var net :
                graph.getNetlist().getNets()) {

            BitRef bit = net.getBit();

            var driver =
                    net.getPrimaryDriver()
                            .orElseThrow();

            GridPoint driverLocation =
                    driver.getLocation();

            RouteNetwork network =
                    new RouteNetwork(

                            physicalKnown

                            ? routedPaths.getOrDefault(
                                    bit,
                                    List.of()
                            )

                            : List.of()
                    );

            Map<GridPoint, PathMetric> routedMetrics =
                    physicalKnown

                    ? network.search(
                            driverLocation,
                            library
                    )

                    : Map.of();

            int connectedCount = 0;

            double totalLoad = 0;

            double connectedLoad = 0;

            double estimatedWireCap = 0;

            for (var sink : net.getSinks()) {

                TimingGraph.Arc arc =
                        arcsBySink.get(sink.getKey());

                if (arc == null

                        || !arc.from().equals(
                                driver.getKey()
                        )

                        || !bit.equals(arc.bit())) {

                    throw new IllegalArgumentException(
                            "Electrical timing arc mismatch"
                    );
                }

                double load =
                        receiverLoadFf(

                                graph,

                                sink.getKey()
                        );

                totalLoad += load;

                PathMetric fallback =
                        estimateGeometry(

                                driverLocation,

                                sink.getLocation()
                        );

                double fallbackResistance =
                        library.wireResistanceOhms(

                                fallback.wireLength(),

                                fallback.vias()
                        );

                double fallbackCapacitance =
                        library.wireCapacitanceFf(

                                fallback.wireLength(),

                                fallback.vias()
                        );

                double fallbackDelay =
                        library.wireDelayPs(

                                fallback.wireLength(),

                                fallback.vias(),

                                load
                        );

                estimatedWireCap +=
                        fallbackCapacitance;

                PathMetric actual =
                        routedMetrics.get(
                                sink.getLocation()
                        );

                int actualWire = -1;

                int actualVias = -1;

                double actualResistance =
                        Double.NaN;

                double actualCapacitance =
                        Double.NaN;

                double actualDelay =
                        Double.NaN;

                if (physicalKnown) {

                    boolean expectedConnected =

                            arc.routeStatus()

                            == TimingGraph.RouteStatus
                                    .CONNECTED_IN_V17;

                    boolean found =
                            actual != null;

                    if (expectedConnected != found) {

                        throw new IllegalStateException(

                                "Independent route reachability"
                                + " mismatch: "

                                + sink.getDisplayName()
                        );
                    }

                    if (found) {

                        connectedCount++;

                        connectedLoad += load;

                        actualWire =
                                actual.wireLength();

                        actualVias =
                                actual.vias();

                        actualResistance =
                                library.wireResistanceOhms(

                                        actualWire,

                                        actualVias
                                );

                        actualCapacitance =
                                library.wireCapacitanceFf(

                                        actualWire,

                                        actualVias
                                );

                        actualDelay =
                                library.wireDelayPs(

                                        actualWire,

                                        actualVias,

                                        load
                                );
                    }
                }

                ArcEstimate estimate =
                        new ArcEstimate(

                                arc,

                                load,

                                fallback.wireLength(),

                                fallback.vias(),

                                fallbackResistance,

                                fallbackCapacitance,

                                fallbackDelay,

                                actualWire,

                                actualVias,

                                actualResistance,

                                actualCapacitance,

                                actualDelay
                        );

                arcResults.put(
                        arc,
                        estimate
                );
            }

            int wireLength =
                    physicalKnown

                    ? network.wireLength()

                    : -1;

            int vias =

                    physicalKnown

                    ? network.vias()

                    : -1;

            double routedWireCap =

                    physicalKnown

                    ? library.wireCapacitanceFf(
                            wireLength,
                            vias
                    )

                    : Double.NaN;

            netResults.put(

                    bit,

                    new NetEstimate(

                            bit,

                            net.getName(),

                            net.getSinks().size(),

                            physicalKnown
                                    ? connectedCount
                                    : -1,

                            wireLength,

                            vias,

                            totalLoad,

                            physicalKnown
                                    ? connectedLoad
                                    : Double.NaN,

                            estimatedWireCap,

                            routedWireCap,

                            physicalKnown
                    )
            );
        }

        double elapsed =
                (System.nanoTime() - started)
                        / 1_000_000.0;

        return new Result(

                graph,

                arcResults,

                netResults,

                elapsed
        );
    }

    // ==========================================
    // TEST AND EXPORT UTILITIES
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

    private static boolean close(
            double first,
            double second
    ) {

        return Math.abs(first - second)
                < 0.000001;
    }

    private static String decimal(double value) {

        if (!Double.isFinite(value)) {

            return "";
        }

        return String.format(

                Locale.US,

                "%.6f",

                value
        );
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
    // SYNTHETIC RC TESTS
    // ==========================================

    private static void syntheticTests(
            TimingLibrary library
    ) {

        test(
                "Zero length wire delay",

                close(
                        library.wireDelayPs(0, 0, 2),
                        0
                )
        );

        test(
                "Wire and via capacitance equation",

                close(

                        library.wireCapacitanceFf(10, 2),

                        2.3
                )
        );

        test(
                "Wire and via resistance equation",

                close(

                        library.wireResistanceOhms(10, 2),

                        90.0
                )
        );

        test(
                "Simplified RC delay equation",

                close(

                        library.wireDelayPs(10, 2, 2),

                        0.2835
                )
        );

        GridPoint p0 =
                new GridPoint(0, 0, 0);

        GridPoint p1 =
                new GridPoint(1, 0, 0);

        GridPoint p2 =
                new GridPoint(1, 1, 0);

        GridPoint p3 =
                new GridPoint(1, 1, 1);

        RouteNetwork network =
                new RouteNetwork(

                        List.of(

                                List.of(
                                        p0, p1, p2, p3
                                ),

                                List.of(
                                        p2, p1, p0
                                )
                        )
                );

        test(
                "Duplicate routing edges counted once",

                network.getEdges().size() == 3

                        && network.wireLength() == 2

                        && network.vias() == 1
        );

        Map<GridPoint, PathMetric> paths =
                network.search(
                        p0,
                        library
                );

        test(
                "Minimum resistance path verified",

                paths.get(p3).equals(
                        new PathMetric(2, 1)
                )
        );

        test(
                "Disconnected path is not invented",

                !paths.containsKey(
                        new GridPoint(5, 5, 0)
                )
        );
    }

    // ==========================================
    // CSV REPORT GENERATION
    // ==========================================

    private static String arcCSV(Result result) {

        StringBuilder csv =
                new StringBuilder();

        csv.append(
                "Electrical_Bit,From_Pin,To_Pin,"
                + "Route_Status,Receiver_Load_fF,"
                + "Estimated_Wire_Length,Estimated_Vias,"
                + "Estimated_Resistance_Ohms,"
                + "Estimated_Capacitance_fF,"
                + "Estimated_Delay_ps,"
                + "Routed_Wire_Length,Routed_Vias,"
                + "Routed_Resistance_Ohms,"
                + "Routed_Capacitance_fF,"
                + "Routed_Delay_ps\n"
        );

        for (ArcEstimate e :
                result.arcEstimates().values()) {

            csv.append(quote(e.arc().bit())).append(',')
                    .append(quote(e.arc().from())).append(',')
                    .append(quote(e.arc().to())).append(',')
                    .append(e.arc().routeStatus()).append(',')
                    .append(decimal(e.receiverLoadFf())).append(',')
                    .append(e.estimatedWireLength()).append(',')
                    .append(e.estimatedVias()).append(',')
                    .append(decimal(
                            e.estimatedResistanceOhms()
                    )).append(',')
                    .append(decimal(
                            e.estimatedCapacitanceFf()
                    )).append(',')
                    .append(decimal(
                            e.estimatedDelayPs()
                    )).append(',')
                    .append(

                            e.hasRoutedDelay()

                            ? Integer.toString(
                                    e.routedWireLength()
                            )

                            : ""

                    ).append(',')
                    .append(

                            e.hasRoutedDelay()

                            ? Integer.toString(
                                    e.routedVias()
                            )

                            : ""

                    ).append(',')
                    .append(decimal(
                            e.routedResistanceOhms()
                    )).append(',')
                    .append(decimal(
                            e.routedCapacitanceFf()
                    )).append(',')
                    .append(decimal(
                            e.routedDelayPs()
                    )).append('\n');
        }

        return csv.toString();
    }

    private static String netCSV(Result result) {

        StringBuilder csv =
                new StringBuilder();

        csv.append(
                "Electrical_Bit,Net,Sinks,Connected_Sinks,"
                + "Routed_Wire_Length,Routed_Vias,"
                + "Total_Receiver_Load_fF,"
                + "Connected_Receiver_Load_fF,"
                + "Estimated_Wire_Capacitance_fF,"
                + "Routed_Wire_Capacitance_fF,"
                + "Estimated_Driver_Load_fF,"
                + "Routed_Driver_Load_fF\n"
        );

        for (NetEstimate e :
                result.netEstimates().values()) {

            csv.append(quote(e.bit())).append(',')
                    .append(quote(e.netName())).append(',')
                    .append(e.sinkCount()).append(',')
                    .append(e.connectedSinks()).append(',')
                    .append(e.routedWireLength()).append(',')
                    .append(e.routedVias()).append(',')
                    .append(decimal(
                            e.totalReceiverLoadFf()
                    )).append(',')
                    .append(decimal(
                            e.connectedReceiverLoadFf()
                    )).append(',')
                    .append(decimal(
                            e.estimatedWireCapacitanceFf()
                    )).append(',')
                    .append(decimal(
                            e.routedWireCapacitanceFf()
                    )).append(',')
                    .append(decimal(
                            e.estimatedDriverLoadFf()
                    )).append(',')
                    .append(decimal(
                            e.routedDriverLoadFf()
                    )).append('\n');
        }

        return csv.toString();
    }

    // ==========================================
    // MAIN VERIFICATION PROGRAM
    // ==========================================

    public static void main(String[] args)
            throws Exception {

        Locale.setDefault(Locale.US);

        passedTests = 0;

        long started = System.nanoTime();

        title(
                "SILICONROUTE V18 - WIRE DELAY ESTIMATOR"
        );

        System.out.println("DAY 19 - STEP 3");

        TimingLibrary library =
                TimingLibrary.defaults();

        // ======================================
        // PHASE 1: SYNTHETIC TESTS
        // ======================================

        title("SYNTHETIC RC MODEL VERIFICATION");

        syntheticTests(library);

        // ======================================
        // PHASE 2: LOAD V17 ROUTING
        // ======================================

        title("ACTUAL V17 ROUTING REFERENCE");

        RoutingClosureValidator.Data v17 =
                RoutingClosureValidator.loadData();

        var reference =
                v17.finalResult();

        test(
                "V17 routing integrity preserved",

                reference.integrityPassed()

                        && reference.connectedSinks() == 195

                        && reference.disconnectedSinks() == 50
        );

        // ======================================
        // PHASE 3: REAL DESIGN ANALYSIS
        // ======================================

        title("FIVE REAL HARDWARE DESIGNS");

        String[] modules = {

                "simple_and",

                "half_adder",

                "full_adder",

                "ripple_carry_adder",

                "alu_4bit"
        };

        int[] expectedNets = {

                3, 4, 8, 29, 130
        };

        int[] expectedArcs = {

                3, 6, 12, 45, 245
        };

        StringBuilder designCSV =
                new StringBuilder();

        designCSV.append(
                "Module,Electrical_Nets,Net_Arcs,"
                + "Routed_Arc_Delays,Unverified_Arc_Delays,"
                + "Max_Estimated_Delay_ps,"
                + "Max_Routed_Delay_ps,Elapsed_ms\n"
        );

        Map<String, Result> results =
                new LinkedHashMap<>();

        int combinedNets = 0;

        int combinedArcs = 0;

        for (int i = 0; i < modules.length; i++) {

            String module = modules[i];

            TimingGraph graph;

            Result result;

            if (module.equals("alu_4bit")) {

                graph = TimingGraph.build(

                        v17.access().getNetlist(),

                        library,

                        reference.connectedPins()
                );

                result = estimate(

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

                result = estimate(graph);
            }

            results.put(
                    module,
                    result
            );

            test(
                    module + " electrical net estimates",

                    result.netEstimates().size()

                            == expectedNets[i]
            );

            test(
                    module + " driver-to-sink arc estimates",

                    result.arcEstimates().size()

                            == expectedArcs[i]
            );

            test(
                    module + " valid fallback RC delays",

                    result.arcEstimates().values()
                            .stream()

                            .allMatch(

                                    e -> Double.isFinite(
                                            e.estimatedDelayPs()
                                    )

                                    && e.estimatedDelayPs() >= 0
                            )
            );

            test(
                    module + " driver load accounting",

                    result.netEstimates().values()
                            .stream()

                            .allMatch(

                                    e -> e.totalReceiverLoadFf()
                                            >= 0

                                    && e.estimatedDriverLoadFf()

                                            >= e.totalReceiverLoadFf()
                            )
            );

            combinedNets +=
                    result.netEstimates().size();

            combinedArcs +=
                    result.arcEstimates().size();

            System.out.printf(

                    "%s | Nets=%d | Arcs=%d"
                    + " | Routed delay models=%d"
                    + " | Time=%.3f ms%n",

                    module,

                    result.netEstimates().size(),

                    result.arcEstimates().size(),

                    result.routedArcCount(),

                    result.elapsedMilliseconds()
            );

            designCSV.append(module).append(',')
                    .append(result.netEstimates().size())
                    .append(',')
                    .append(result.arcEstimates().size())
                    .append(',')
                    .append(result.routedArcCount())
                    .append(',')
                    .append(result.missingRoutedArcCount())
                    .append(',')
                    .append(decimal(
                            result.maximumEstimatedDelayPs()
                    )).append(',')
                    .append(decimal(
                            result.maximumRoutedDelayPs()
                    )).append(',')
                    .append(decimal(
                            result.elapsedMilliseconds()
                    )).append('\n');
        }

        // ======================================
        // PHASE 4: COMBINED DESIGN VERIFICATION
        // ======================================

        title("COMBINED HARDWARE VERIFICATION");

        test(
                "All five hardware designs verified",

                results.size() == 5
        );

        test(
                "174 electrical net load estimates",

                combinedNets == 174
        );

        test(
                "311 driver-to-sink delay estimates",

                combinedArcs == 311
        );

        // ======================================
        // PHASE 5: ACTUAL ALU ROUTING AUDIT
        // ======================================

        title(
                "ACTUAL ALU ROUTED GEOMETRY AND RC ESTIMATION"
        );

        Result alu =
                results.get("alu_4bit");

        test(
                "130 ALU electrical nets modeled",

                alu.netEstimates().size() == 130
        );

        test(
                "245 ALU sink connections modeled",

                alu.arcEstimates().size() == 245
        );

        test(
                "195 actual routed path delay estimates",

                alu.routedArcCount() == 195
        );

        test(
                "50 open connections have no routed delay",

                alu.missingRoutedArcCount() == 50
        );

        test(
                "Actual unique wire length matched",

                alu.totalRoutedWireLength() == 5017

                        && alu.totalRoutedWireLength()
                        == reference.wireLength()
        );

        test(
                "Actual unique via count matched",

                alu.totalRoutedVias() == 686

                        && alu.totalRoutedVias()
                        == reference.vias()
        );

        test(
                "Unique routed wire capacitance accounted",

                close(

                        alu.totalRoutedCapacitanceFf(),

                        1106.3
                )
        );

        Set<PinKey> independentlyConnected =
                new LinkedHashSet<>();

        for (ArcEstimate e :
                alu.arcEstimates().values()) {

            if (e.hasRoutedDelay()) {

                independentlyConnected.add(
                        e.arc().to()
                );
            }
        }

        test(
                "Actual V17 connected sink identities matched",

                independentlyConnected.equals(
                        reference.connectedPins()
                )
        );

        test(
                "Open connection status explicitly preserved",

                alu.arcEstimates().values()

                        .stream()

                        .allMatch(

                                e -> e.hasRoutedDelay()

                                == (

                                        e.arc().routeStatus()

                                        == TimingGraph.RouteStatus
                                                .CONNECTED_IN_V17
                                )
                        )
        );

        // ======================================
        // PHASE 6: FINAL REPORT
        // ======================================

        double elapsed =

                (System.nanoTime() - started)

                        / 1_000_000.0;

        String summary = String.format(

                Locale.US,

                """
                ==========================================
                SILICONROUTE V18 - WIRE DELAY REPORT
                ==========================================

                TECHNOLOGY ASSUMPTIONS

                Wire resistance: %.4f ohms / layout unit
                Wire capacitance: %.4f fF / layout unit
                Via resistance: %.4f ohms
                Via capacitance: %.4f fF
                Assumed external output load: %.4f fF

                COMBINED DESIGN RESULTS

                Real hardware designs: %d
                Electrical net load estimates: %d
                Driver-to-sink delay estimates: %d

                ACTUAL ALU V17 GEOMETRY

                Electrical nets: 130
                Total sink connections: 245
                Actual routed sink paths: %d
                Open sink connections: %d

                Unique routed wire length: %d
                Unique routed vias: %d
                Modeled routed wire capacitance: %.4f fF

                MODELED DELAY RESULTS

                Maximum Manhattan-estimated arc delay: %.6f ps
                Maximum routed-geometry arc delay: %.6f ps
                Average routed-geometry arc delay: %.6f ps

                VALIDATION

                V17 connectivity: 79.5918%%
                V17 connected sink identities: MATCHED
                V17 short circuits: 0
                V17 integrity errors: 0

                Open sink physical delays: UNAVAILABLE
                Logical fallback estimates: AVAILABLE

                Routed paths use minimum resistance search.
                Shared routed edges are counted only once.
                Logical wire load uses a point-to-point star estimate.
                Path delay is a simplified lumped RC approximation.
                Off-path branch effects are not modeled in arc delay.
                Physical technology extraction: NOT PERFORMED
                Static timing analysis: NOT PERFORMED
                Chip-wide critical path: NOT CALCULATED
                Routing modification: NOT PERFORMED
                Manufacturing sign-off: NOT PERFORMED

                Passed tests: %d
                Failed tests: 0

                Execution time: %.3f ms
                """,

                library.getTechnology()
                        .wireResistanceOhmsPerUnit(),

                library.getTechnology()
                        .wireCapacitanceFfPerUnit(),

                library.getTechnology()
                        .viaResistanceOhms(),

                library.getTechnology()
                        .viaCapacitanceFf(),

                OUTPUT_LOAD_FF,

                results.size(),

                combinedNets,

                combinedArcs,

                alu.routedArcCount(),

                alu.missingRoutedArcCount(),

                alu.totalRoutedWireLength(),

                alu.totalRoutedVias(),

                alu.totalRoutedCapacitanceFf(),

                alu.maximumEstimatedDelayPs(),

                alu.maximumRoutedDelayPs(),

                alu.averageRoutedDelayPs(),

                passedTests,

                elapsed
        );

        System.out.println(summary);

        // ======================================
        // PHASE 7: REPORT EXPORTS
        // ======================================

        title("WIRE DELAY REPORT EXPORT");

        Files.createDirectories(OUTPUT);

        Map<String, String> reports =
                new LinkedHashMap<>();

        reports.put(

                "wire_delay_summary.txt",

                summary
        );

        reports.put(

                "wire_delay_design_comparison.csv",

                designCSV.toString()
        );

        reports.put(

                "alu_wire_arc_delays.csv",

                arcCSV(alu)
        );

        reports.put(

                "alu_net_load_estimates.csv",

                netCSV(alu)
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
        // FINAL VERIFICATION
        // ======================================

        title("FINAL WIRE DELAY VERIFICATION");

        System.out.println(
                "ALL " + passedTests
                + " WIRE DELAY TESTS PASSED!"
        );

        System.out.println(
                "ALL FIVE REAL HARDWARE DESIGNS VERIFIED!"
        );

        System.out.println(
                "174 ELECTRICAL NET LOAD MODELS!"
        );

        System.out.println(
                "311 DRIVER-TO-SINK DELAY ESTIMATES!"
        );

        System.out.println(
                "195 ACTUAL ALU ROUTED PATHS VERIFIED!"
        );

        System.out.println(
                "50 OPEN CONNECTIONS CORRECTLY IDENTIFIED!"
        );

        System.out.println(
                "ALU WIRE LENGTH: 5017"
        );

        System.out.println(
                "ALU VIAS: 686"
        );

        System.out.println(
                "ALU MODELED WIRE CAPACITANCE: 1106.3000 fF"
        );

        System.out.println(
                "V17 ROUTING: PRESERVED"
        );

        System.out.println(
                "FINAL REPORTS EXPORTED: 4"
        );

        System.out.println();

        System.out.println(
                "DAY 19 STEP 3 COMPLETE!"
        );

        System.out.println();

        System.out.println(
                "NEXT: StaticTimingAnalyzer.java"
        );

        System.out.println(
                "=========================================="
        );
    }
}