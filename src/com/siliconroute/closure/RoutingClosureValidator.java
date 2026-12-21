package com.siliconroute.closure;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import com.siliconroute.eda.YosysCell.BitRef;

import com.siliconroute.realrouting.RoutingNet;
import com.siliconroute.realrouting.RoutingPin;
import com.siliconroute.realrouting.RoutingPin.GridPoint;
import com.siliconroute.realrouting.RoutingPin.PinKey;

import com.siliconroute.pinaccess.AccessAwareNetlistBuilder;
import com.siliconroute.pinaccess.AccessAwareNetlistBuilder.AccessNetlist;
import com.siliconroute.pinaccess.AccessAwareNetlistBuilder.Audit;

import com.siliconroute.pinaccess.PinAccessVisualizer;

public final class RoutingClosureValidator {

    public static final String VERSION = "V17";

    private static final Path EDA_DIRECTORY = Path.of(
            System.getProperty("user.home"),
            "Documents",
            "SiliconRoute_EDA"
    );

    private static final Path REPORT_DIRECTORY =
            EDA_DIRECTORY.resolve(
                    "closure_validation_reports"
            );

    private static int passedTests;

    private RoutingClosureValidator() {
    }

    // ==========================================
    // VALIDATION TYPES
    // ==========================================

    public enum IssueType {

        UNKNOWN_NET,

        UNSUPPORTED_NET_ROUTE,

        EMPTY_PATH,

        BLOCKED_NODE,

        FOREIGN_PIN,

        ILLEGAL_STEP,

        SHORT_CIRCUIT,

        ORPHAN_ROUTE_NODE
    }

    public enum FailureType {

        CONNECTED,

        STATIC_TOPOLOGY_DISCONNECTED,

        BOTH_ENDPOINTS_ISOLATED,

        SOURCE_TREE_ISOLATED,

        SINK_ISOLATED,

        GLOBAL_OCCUPANCY_CONFLICT,

        AVAILABLE_BUT_UNROUTED,

        UNCLASSIFIED
    }

    public enum Status {

        COMPLETE,

        VALID_INCOMPLETE,

        INVALID
    }

    // ==========================================
    // IMMUTABLE MODELS
    // ==========================================

    public record Issue(
            IssueType type,
            BitRef bit,
            GridPoint point,
            String message
    ) {
    }

    public record Edge(
            GridPoint first,
            GridPoint second
    ) {

        public Edge {

            if (comparePoints(first, second) > 0) {

                GridPoint temporary = first;

                first = second;

                second = temporary;
            }
        }

        public boolean isVia() {

            return first.layer()
                    != second.layer();
        }
    }

    public record SinkResult(
            BitRef bit,
            String netName,
            PinKey pinKey,
            String pinName,
            GridPoint location,
            boolean connected,
            FailureType failure
    ) {
    }

    public record NetResult(
            BitRef bit,
            String netName,
            int totalSinks,
            int connectedSinks,
            int disconnectedSinks,
            int usedNodes,
            long wireLength,
            long vias,
            int orphanNodes
    ) {

        public boolean complete() {

            return disconnectedSinks == 0;
        }
    }

    public record LayerResult(
            int layer,
            long capacity,
            long occupiedNodes,
            long availableNodes,
            long planarEdges,
            long upwardVias,
            long overCellNodes
    ) {

        public double utilization() {

            return percent(
                    occupiedNodes,
                    capacity
            );
        }
    }

    public record Result(
            String module,
            int totalNets,
            int supportedNets,
            int unsupportedNets,
            int totalSinks,
            int completeNets,
            int openNets,
            Set<PinKey> connectedPins,
            Map<GridPoint, Set<BitRef>> owners,
            List<NetResult> nets,
            List<SinkResult> sinks,
            List<LayerResult> layers,
            List<Issue> issues,
            long wireLength,
            long vias,
            long overCellNodes,
            int shortNodes,
            double elapsedMilliseconds
    ) {

        public Result {

            connectedPins =
                    Collections.unmodifiableSet(
                            new LinkedHashSet<>(
                                    connectedPins
                            )
                    );

            Map<GridPoint, Set<BitRef>> immutableOwners =
                    new LinkedHashMap<>();

            for (var entry : owners.entrySet()) {

                immutableOwners.put(
                        entry.getKey(),
                        Collections.unmodifiableSet(
                                new LinkedHashSet<>(
                                        entry.getValue()
                                )
                        )
                );
            }

            owners = Collections.unmodifiableMap(
                    immutableOwners
            );

            nets = List.copyOf(nets);

            sinks = List.copyOf(sinks);

            layers = List.copyOf(layers);

            issues = List.copyOf(issues);
        }

        public int connectedSinks() {

            return connectedPins.size();
        }

        public int disconnectedSinks() {

            return totalSinks - connectedSinks();
        }

        public double connectivity() {

            return percent(
                    connectedSinks(),
                    totalSinks
            );
        }

        public boolean integrityPassed() {

            return issues.isEmpty()
                    && shortNodes == 0;
        }

        public boolean isComplete() {

            return integrityPassed()
                    && disconnectedSinks() == 0
                    && openNets == 0
                    && unsupportedNets == 0;
        }

        public Status status() {

            if (!integrityPassed()) {

                return Status.INVALID;
            }

            return isComplete()
                    ? Status.COMPLETE
                    : Status.VALID_INCOMPLETE;
        }

        public long count(IssueType type) {

            return issues.stream()
                    .filter(
                            issue ->
                                    issue.type() == type
                    )
                    .count();
        }

        public long count(FailureType type) {

            return sinks.stream()
                    .filter(
                            sink ->
                                    sink.failure() == type
                    )
                    .count();
        }
    }

    public record Data(
            AccessNetlist access,
            Map<BitRef, List<List<GridPoint>>> finalPaths,
            Result v16,
            Result step3,
            Result step4,
            Result finalResult
    ) {

        public Data {

            finalPaths =
                    ClosureNegotiatedRouter.immutablePaths(
                            finalPaths
                    );
        }
    }

    private static final class NetGraph {

        final Map<GridPoint, Set<GridPoint>> adjacency =
                new LinkedHashMap<>();

        final Set<GridPoint> used =
                new LinkedHashSet<>();

        final Set<Edge> edges =
                new LinkedHashSet<>();

        void addPoint(
                GridPoint point
        ) {

            used.add(point);

            adjacency.computeIfAbsent(
                    point,
                    key -> new LinkedHashSet<>()
            );
        }

        void addEdge(
                GridPoint first,
                GridPoint second
        ) {

            addPoint(first);

            addPoint(second);

            adjacency.get(first).add(second);

            adjacency.get(second).add(first);

            edges.add(
                    new Edge(first, second)
            );
        }
    }

    // ==========================================
    // UTILITIES
    // ==========================================

    private static int comparePoints(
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
                first.y(),
                second.y()
        );

        if (result != 0) {

            return result;
        }

        return Integer.compare(
                first.x(),
                second.x()
        );
    }

    private static double percent(
            long numerator,
            long denominator
    ) {

        return denominator == 0
                ? 0.0
                : 100.0 * numerator / denominator;
    }

    private static int manhattan(
            GridPoint first,
            GridPoint second
    ) {

        return Math.abs(
                first.x() - second.x()
        )
                + Math.abs(
                        first.y() - second.y()
                )
                + Math.abs(
                        first.layer() - second.layer()
                );
    }

    // ==========================================
    // INDEPENDENT EXPLICIT ROUTE GRAPH BFS
    // ==========================================

    private static Set<GridPoint> connectedTree(
            NetGraph graph,
            GridPoint driver
    ) {

        Set<GridPoint> visited =
                new LinkedHashSet<>();

        ArrayDeque<GridPoint> queue =
                new ArrayDeque<>();

        visited.add(driver);

        queue.add(driver);

        while (!queue.isEmpty()) {

            GridPoint current =
                    queue.removeFirst();

            for (GridPoint neighbor :
                    graph.adjacency.getOrDefault(
                            current,
                            Set.of()
                    )) {

                if (visited.add(neighbor)) {

                    queue.addLast(neighbor);
                }
            }
        }

        return visited;
    }

    // ==========================================
    // STATIC AND OCCUPIED REACHABILITY
    // ==========================================

    private static Set<GridPoint> reachable(
            AccessNetlist access,
            BitRef bit,
            GridPoint driver,
            Map<GridPoint, BitRef> owners
    ) {

        Set<GridPoint> visited =
                new LinkedHashSet<>();

        ArrayDeque<GridPoint> queue =
                new ArrayDeque<>();

        boolean allowed =
                owners == null
                        ? access.canTraverse(
                                driver,
                                bit
                        )
                        : access.canTraverse(
                                driver,
                                bit,
                                owners
                        );

        if (!allowed) {

            return visited;
        }

        visited.add(driver);

        queue.add(driver);

        while (!queue.isEmpty()) {

            GridPoint current =
                    queue.removeFirst();

            var neighbors =
                    owners == null
                            ? access.getNeighbors(
                                    current,
                                    bit
                            )
                            : access.getNeighbors(
                                    current,
                                    bit,
                                    owners
                            );

            for (GridPoint neighbor : neighbors) {

                if (visited.add(neighbor)) {

                    queue.addLast(neighbor);
                }
            }
        }

        return visited;
    }

    private static boolean hasTreeExit(
            AccessNetlist access,
            BitRef bit,
            Set<GridPoint> tree,
            Map<GridPoint, BitRef> owners
    ) {

        for (GridPoint point : tree) {

            for (GridPoint neighbor :
                    access.getNeighbors(
                            point,
                            bit,
                            owners
                    )) {

                if (!tree.contains(neighbor)) {

                    return true;
                }
            }
        }

        return false;
    }

    private static FailureType classify(
            AccessNetlist access,
            BitRef bit,
            GridPoint sink,
            Set<GridPoint> staticReachable,
            Set<GridPoint> occupiedReachable,
            Set<GridPoint> tree,
            Map<GridPoint, BitRef> owners
    ) {

        if (tree.contains(sink)) {

            return FailureType.CONNECTED;
        }

        if (!staticReachable.contains(sink)) {

            return FailureType
                    .STATIC_TOPOLOGY_DISCONNECTED;
        }

        if (occupiedReachable.contains(sink)) {

            return FailureType
                    .AVAILABLE_BUT_UNROUTED;
        }

        boolean sourceExit = hasTreeExit(
                access,
                bit,
                tree,
                owners
        );

        boolean sinkExit =
                !access.getNeighbors(
                        sink,
                        bit,
                        owners
                ).isEmpty();

        if (!sourceExit && !sinkExit) {

            return FailureType
                    .BOTH_ENDPOINTS_ISOLATED;
        }

        if (!sourceExit) {

            return FailureType
                    .SOURCE_TREE_ISOLATED;
        }

        if (!sinkExit) {

            return FailureType
                    .SINK_ISOLATED;
        }

        return FailureType
                .GLOBAL_OCCUPANCY_CONFLICT;
    }

    // ==========================================
    // INDEPENDENT ROUTE VALIDATION
    // ==========================================

    public static Result validate(
            AccessNetlist access,
            Map<BitRef, List<List<GridPoint>>> paths
    ) {

        return validate(
                access,
                paths,
                true
        );
    }

    public static Result validate(
            AccessNetlist access,
            Map<BitRef, List<List<GridPoint>>> paths,
            boolean diagnoseFailures
    ) {

        Objects.requireNonNull(access);

        Objects.requireNonNull(paths);

        long started =
                System.nanoTime();

        List<Issue> issues =
                new ArrayList<>();

        Map<BitRef, NetGraph> graphs =
                new LinkedHashMap<>();

        Map<GridPoint, Set<BitRef>> owners =
                new LinkedHashMap<>();

        /*
         * PASS 1:
         * Reconstruct explicit route segments and verify
         * geometry, pin ownership and legal movements.
         */

        for (var entry : paths.entrySet()) {

            BitRef bit =
                    entry.getKey();

            RoutingNet net =
                    access.getNetlist()
                            .getNetIndex()
                            .get(bit);

            if (net == null) {

                issues.add(
                        new Issue(
                                IssueType.UNKNOWN_NET,
                                bit,
                                null,
                                "Route references unknown electrical net"
                        )
                );
            } else if (!net.isRoutable()) {

                issues.add(
                        new Issue(
                                IssueType.UNSUPPORTED_NET_ROUTE,
                                bit,
                                null,
                                "Route belongs to unsupported net"
                        )
                );
            }

            NetGraph graph =
                    graphs.computeIfAbsent(
                            bit,
                            key -> new NetGraph()
                    );

            for (List<GridPoint> path :
                    entry.getValue()) {

                if (path.isEmpty()) {

                    issues.add(
                            new Issue(
                                    IssueType.EMPTY_PATH,
                                    bit,
                                    null,
                                    "Empty route path"
                            )
                    );

                    continue;
                }

                for (int index = 0;
                        index < path.size();
                        index++) {

                    GridPoint point =
                            path.get(index);

                    graph.addPoint(point);

                    owners.computeIfAbsent(
                            point,
                            key ->
                                    new LinkedHashSet<>()
                    ).add(bit);

                    if (!access.isNodeAvailable(
                            point
                    )) {

                        issues.add(
                                new Issue(
                                        IssueType.BLOCKED_NODE,
                                        bit,
                                        point,
                                        "Unavailable routing resource"
                                )
                        );

                    } else if (!access.canTraverse(
                            point,
                            bit
                    )) {

                        issues.add(
                                new Issue(
                                        IssueType.FOREIGN_PIN,
                                        bit,
                                        point,
                                        "Protected resource or foreign pin"
                                )
                        );
                    }

                    RoutingPin physicalPin =
                            access.getNetlist()
                                    .getLocationIndex()
                                    .get(point);

                    if (physicalPin != null
                            && !physicalPin.getBit()
                                    .equals(bit)) {

                        issues.add(
                                new Issue(
                                        IssueType.FOREIGN_PIN,
                                        bit,
                                        point,
                                        "Foreign physical pin occupied: "
                                                + physicalPin
                                                        .getDisplayName()
                                )
                        );
                    }

                    if (index == 0) {

                        continue;
                    }

                    GridPoint previous =
                            path.get(index - 1);

                    if (manhattan(
                            previous,
                            point
                    ) != 1
                            || !access.isLegalStep(
                                    previous,
                                    point
                            )) {

                        issues.add(
                                new Issue(
                                        IssueType.ILLEGAL_STEP,
                                        bit,
                                        point,
                                        "Nonadjacent or illegal movement: "
                                                + previous
                                                + " -> "
                                                + point
                                )
                        );

                        continue;
                    }

                    graph.addEdge(
                            previous,
                            point
                    );
                }
            }
        }

        /*
         * PASS 2:
         * Check electrical ownership of every used node.
         */

        int shortNodes = 0;

        Map<GridPoint, BitRef> strictOwners =
                new LinkedHashMap<>();

        for (var entry : owners.entrySet()) {

            if (entry.getValue().size() > 1) {

                shortNodes++;

                issues.add(
                        new Issue(
                                IssueType.SHORT_CIRCUIT,
                                null,
                                entry.getKey(),
                                "Multiple electrical owners: "
                                        + entry.getValue()
                        )
                );
            }

            strictOwners.put(
                    entry.getKey(),
                    entry.getValue()
                            .iterator()
                            .next()
            );
        }

        /*
         * PASS 3:
         * Independently trace every routable net from
         * its primary driver through explicit edges.
         */

        List<RoutingNet> routable =
                access.getNetlist()
                        .getRoutableNets();

        List<NetResult> netResults =
                new ArrayList<>();

        List<SinkResult> sinkResults =
                new ArrayList<>();

        Set<PinKey> connectedPins =
                new LinkedHashSet<>();

        int totalSinks = 0;

        int completeNets = 0;

        int openNets = 0;

        long wireLength = 0;

        long vias = 0;

        for (RoutingNet net : routable) {

            BitRef bit =
                    net.getBit();

            NetGraph graph =
                    graphs.getOrDefault(
                            bit,
                            new NetGraph()
                    );

            RoutingPin driver =
                    net.getPrimaryDriver()
                            .orElseThrow();

            GridPoint driverLocation =
                    driver.getLocation();

            Set<GridPoint> tree =
                    connectedTree(
                            graph,
                            driverLocation
                    );

            int orphanNodes = 0;

            for (GridPoint point : graph.used) {

                if (!tree.contains(point)) {

                    orphanNodes++;

                    issues.add(
                            new Issue(
                                    IssueType.ORPHAN_ROUTE_NODE,
                                    bit,
                                    point,
                                    "Route node disconnected from driver"
                            )
                    );
                }
            }

            int connected = 0;

            totalSinks +=
                    net.getSinks().size();

            boolean hasOpenSink =
                    net.getSinks()
                            .stream()
                            .anyMatch(
                                    sink ->
                                            !tree.contains(
                                                    sink.getLocation()
                                            )
                            );

            Set<GridPoint> staticReachable =
                    Set.of();

            Set<GridPoint> occupiedReachable =
                    Set.of();

            if (diagnoseFailures
                    && hasOpenSink
                    && shortNodes == 0
                    && issues.isEmpty()) {

                staticReachable = reachable(
                        access,
                        bit,
                        driverLocation,
                        null
                );

                occupiedReachable = reachable(
                        access,
                        bit,
                        driverLocation,
                        strictOwners
                );
            }

            for (RoutingPin sink :
                    net.getSinks()) {

                boolean isConnected =
                        tree.contains(
                                sink.getLocation()
                        );

                FailureType failure;

                if (isConnected) {

                    connected++;

                    connectedPins.add(
                            sink.getKey()
                    );

                    failure =
                            FailureType.CONNECTED;

                } else if (diagnoseFailures
                        && !staticReachable.isEmpty()
                        && issues.isEmpty()) {

                    failure = classify(
                            access,
                            bit,
                            sink.getLocation(),
                            staticReachable,
                            occupiedReachable,
                            tree,
                            strictOwners
                    );

                } else {

                    failure =
                            FailureType.UNCLASSIFIED;
                }

                sinkResults.add(
                        new SinkResult(
                                bit,
                                net.getName(),
                                sink.getKey(),
                                sink.getDisplayName(),
                                sink.getLocation(),
                                isConnected,
                                failure
                        )
                );
            }

            int disconnected =
                    net.getSinks().size()
                            - connected;

            if (disconnected == 0) {

                completeNets++;

            } else {

                openNets++;
            }

            long netVias =
                    graph.edges.stream()
                            .filter(Edge::isVia)
                            .count();

            long netWireLength =
                    graph.edges.size()
                            - netVias;

            wireLength += netWireLength;

            vias += netVias;

            netResults.add(
                    new NetResult(
                            bit,
                            net.getName(),
                            net.getSinks().size(),
                            connected,
                            disconnected,
                            graph.used.size(),
                            netWireLength,
                            netVias,
                            orphanNodes
                    )
            );
        }

        /*
         * PASS 4:
         * Independently calculate layer occupancy,
         * planar segment counts and via transitions.
         */

        List<LayerResult> layers =
                new ArrayList<>();

        int layerCount =
                access.getConfig()
                        .getLayerCount();

        for (int layer = 0;
                layer < layerCount;
                layer++) {

            final int currentLayer =
                    layer;

            long capacity =
                    access.nodeCount(layer);

            long occupied =
                    owners.keySet()
                            .stream()
                            .filter(
                                    point ->
                                            point.layer()
                                                    == currentLayer
                            )
                            .count();

            long overCell =
                    owners.keySet()
                            .stream()
                            .filter(
                                    point ->
                                            point.layer()
                                                    == currentLayer
                                    && access.getRelaxedNodes()
                                            .contains(point)
                            )
                            .count();

            long planarEdges = 0;

            long upwardVias = 0;

            for (NetGraph graph :
                    graphs.values()) {

                for (Edge edge :
                        graph.edges) {

                    if (!edge.isVia()
                            && edge.first().layer()
                                    == currentLayer) {

                        planarEdges++;

                    } else if (edge.isVia()
                            && Math.min(
                                    edge.first().layer(),
                                    edge.second().layer()
                            ) == currentLayer) {

                        upwardVias++;
                    }
                }
            }

            layers.add(
                    new LayerResult(
                            layer,
                            capacity,
                            occupied,
                            capacity - occupied,
                            planarEdges,
                            upwardVias,
                            overCell
                    )
            );
        }

        long overCellNodes =
                owners.keySet()
                        .stream()
                        .filter(
                                access.getRelaxedNodes()
                                        ::contains
                        )
                        .count();

        int totalNets =
                access.getNetlist()
                        .getNetCount();

        return new Result(
                access.getNetlist()
                        .getModuleName(),
                totalNets,
                routable.size(),
                totalNets - routable.size(),
                totalSinks,
                completeNets,
                openNets,
                connectedPins,
                owners,
                netResults,
                sinkResults,
                layers,
                issues,
                wireLength,
                vias,
                overCellNodes,
                shortNodes,
                (System.nanoTime() - started)
                        / 1_000_000.0
        );
    }

    // ==========================================
    // LOAD ALL VERIFIED DEVELOPMENT STATES
    // ==========================================

    public static Data loadData()
            throws Exception {

        PinAccessVisualizer.Data reference =
                PinAccessVisualizer.loadData();

        AccessNetlist access =
                reference.access();

        Map<BitRef, List<List<GridPoint>>> step3Paths =
                PinAccessVisualizer.loadRoutes(
                        EDA_DIRECTORY.resolve(
                                "closure_negotiation_reports"
                        ).resolve(
                                "alu_closure_final_routes.csv"
                        ),
                        access
                );

        Map<BitRef, List<List<GridPoint>>> step4Paths =
                PinAccessVisualizer.loadRoutes(
                        EDA_DIRECTORY.resolve(
                                "multi_net_recovery_reports"
                        ).resolve(
                                "alu_multi_net_final_routes.csv"
                        ),
                        access
                );

        Map<BitRef, List<List<GridPoint>>> finalPaths =
                PinAccessVisualizer.loadRoutes(
                        EDA_DIRECTORY.resolve(
                                "closure_optimizer_reports"
                        ).resolve(
                                "alu_closure_optimizer_final_routes.csv"
                        ),
                        access
                );

        return new Data(
                access,
                finalPaths,
                validate(
                        access,
                        reference.afterPaths(),
                        false
                ),
                validate(
                        access,
                        step3Paths,
                        false
                ),
                validate(
                        access,
                        step4Paths,
                        false
                ),
                validate(
                        access,
                        finalPaths,
                        true
                )
        );
    }

    // ==========================================
    // VALIDATION REPORT
    // ==========================================

    public static String createSummary(
            Data data
    ) {

        Result result =
                data.finalResult();

        StringBuilder output =
                new StringBuilder();

        output.append(
                "==========================================\n"
        );

        output.append(
                "SILICONROUTE V17 - ROUTING CLOSURE VALIDATION\n"
        );

        output.append(
                "==========================================\n\n"
        );

        output.append("Module: ")
                .append(result.module())
                .append('\n');

        output.append("Geometry: ")
                .append(data.access().getPolicy())
                .append('\n');

        output.append("Physical gates: ")
                .append(data.access()
                        .getNetlist()
                        .getGateCount())
                .append('\n');

        output.append("Physical pins: ")
                .append(data.access()
                        .getNetlist()
                        .getPinCount())
                .append('\n');

        output.append("Electrical nets: ")
                .append(result.totalNets())
                .append('\n');

        output.append("Supported nets: ")
                .append(result.supportedNets())
                .append('\n');

        output.append("Unsupported nets: ")
                .append(result.unsupportedNets())
                .append("\n\n");

        output.append(
                "HISTORICAL CONNECTIVITY COMPARISON\n"
        );

        output.append(
                "------------------------------------------\n"
        );

        appendHistory(
                output,
                "V16 RESOURCE OPTIMIZER",
                data.v16()
        );

        appendHistory(
                output,
                "V17 NEGOTIATED CLOSURE",
                data.step3()
        );

        appendHistory(
                output,
                "V17 MULTI-NET RECOVERY",
                data.step4()
        );

        appendHistory(
                output,
                "V17 FINAL OPTIMIZER",
                result
        );

        output.append(
                "\nFINAL ELECTRICAL CONNECTIVITY\n"
        );

        output.append(
                "------------------------------------------\n"
        );

        output.append("Total sinks: ")
                .append(result.totalSinks())
                .append('\n');

        output.append("Connected sinks: ")
                .append(result.connectedSinks())
                .append('\n');

        output.append("Disconnected sinks: ")
                .append(result.disconnectedSinks())
                .append('\n');

        output.append(
                String.format(
                        Locale.US,
                        "Actual legal connectivity: %.4f%%%n",
                        result.connectivity()
                )
        );

        output.append("Fully routed nets: ")
                .append(result.completeNets())
                .append('\n');

        output.append("Open nets: ")
                .append(result.openNets())
                .append('\n');

        output.append("Wire length: ")
                .append(result.wireLength())
                .append('\n');

        output.append("Vias: ")
                .append(result.vias())
                .append('\n');

        output.append("Occupied routing resources: ")
                .append(result.owners().size())
                .append('\n');

        output.append("Used over-cell resources: ")
                .append(result.overCellNodes())
                .append("\n\n");

        output.append(
                "REMAINING SINK FAILURE CLASSIFICATION\n"
        );

        output.append(
                "------------------------------------------\n"
        );

        for (FailureType type :
                FailureType.values()) {

            output.append(type)
                    .append(": ")
                    .append(result.count(type))
                    .append('\n');
        }

        output.append(
                "\nLAYER RESOURCE VALIDATION\n"
        );

        output.append(
                "------------------------------------------\n"
        );

        for (LayerResult layer :
                result.layers()) {

            output.append(
                    String.format(
                            Locale.US,
                            "M%d | Capacity=%d | Occupied=%d | "
                                    + "Free=%d | Utilization=%.2f%% | "
                                    + "Edges=%d | Upward vias=%d%n",
                            layer.layer() + 1,
                            layer.capacity(),
                            layer.occupiedNodes(),
                            layer.availableNodes(),
                            layer.utilization(),
                            layer.planarEdges(),
                            layer.upwardVias()
                    )
            );
        }

        output.append(
                "\nINTEGRITY ISSUE DISTRIBUTION\n"
        );

        output.append(
                "------------------------------------------\n"
        );

        for (IssueType type :
                IssueType.values()) {

            output.append(type)
                    .append(": ")
                    .append(result.count(type))
                    .append('\n');
        }

        output.append(
                "\nFINAL VALIDATION STATUS\n"
        );

        output.append(
                "------------------------------------------\n"
        );

        output.append("Short circuit nodes: ")
                .append(result.shortNodes())
                .append('\n');

        output.append("Integrity issue records: ")
                .append(result.issues().size())
                .append('\n');

        output.append("Independent integrity validation: ")
                .append(
                        result.integrityPassed()
                                ? "PASSED"
                                : "FAILED"
                )
                .append('\n');

        output.append("Closure status: ")
                .append(result.status())
                .append('\n');

        output.append("Routing completion: ")
                .append(
                        result.isComplete()
                                ? "COMPLETE"
                                : "INCOMPLETE"
                )
                .append('\n');

        output.append(
                "Open connections are reported separately "
                        + "from route integrity violations.\n"
        );

        output.append(
                "Validation scope: ABSTRACT ROUTING GRAPH\n"
        );

        output.append(
                "Technology-specific DRC: NOT PERFORMED\n"
        );

        output.append(
                "Manufacturing sign-off: NOT PERFORMED\n"
        );

        output.append(
                String.format(
                        Locale.US,
                        "Final independent validation time: %.4f ms%n",
                        result.elapsedMilliseconds()
                )
        );

        return output.toString();
    }

    private static void appendHistory(
            StringBuilder output,
            String name,
            Result result
    ) {

        output.append(
                String.format(
                        Locale.US,
                        "%-30s | %d/%d | %.4f%% | Nets=%d%n",
                        name,
                        result.connectedSinks(),
                        result.totalSinks(),
                        result.connectivity(),
                        result.completeNets()
                )
        );
    }

    // ==========================================
    // CSV EXPORT
    // ==========================================

    private static String csv(
            Object... values
    ) {

        StringBuilder output =
                new StringBuilder();

        for (int index = 0;
                index < values.length;
                index++) {

            if (index > 0) {

                output.append(',');
            }

            output.append('"')
                    .append(
                            String.valueOf(values[index])
                                    .replace(
                                            "\"",
                                            "\"\""
                                    )
                    )
                    .append('"');
        }

        output.append('\n');

        return output.toString();
    }

    private static void write(
            List<Path> files,
            String name,
            String contents
    ) throws IOException {

        Path destination =
                REPORT_DIRECTORY.resolve(
                        name
                );

        Files.writeString(
                destination,
                contents
        );

        files.add(destination);
    }

    public static List<Path> export(
            Data data
    ) throws IOException {

        Files.createDirectories(
                REPORT_DIRECTORY
        );

        Result result =
                data.finalResult();

        List<Path> files =
                new ArrayList<>();

        // REPORT 1: SUMMARY

        write(
                files,
                "alu_closure_validation_summary.txt",
                createSummary(data)
        );

        // REPORT 2: DEVELOPMENT COMPARISON

        StringBuilder history =
                new StringBuilder(
                        "Stage,Connected_Sinks,Total_Sinks,"
                                + "Connectivity,Complete_Nets,"
                                + "Open_Nets,Wire_Length,Vias,"
                                + "Short_Nodes,Integrity_Issues,Status\n"
                );

        String[] names = {
                "V16_RESOURCE_OPTIMIZER",
                "V17_NEGOTIATED_CLOSURE",
                "V17_MULTI_NET_RECOVERY",
                "V17_FINAL_OPTIMIZER"
        };

        List<Result> states = List.of(
                data.v16(),
                data.step3(),
                data.step4(),
                data.finalResult()
        );

        for (int index = 0;
                index < states.size();
                index++) {

            Result current =
                    states.get(index);

            history.append(
                    csv(
                            names[index],
                            current.connectedSinks(),
                            current.totalSinks(),
                            current.connectivity(),
                            current.completeNets(),
                            current.openNets(),
                            current.wireLength(),
                            current.vias(),
                            current.shortNodes(),
                            current.issues().size(),
                            current.status()
                    )
            );
        }

        write(
                files,
                "alu_closure_validation_history.csv",
                history.toString()
        );

        // REPORT 3: ALL SINK RESULTS

        StringBuilder sinks =
                new StringBuilder(
                        "Bit,Net,Pin_Key,Pin_Name,"
                                + "X,Y,Layer,Connected,Failure\n"
                );

        // REPORT 4: REMAINING FAILED SINKS

        StringBuilder failures =
                new StringBuilder(
                        "Bit,Net,Pin_Key,Pin_Name,"
                                + "X,Y,Layer,Failure\n"
                );

        for (SinkResult sink :
                result.sinks()) {

            sinks.append(
                    csv(
                            sink.bit(),
                            sink.netName(),
                            sink.pinKey(),
                            sink.pinName(),
                            sink.location().x(),
                            sink.location().y(),
                            sink.location().layer(),
                            sink.connected(),
                            sink.failure()
                    )
            );

            if (!sink.connected()) {

                failures.append(
                        csv(
                                sink.bit(),
                                sink.netName(),
                                sink.pinKey(),
                                sink.pinName(),
                                sink.location().x(),
                                sink.location().y(),
                                sink.location().layer(),
                                sink.failure()
                        )
                );
            }
        }

        write(
                files,
                "alu_closure_validated_sinks.csv",
                sinks.toString()
        );

        write(
                files,
                "alu_closure_remaining_failures.csv",
                failures.toString()
        );

        // REPORT 5: ELECTRICAL NET VALIDATION

        StringBuilder nets =
                new StringBuilder(
                        "Bit,Net,Total_Sinks,Connected,"
                                + "Disconnected,Used_Nodes,"
                                + "Wire_Length,Vias,"
                                + "Orphan_Nodes,Complete\n"
                );

        for (NetResult net :
                result.nets()) {

            nets.append(
                    csv(
                            net.bit(),
                            net.netName(),
                            net.totalSinks(),
                            net.connectedSinks(),
                            net.disconnectedSinks(),
                            net.usedNodes(),
                            net.wireLength(),
                            net.vias(),
                            net.orphanNodes(),
                            net.complete()
                    )
            );
        }

        write(
                files,
                "alu_closure_validated_nets.csv",
                nets.toString()
        );

        // REPORT 6: LAYER VALIDATION

        StringBuilder layers =
                new StringBuilder(
                        "Layer,Capacity,Occupied,Available,"
                                + "Utilization,Planar_Edges,"
                                + "Upward_Vias,Overcell_Nodes\n"
                );

        for (LayerResult layer :
                result.layers()) {

            layers.append(
                    csv(
                            layer.layer(),
                            layer.capacity(),
                            layer.occupiedNodes(),
                            layer.availableNodes(),
                            layer.utilization(),
                            layer.planarEdges(),
                            layer.upwardVias(),
                            layer.overCellNodes()
                    )
            );
        }

        write(
                files,
                "alu_closure_validated_layers.csv",
                layers.toString()
        );

        // REPORT 7: INTEGRITY ISSUES

        StringBuilder issues =
                new StringBuilder(
                        "Type,Bit,Point,Message\n"
                );

        for (Issue issue :
                result.issues()) {

            issues.append(
                    csv(
                            issue.type(),
                            issue.bit(),
                            issue.point(),
                            issue.message()
                    )
            );
        }

        write(
                files,
                "alu_closure_integrity_issues.csv",
                issues.toString()
        );

        // REPORT 8: FAILURE DISTRIBUTION

        StringBuilder distribution =
                new StringBuilder(
                        "Failure_Type,Count\n"
                );

        for (FailureType type :
                FailureType.values()) {

            distribution.append(
                    csv(
                            type,
                            result.count(type)
                    )
            );
        }

        write(
                files,
                "alu_closure_failure_distribution.csv",
                distribution.toString()
        );

        return List.copyOf(files);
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
                    "FAILED: " + name
            );
        }

        passedTests++;

        System.out.printf(
                Locale.US,
                "TEST %02d PASSED | %s%n",
                passedTests,
                name
        );
    }

    private static Map<BitRef, List<List<GridPoint>>> copy(
            Map<BitRef, List<List<GridPoint>>> source
    ) {

        Map<BitRef, List<List<GridPoint>>> result =
                new LinkedHashMap<>();

        for (var entry :
                source.entrySet()) {

            List<List<GridPoint>> paths =
                    new ArrayList<>();

            for (List<GridPoint> path :
                    entry.getValue()) {

                paths.add(
                        new ArrayList<>(path)
                );
            }

            result.put(
                    entry.getKey(),
                    paths
            );
        }

        return result;
    }

    private static void addPath(
            Map<BitRef, List<List<GridPoint>>> paths,
            BitRef bit,
            List<GridPoint> path
    ) {

        paths.computeIfAbsent(
                bit,
                key -> new ArrayList<>()
        ).add(
                new ArrayList<>(path)
        );
    }

    // ==========================================
    // NEGATIVE AND CORRUPTION TESTS
    // ==========================================

    private static void testCorruptedRoutes(
            Data data
    ) {

        AccessNetlist access =
                data.access();

        Result reference =
                data.finalResult();

        Map<BitRef, List<List<GridPoint>>> source =
                data.finalPaths();

        BitRef first =
                source.keySet()
                        .iterator()
                        .next();

        BitRef second =
                source.keySet()
                        .stream()
                        .filter(
                                bit ->
                                        !bit.equals(first)
                        )
                        .findFirst()
                        .orElseThrow();

        List<GridPoint> sample =
                source.get(first)
                        .stream()
                        .filter(
                                path -> path.size() > 1
                        )
                        .findFirst()
                        .orElseThrow();

        // TEST: foreign-net wire overlap.

        Map<BitRef, List<List<GridPoint>>> shorted =
                copy(source);

        addPath(
                shorted,
                second,
                sample
        );

        Result shortResult =
                validate(
                        access,
                        shorted,
                        false
                );

        test(
                "Deliberate short circuit detected",
                !shortResult.integrityPassed()
                        && shortResult.shortNodes() > 0
        );

        // TEST: illegal movement across multiple nodes.

        GridPoint start =
                sample.get(0);

        GridPoint distant =
                access.getNodes()
                        .stream()
                        .filter(
                                point ->
                                        manhattan(
                                                start,
                                                point
                                        ) > 1
                        )
                        .findFirst()
                        .orElseThrow();

        Map<BitRef, List<List<GridPoint>>> illegal =
                copy(source);

        addPath(
                illegal,
                first,
                List.of(
                        start,
                        distant
                )
        );

        Result illegalResult =
                validate(
                        access,
                        illegal,
                        false
                );

        test(
                "Illegal routing jump detected",
                illegalResult.count(
                        IssueType.ILLEGAL_STEP
                ) > 0
        );

        // TEST: foreign physical pin access.

        RoutingNet otherNet =
                access.getNetlist()
                        .getNetIndex()
                        .get(second);

        RoutingPin foreignPin =
                otherNet.getPins().get(0);

        Map<BitRef, List<List<GridPoint>>> foreign =
                copy(source);

        addPath(
                foreign,
                first,
                List.of(
                        foreignPin.getLocation()
                )
        );

        Result foreignResult =
                validate(
                        access,
                        foreign,
                        false
                );

        test(
                "Foreign physical pin detected",
                foreignResult.count(
                        IssueType.FOREIGN_PIN
                ) > 0
        );

        // TEST: detached routing fragment.

        RoutingNet firstNet =
                access.getNetlist()
                        .getNetIndex()
                        .get(first);

        GridPoint driver =
                firstNet.getPrimaryDriver()
                        .orElseThrow()
                        .getLocation();

        GridPoint detached =
                access.getNodes()
                        .stream()
                        .filter(
                                point ->
                                        !reference.owners()
                                                .containsKey(point)
                                        && !point.equals(driver)
                                        && access.canTraverse(
                                                point,
                                                first
                                        )
                        )
                        .findFirst()
                        .orElseThrow();

        Map<BitRef, List<List<GridPoint>>> orphan =
                copy(source);

        addPath(
                orphan,
                first,
                List.of(detached)
        );

        Result orphanResult =
                validate(
                        access,
                        orphan,
                        false
                );

        test(
                "Orphan route node detected",
                orphanResult.count(
                        IssueType.ORPHAN_ROUTE_NODE
                ) > 0
        );

        // TEST: empty path rejection.

        Map<BitRef, List<List<GridPoint>>> empty =
                copy(source);

        addPath(
                empty,
                first,
                List.of()
        );

        Result emptyResult =
                validate(
                        access,
                        empty,
                        false
                );

        test(
                "Empty path detected",
                emptyResult.count(
                        IssueType.EMPTY_PATH
                ) > 0
        );

        // TEST: removing routes produces open connections,
        // not a false short-circuit violation.

        BitRef removable =
                reference.nets()
                        .stream()
                        .filter(
                                net ->
                                        net.connectedSinks() > 0
                        )
                        .map(NetResult::bit)
                        .findFirst()
                        .orElseThrow();

        Map<BitRef, List<List<GridPoint>>> missing =
                copy(source);

        missing.remove(removable);

        Result missingResult =
                validate(
                        access,
                        missing,
                        false
                );

        test(
                "Open connections detected after route removal",
                missingResult.connectedSinks()
                        < reference.connectedSinks()
        );

        test(
                "Incomplete routes distinguished from corruption",
                missingResult.integrityPassed()
                        && missingResult.status()
                                == Status.VALID_INCOMPLETE
        );

        // TEST: same-net duplicate edges must not be
        // counted as additional physical wire resources.

        List<GridPoint> reversed =
                new ArrayList<>(sample);

        Collections.reverse(reversed);

        Map<BitRef, List<List<GridPoint>>> duplicate =
                copy(source);

        addPath(
                duplicate,
                first,
                reversed
        );

        Result duplicateResult =
                validate(
                        access,
                        duplicate,
                        false
                );

        test(
                "Same-net branch reuse does not create shorts",
                duplicateResult.integrityPassed()
        );

        test(
                "Duplicate edges counted only once",
                duplicateResult.wireLength()
                        == reference.wireLength()
                        && duplicateResult.vias()
                        == reference.vias()
        );

        test(
                "Corruption tests preserve original route",
                validate(
                        access,
                        source,
                        false
                ).connectedPins()
                        .equals(
                                reference.connectedPins()
                        )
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

        System.out.println(
                "=========================================="
        );

        System.out.println(
                "SILICONROUTE V17 - ROUTING CLOSURE VALIDATOR"
        );

        System.out.println(
                "DAY 18 - STEP 6"
        );

        System.out.println(
                "=========================================="
        );

        Path finalFile =
                EDA_DIRECTORY.resolve(
                        "closure_optimizer_reports"
                ).resolve(
                        "alu_closure_optimizer_final_routes.csv"
                );

        byte[] originalFile =
                Files.readAllBytes(finalFile);

        Data data = loadData();

        Result result =
                data.finalResult();

        System.out.println();
        System.out.println(
                "PHASE 1: ACTUAL HARDWARE VALIDATION"
        );

        test(
                "Real ALU module",
                result.module().equals("alu_4bit")
        );

        test(
                "119 physical gates",
                data.access()
                        .getNetlist()
                        .getGateCount() == 119
        );

        test(
                "375 physical pins",
                data.access()
                        .getNetlist()
                        .getPinCount() == 375
        );

        test(
                "130 electrical nets",
                result.totalNets() == 130
        );

        test(
                "All 130 nets supported",
                result.supportedNets() == 130
                        && result.unsupportedNets() == 0
        );

        test(
                "Four physical routing layers",
                result.layers().size() == 4
        );

        test(
                "245 sink endpoints",
                result.totalSinks() == 245
        );

        test(
                "V16 reference reproduced",
                data.v16().connectedSinks() == 182
                        && data.v16().integrityPassed()
        );

        test(
                "V17 Step 3 reference reproduced",
                data.step3().connectedSinks() == 185
                        && data.step3().integrityPassed()
        );

        test(
                "V17 Step 4 reference reproduced",
                data.step4().connectedSinks() == 195
                        && data.step4().integrityPassed()
        );

        test(
                "Final 195 connected sinks reproduced",
                result.connectedSinks() == 195
        );

        test(
                "Final 50 disconnected sinks reproduced",
                result.disconnectedSinks() == 50
        );

        test(
                "Final 96 complete nets reproduced",
                result.completeNets() == 96
        );

        test(
                "Final 34 open nets reproduced",
                result.openNets() == 34
        );

        test(
                "Final wire length reproduced",
                result.wireLength() == 5017
        );

        test(
                "Final via statistics reproduced",
                result.vias() == 686
        );

        test(
                "1185 over-cell wire nodes reproduced",
                result.overCellNodes() == 1185
        );

        test(
                "Zero short-circuit nodes",
                result.shortNodes() == 0
        );

        test(
                "Zero routing integrity issues",
                result.issues().isEmpty()
        );

        test(
                "Valid incomplete routing status",
                result.status() == Status.VALID_INCOMPLETE
        );

        System.out.println();
        System.out.println(
                "PHASE 2: INDEPENDENT CROSS-CHECKS"
        );

        Audit originalAudit =
                AccessAwareNetlistBuilder.audit(
                        data.access(),
                        data.finalPaths()
                );

        test(
                "Existing audit remains valid",
                originalAudit.isValid()
        );

        test(
                "Independent sink identities match",
                originalAudit.connectedPins()
                        .equals(
                                result.connectedPins()
                        )
        );

        test(
                "Independent net accounting matches",
                originalAudit.fullyRoutedNets()
                        == result.completeNets()
                        && originalAudit.openNets()
                                == result.openNets()
        );

        test(
                "Independent wire and via accounting matches",
                originalAudit.wireLength()
                        == result.wireLength()
                        && originalAudit.vias()
                                == result.vias()
        );

        test(
                "Independent ownership resources match",
                originalAudit.owners()
                        .keySet()
                        .equals(
                                result.owners().keySet()
                        )
        );

        test(
                "Every occupied node has one electrical owner",
                result.owners()
                        .values()
                        .stream()
                        .allMatch(
                                owner -> owner.size() == 1
                        )
        );

        test(
                "All failed sinks classified",
                result.count(
                        FailureType.UNCLASSIFIED
                ) == 0
        );

        test(
                "Failure classification totals correct",
                result.count(
                        FailureType.CONNECTED
                ) == 195
                        && result.sinks()
                                .stream()
                                .filter(
                                        sink ->
                                                !sink.connected()
                                )
                                .count() == 50
        );

        test(
                "Layer planar edge accounting",
                result.layers()
                        .stream()
                        .mapToLong(
                                LayerResult::planarEdges
                        )
                        .sum()
                        == result.wireLength()
        );

        test(
                "Layer via accounting",
                result.layers()
                        .stream()
                        .mapToLong(
                                LayerResult::upwardVias
                        )
                        .sum()
                        == result.vias()
        );

        test(
                "Layer capacity accounting",
                result.layers()
                        .stream()
                        .allMatch(
                                layer ->
                                        layer.occupiedNodes()
                                        + layer.availableNodes()
                                        == layer.capacity()
                                        && layer.availableNodes() >= 0
                        )
        );

        test(
                "Historical routing progression monotonic",
                data.v16().connectedSinks()
                        <= data.step3().connectedSinks()
                        && data.step3().connectedSinks()
                        <= data.step4().connectedSinks()
                        && data.step4().connectedSinks()
                        <= result.connectedSinks()
        );

        System.out.println();
        System.out.println(
                "PHASE 3: CORRUPTION DETECTION TESTS"
        );

        testCorruptedRoutes(data);

        System.out.println();
        System.out.println(
                "PHASE 4: IMMUTABILITY AND EXPORT"
        );

        boolean immutable = false;

        try {

            result.owners().clear();

        } catch (UnsupportedOperationException exception) {

            immutable = true;
        }

        test(
                "Independent validation snapshot immutable",
                immutable
        );

        test(
                "Original final route file unchanged",
                Arrays.equals(
                        originalFile,
                        Files.readAllBytes(finalFile)
                )
        );

        List<Path> exported =
                export(data);

        test(
                "Eight validation reports exported",
                exported.size() == 8
                        && exported.stream()
                                .allMatch(
                                        Files::isRegularFile
                                )
        );

        test(
                "Export does not modify source routing",
                Arrays.equals(
                        originalFile,
                        Files.readAllBytes(finalFile)
                )
        );

        System.out.println();
        System.out.println(
                createSummary(data)
        );

        System.out.println(
                "=========================================="
        );

        System.out.println(
                "FINAL CLOSURE VALIDATION TEST REPORT"
        );

        System.out.println(
                "=========================================="
        );

        System.out.println(
                "Passed tests: " + passedTests
        );

        System.out.println(
                "Failed tests: 0"
        );

        System.out.println(
                "Reports exported: " + exported.size()
        );

        for (Path file :
                exported) {

            System.out.println(
                    "EXPORTED: "
                            + file.getFileName()
            );
        }

        System.out.println(
                "Report directory: "
                        + REPORT_DIRECTORY
        );

        System.out.println();

        System.out.println(
                "ALL " + passedTests
                        + " CLOSURE VALIDATION TESTS PASSED!"
        );

        System.out.printf(
                Locale.US,
                "ACTUAL V17 CONNECTIVITY: %.4f%%%n",
                result.connectivity()
        );

        System.out.println(
                "CONNECTED SINKS: "
                        + result.connectedSinks()
        );

        System.out.println(
                "REMAINING FAILED SINKS: "
                        + result.disconnectedSinks()
        );

        System.out.println(
                "FULLY ROUTED NETS: "
                        + result.completeNets()
        );

        System.out.println(
                "SHORT CIRCUITS: "
                        + result.shortNodes()
        );

        System.out.println(
                "INDEPENDENT ROUTING INTEGRITY: PASSED"
        );

        System.out.println(
                "ROUTING COMPLETION: "
                        + (
                                result.isComplete()
                                        ? "COMPLETE"
                                        : "INCOMPLETE"
                        )
        );

        System.out.println(
                "DAY 18 STEP 6 COMPLETE!"
        );

        System.out.println(
                "NEXT: RoutingClosureVisualizer.java"
        );

        System.out.println(
                "=========================================="
        );
    }
}