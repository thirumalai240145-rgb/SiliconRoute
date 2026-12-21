package com.siliconroute.pinaccess;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

import com.siliconroute.eda.YosysCell.BitRef;
import com.siliconroute.eda.YosysDesign;
import com.siliconroute.eda.YosysNetlistImporter;

import com.siliconroute.floorplan.RealGatePlacer.PlacedGate;

import com.siliconroute.realrouting.RoutingConfig;
import com.siliconroute.realrouting.RoutingGrid;
import com.siliconroute.realrouting.RoutingNet;
import com.siliconroute.realrouting.RoutingPin;
import com.siliconroute.realrouting.RoutingPin.GridPoint;
import com.siliconroute.realrouting.RoutingPin.PinKey;
import com.siliconroute.realrouting.PhysicalNetlistBuilder;
import com.siliconroute.realrouting.PhysicalNetlistBuilder.PhysicalNetlist;

import com.siliconroute.placementopt.PlacementLegalizer;
import com.siliconroute.placementopt.PlacementRoutingBridge;
import com.siliconroute.placementopt.PlacementOptimizationVisualizer;

import com.siliconroute.pinaccess.PinEscapePlanner.EscapeCandidate;
import com.siliconroute.pinaccess.PinEscapePlanner.PinPlan;
import com.siliconroute.pinaccess.PinEscapePlanner.PlanningResult;

import com.siliconroute.pinaccess.RoutingResourcePlanner.OverCellResource;

public final class AccessAwareNetlistBuilder {

    private static final Path EDA = Path.of(

            System.getProperty("user.home"),

            "Documents",

            "SiliconRoute_EDA"
    );

    private static final Path JOINT =

            EDA.resolve("joint_optimization_reports");

    private static final Path OUTPUT =

            EDA.resolve("access_netlist_reports");

    private static int passedTests;

    // ==========================================
    // ROUTING GEOMETRY POLICIES
    // ==========================================

    public enum Policy {

        BASELINE,

        M4_OVERCELL,

        M3_M4_PLANAR_ONLY,

        M3_M4_UPPER_VIAS;

        public boolean opensLayer(int layer) {

            return switch (this) {

                case BASELINE -> false;

                case M4_OVERCELL -> layer == 3;

                case M3_M4_PLANAR_ONLY,
                     M3_M4_UPPER_VIAS ->

                        layer == 2 || layer == 3;
            };
        }

        public boolean allowsOverCellVias() {

            return this == M3_M4_UPPER_VIAS;
        }
    }

    // ==========================================
    // GRID POINT ORDERING
    // ==========================================

    private static final Comparator<GridPoint> POINT_ORDER =

            Comparator.comparingInt(GridPoint::layer)

                    .thenComparingInt(GridPoint::y)

                    .thenComparingInt(GridPoint::x);

    private static final int[][] DELTAS = {

            {1, 0, 0},

            {-1, 0, 0},

            {0, 1, 0},

            {0, -1, 0},

            {0, 0, 1},

            {0, 0, -1}
    };

    // ==========================================
    // CANONICAL ROUTING EDGE
    // ==========================================

    public record Edge(

            GridPoint first,

            GridPoint second
    ) {

        public Edge {

            if (POINT_ORDER.compare(first, second) > 0) {

                GridPoint temporary = first;

                first = second;

                second = temporary;
            }
        }

        public boolean isVia() {

            return first.layer() != second.layer();
        }
    }

    // ==========================================
    // INDEPENDENT ROUTING AUDIT
    // ==========================================

    public record Audit(

            Set<PinKey> connectedPins,

            int totalSinks,

            int fullyRoutedNets,

            int openNets,

            long wireLength,

            long vias,

            int shortCircuits,

            List<String> errors,

            Map<GridPoint, BitRef> owners,

            long overCellWireNodes

    ) {

        public Audit {

            connectedPins =
                    Set.copyOf(connectedPins);

            errors =
                    List.copyOf(errors);

            owners =
                    Map.copyOf(owners);
        }

        public int connectedSinks() {

            return connectedPins.size();
        }

        public int disconnectedSinks() {

            return totalSinks - connectedSinks();
        }

        public double connectivity() {

            return totalSinks == 0

                    ? 100.0

                    : 100.0 * connectedSinks()

                    / totalSinks;
        }

        public boolean isValid() {

            return shortCircuits == 0

                    && errors.isEmpty();
        }

        public boolean isComplete() {

            return isValid()

                    && disconnectedSinks() == 0;
        }
    }

    // ==========================================
    // IMMUTABLE ACCESS-AWARE ROUTING GRAPH
    // ==========================================

    public static final class AccessNetlist {

        private final PhysicalNetlist netlist;

        private final Policy policy;

        private final Map<GridPoint, List<GridPoint>>
                adjacency;

        private final Set<GridPoint> relaxedNodes;

        private final Map<GridPoint, BitRef>
                referenceOwners;

        private final Map<BitRef, List<List<GridPoint>>>
                seedPaths;

        private final Map<PinKey, List<EscapeCandidate>>
                escapeHints;

        private final Map<PinKey, EscapeCandidate>
                strictHints;

        private final Map<PinKey, EscapeCandidate>
                conditionalHints;

        private AccessNetlist(

                PhysicalNetlist netlist,

                Policy policy,

                Map<GridPoint, List<GridPoint>> adjacency,

                Set<GridPoint> relaxedNodes,

                Map<GridPoint, BitRef> referenceOwners,

                Map<BitRef, List<List<GridPoint>>> seedPaths,

                Map<PinKey, List<EscapeCandidate>> escapeHints,

                Map<PinKey, EscapeCandidate> strictHints,

                Map<PinKey, EscapeCandidate> conditionalHints
        ) {

            this.netlist = netlist;

            this.policy = policy;

            Map<GridPoint, List<GridPoint>> copied =

                    new LinkedHashMap<>();

            for (var entry : adjacency.entrySet()) {

                copied.put(

                        entry.getKey(),

                        List.copyOf(entry.getValue())
                );
            }

            this.adjacency =

                    Collections.unmodifiableMap(copied);

            this.relaxedNodes =
                    Set.copyOf(relaxedNodes);

            this.referenceOwners =
                    Map.copyOf(referenceOwners);

            this.seedPaths =
                    copyPaths(seedPaths);

            Map<PinKey, List<EscapeCandidate>> hints =

                    new LinkedHashMap<>();

            for (var entry : escapeHints.entrySet()) {

                hints.put(

                        entry.getKey(),

                        List.copyOf(entry.getValue())
                );
            }

            this.escapeHints =
                    Collections.unmodifiableMap(hints);

            this.strictHints =
                    Map.copyOf(strictHints);

            this.conditionalHints =
                    Map.copyOf(conditionalHints);
        }

        public PhysicalNetlist getNetlist() {

            return netlist;
        }

        public RoutingConfig getConfig() {

            return netlist.getConfig();
        }

        public Policy getPolicy() {

            return policy;
        }

        public Set<GridPoint> getNodes() {

            return adjacency.keySet();
        }

        public Set<GridPoint> getRelaxedNodes() {

            return relaxedNodes;
        }

        public Map<GridPoint, BitRef>
                getReferenceOwners() {

            return referenceOwners;
        }

        public Map<BitRef, List<List<GridPoint>>>
                getSeedPaths() {

            return seedPaths;
        }

        public Map<PinKey, List<EscapeCandidate>>
                getEscapeHints() {

            return escapeHints;
        }

        public List<EscapeCandidate> getEscapeHints(

                PinKey pin
        ) {

            return escapeHints.getOrDefault(

                    pin,

                    List.of()
            );
        }

        public Map<PinKey, EscapeCandidate>
                getStrictHints() {

            return strictHints;
        }

        public Map<PinKey, EscapeCandidate>
                getConditionalHints() {

            return conditionalHints;
        }

        public int nodeCount() {

            return adjacency.size();
        }

        public int relaxedNodeCount() {

            return relaxedNodes.size();
        }

        public long nodeCount(int layer) {

            return adjacency.keySet()

                    .stream()

                    .filter(point ->

                            point.layer() == layer
                    )

                    .count();
        }

        public long edgeCount() {

            return adjacency.values()

                    .stream()

                    .mapToLong(List::size)

                    .sum() / 2;
        }

        public long viaEdgeCount() {

            long count = 0;

            for (var entry :

                    adjacency.entrySet()) {

                for (GridPoint target :

                        entry.getValue()) {

                    if (target.layer()

                            != entry.getKey().layer()) {

                        count++;
                    }
                }
            }

            return count / 2;
        }

        public long overCellViaEdges() {

            long count = 0;

            for (var entry :

                    adjacency.entrySet()) {

                GridPoint source = entry.getKey();

                for (GridPoint target :

                        entry.getValue()) {

                    if (source.layer() != target.layer()

                            && (relaxedNodes.contains(source)

                            || relaxedNodes.contains(target))) {

                        count++;
                    }
                }
            }

            return count / 2;
        }

        // ======================================
        // BASIC GEOMETRY
        // ======================================

        public boolean isNodeAvailable(

                GridPoint point
        ) {

            return adjacency.containsKey(point);
        }

        public boolean isLegalStep(

                GridPoint source,

                GridPoint target
        ) {

            return adjacency.getOrDefault(

                    source,

                    List.of()

            ).contains(target);
        }

        public List<GridPoint> geometryNeighbors(

                GridPoint point
        ) {

            return adjacency.getOrDefault(

                    point,

                    List.of()
            );
        }

        // ======================================
        // ELECTRICAL PIN PROTECTION
        // ======================================

        public boolean canTraverse(

                GridPoint point,

                BitRef bit
        ) {

            if (!isNodeAvailable(point)

                    || !netlist.getNetIndex()

                    .containsKey(bit)) {

                return false;
            }

            RoutingPin pin =

                    netlist.getLocationIndex()

                    .get(point);

            return pin == null

                    || pin.getBit().equals(bit);
        }

        // ======================================
        // OCCUPANCY-AWARE NODE ACCESS
        // ======================================

        public boolean canTraverse(

                GridPoint point,

                BitRef bit,

                Map<GridPoint, BitRef> owners
        ) {

            if (!canTraverse(point, bit)) {

                return false;
            }

            BitRef owner = owners.get(point);

            return owner == null

                    || owner.equals(bit);
        }

        public List<GridPoint> getNeighbors(

                GridPoint point,

                BitRef bit
        ) {

            return getNeighbors(

                    point,

                    bit,

                    Collections.emptyMap()
            );
        }

        public List<GridPoint> getNeighbors(

                GridPoint point,

                BitRef bit,

                Map<GridPoint, BitRef> owners
        ) {

            if (!canTraverse(point, bit, owners)) {

                return List.of();
            }

            List<GridPoint> result =

                    new ArrayList<>();

            for (GridPoint target :

                    geometryNeighbors(point)) {

                if (canTraverse(

                        target,

                        bit,

                        owners)) {

                    result.add(target);
                }
            }

            return result;
        }
    }

    // ==========================================
    // COPY ROUTING STATE
    // ==========================================

    public static Map<BitRef, List<List<GridPoint>>>
            copyPaths(

                    Map<BitRef, List<List<GridPoint>>> source
            ) {

        Map<BitRef, List<List<GridPoint>>> result =

                new LinkedHashMap<>();

        for (var entry : source.entrySet()) {

            List<List<GridPoint>> copied =

                    new ArrayList<>();

            for (List<GridPoint> path :

                    entry.getValue()) {

                copied.add(List.copyOf(path));
            }

            result.put(

                    entry.getKey(),

                    List.copyOf(copied)
            );
        }

        return Collections.unmodifiableMap(result);
    }

    public static Map<BitRef, List<List<GridPoint>>>
            snapshotPaths(

                    RoutingGrid grid
            ) {

        Map<BitRef, List<List<GridPoint>>> result =

                new LinkedHashMap<>();

        for (BitRef bit : grid.getRoutedBits()) {

            result.put(

                    bit,

                    grid.getPathsForNet(bit)
            );
        }

        return copyPaths(result);
    }

    // ==========================================
    // GEOMETRY HELPERS
    // ==========================================

    private static boolean insideGate(

            GridPoint point,

            PlacedGate gate
    ) {

        return point.x() >= gate.x()

                && point.x() < gate.getRight()

                && point.y() >= gate.y()

                && point.y() < gate.getBottom();
    }

    private static boolean validOverCellResource(

            OverCellResource resource,

            PhysicalNetlist netlist,

            RoutingGrid staticGrid,

            RoutingGrid referenceGrid
    ) {

        GridPoint point = resource.location();

        if (point.layer() < 2

                || !netlist.getConfig().isValidNode(

                        point.x(),

                        point.y(),

                        point.layer())

                || !staticGrid.isBlocked(point)

                || !referenceGrid.isBlocked(point)

                || netlist.getLocationIndex()

                .containsKey(point)

                || referenceGrid.getWireOwner(point)

                .isPresent()) {

            return false;
        }

        for (PlacedGate gate :

                netlist.getPlacedGates()) {

            if (gate.instanceName()

                    .equals(resource.gateName())

                    && gate.gateType()

                    .equals(resource.gateType())

                    && insideGate(point, gate)) {

                return true;
            }
        }

        return false;
    }

    private static boolean legalGeometryMove(

            RoutingConfig config,

            GridPoint from,

            GridPoint to,

            Set<GridPoint> relaxed,

            Policy policy
    ) {

        if (!config.canMove(

                from.x(),

                from.y(),

                from.layer(),

                to.x(),

                to.y(),

                to.layer())) {

            return false;
        }

        boolean via =

                from.layer() != to.layer();

        boolean touchesOverCell =

                relaxed.contains(from)

                || relaxed.contains(to);

        if (via && touchesOverCell) {

            return policy.allowsOverCellVias()

                    && from.layer() >= 2

                    && to.layer() >= 2;
        }

        return true;
    }

    // ==========================================
    // BUILD ACCESS-AWARE GRAPH
    // ==========================================

    public AccessNetlist build(

            PhysicalNetlist netlist,

            RoutingGrid referenceGrid,

            PlanningResult escapes,

            RoutingResourcePlanner.Result resources,

            Policy policy
    ) {

        Objects.requireNonNull(policy);

        if (!netlist.getModuleName()

                .equals(escapes.module())

                || !netlist.getModuleName()

                .equals(resources.module())) {

            throw new IllegalArgumentException(

                    "Access-aware netlist module mismatch"
            );
        }

        RoutingConfig config =
                netlist.getConfig();

        RoutingGrid staticGrid =

                RoutingGrid.fromPhysicalNetlist(netlist);

        Set<GridPoint> relaxed =

                new LinkedHashSet<>();

        for (OverCellResource resource :

                resources.overCellResources()) {

            if (!validOverCellResource(

                    resource,

                    netlist,

                    staticGrid,

                    referenceGrid)) {

                throw new IllegalArgumentException(

                        "Invalid over-cell proposal: "

                        + resource.location()
                );
            }

            if (policy.opensLayer(

                    resource.location().layer())) {

                relaxed.add(resource.location());
            }
        }

        Set<GridPoint> available =

                new LinkedHashSet<>();

        for (int layer = 0;

                layer < config.getLayerCount();

                layer++) {

            for (int y = 0;

                    y < config.getGridHeight();

                    y++) {

                for (int x = 0;

                        x < config.getGridWidth();

                        x++) {

                    if (!config.isValidNode(x, y, layer)) {

                        continue;
                    }

                    GridPoint point =

                            new GridPoint(x, y, layer);

                    if (!staticGrid.isBlocked(point)

                            || relaxed.contains(point)) {

                        available.add(point);
                    }
                }
            }
        }

        Map<GridPoint, List<GridPoint>> graph =

                new LinkedHashMap<>();

        for (GridPoint source : available) {

            List<GridPoint> neighbors =

                    new ArrayList<>();

            for (int[] delta : DELTAS) {

                int x = source.x() + delta[0];

                int y = source.y() + delta[1];

                int layer =

                        source.layer() + delta[2];

                if (!config.isValidNode(

                        x,

                        y,

                        layer)) {

                    continue;
                }

                GridPoint target =

                        new GridPoint(x, y, layer);

                if (!available.contains(target)) {

                    continue;
                }

                if (legalGeometryMove(

                        config,

                        source,

                        target,

                        relaxed,

                        policy)) {

                    neighbors.add(target);
                }
            }

            neighbors.sort(POINT_ORDER);

            graph.put(

                    source,

                    List.copyOf(neighbors)
            );
        }

        Map<PinKey, List<EscapeCandidate>> hints =

                new LinkedHashMap<>();

        for (PinPlan plan : escapes.plans()) {

            hints.put(

                    plan.pin().key(),

                    plan.candidates()
            );
        }

        return new AccessNetlist(

                netlist,

                policy,

                graph,

                relaxed,

                referenceGrid.getWireOwners(),

                snapshotPaths(referenceGrid),

                hints,

                resources.strictPlan().selectedPaths(),

                resources.conditionalPlan().selectedPaths()
        );
    }

    // ==========================================
    // INDEPENDENT PATH GRAPH REACHABILITY
    // ==========================================

    private static Set<GridPoint> reachable(

            Map<GridPoint, Set<GridPoint>> graph,

            GridPoint source
    ) {

        Set<GridPoint> visited =

                new LinkedHashSet<>();

        Deque<GridPoint> queue =

                new ArrayDeque<>();

        visited.add(source);

        queue.add(source);

        while (!queue.isEmpty()) {

            GridPoint current = queue.removeFirst();

            for (GridPoint target :

                    graph.getOrDefault(

                            current,

                            Collections.emptySet()
                    )) {

                if (visited.add(target)) {

                    queue.addLast(target);
                }
            }
        }

        return visited;
    }

    // ==========================================
    // INDEPENDENT ROUTING VALIDATOR
    // ==========================================

    public static Audit audit(

            AccessNetlist access,

            Map<BitRef, List<List<GridPoint>>> routes
    ) {

        PhysicalNetlist netlist =
                access.getNetlist();

        List<String> errors =
                new ArrayList<>();

        Map<GridPoint, BitRef> owners =

                new LinkedHashMap<>();

        Set<PinKey> connected =
                new LinkedHashSet<>();

        int shorts = 0;

        int totalSinks = 0;

        int completeNets = 0;

        int openNets = 0;

        long wireLength = 0;

        long vias = 0;

        for (BitRef bit : routes.keySet()) {

            if (!netlist.getNetIndex()

                    .containsKey(bit)) {

                errors.add(

                        "Unknown electrical net: " + bit
                );
            }
        }

        for (RoutingNet net : netlist.getNets()) {

            BitRef bit = net.getBit();

            List<List<GridPoint>> paths =

                    routes.getOrDefault(

                            bit,

                            List.of()
                    );

            if (!net.isRoutable()) {

                if (!paths.isEmpty()) {

                    errors.add(

                            "Unsupported net owns routes: "

                            + net.getName()
                    );
                }

                continue;
            }

            totalSinks += net.getSinks().size();

            GridPoint driver =

                    net.getPrimaryDriver()

                    .orElseThrow()

                    .getLocation();

            Map<GridPoint, Set<GridPoint>> graph =

                    new LinkedHashMap<>();

            Set<Edge> edges =

                    new HashSet<>();

            for (List<GridPoint> path : paths) {

                if (path.isEmpty()) {

                    errors.add(

                            "Empty route path: "

                            + net.getName()
                    );

                    continue;
                }

                for (int i = 0;

                        i < path.size();

                        i++) {

                    GridPoint point = path.get(i);

                    if (!access.canTraverse(point, bit)) {

                        errors.add(

                                "Illegal routing node: "

                                + bit + " " + point
                        );
                    }

                    RoutingPin pin =

                            netlist.getLocationIndex()

                            .get(point);

                    if (pin != null

                            && !pin.getBit().equals(bit)) {

                        shorts++;

                        errors.add(

                                "Foreign pin access: "

                                + pin.getKey()
                        );
                    }

                    BitRef previous =

                            owners.putIfAbsent(

                                    point,

                                    bit
                            );

                    if (previous != null

                            && !previous.equals(bit)) {

                        shorts++;

                        errors.add(

                                "Cross-net overlap: " + point
                        );
                    }

                    graph.computeIfAbsent(

                            point,

                            key -> new LinkedHashSet<>()
                    );

                    if (i > 0) {

                        GridPoint prior =

                                path.get(i - 1);

                        if (!access.isLegalStep(

                                prior,

                                point)) {

                            errors.add(

                                    "Illegal route movement: "

                                    + prior + " -> " + point
                            );

                            continue;
                        }

                        graph.computeIfAbsent(

                                prior,

                                key -> new LinkedHashSet<>()

                        ).add(point);

                        graph.get(point).add(prior);

                        edges.add(

                                new Edge(prior, point)
                        );
                    }
                }
            }

            for (Edge edge : edges) {

                if (edge.isVia()) {

                    vias++;

                } else {

                    wireLength++;
                }
            }

            Set<GridPoint> visited =

                    reachable(graph, driver);

            if (!visited.containsAll(

                    graph.keySet())) {

                errors.add(

                        "Disconnected route fragment: "

                        + net.getName()
                );
            }

            boolean complete = true;

            for (RoutingPin sink :

                    net.getSinks()) {

                if (visited.contains(

                        sink.getLocation())) {

                    connected.add(sink.getKey());

                } else {

                    complete = false;
                }
            }

            if (complete) {

                completeNets++;

            } else {

                openNets++;
            }
        }

        long overCellNodes =

                owners.keySet()

                .stream()

                .filter(

                        access.getRelaxedNodes()::contains
                )

                .count();

        return new Audit(

                connected,

                totalSinks,

                completeNets,

                openNets,

                wireLength,

                vias,

                shorts,

                errors,

                owners,

                overCellNodes
        );
    }

    // ==========================================
    // ACCESS REACHABILITY RECORD
    // ==========================================

    public record SinkReachability(

            BitRef bit,

            String netName,

            PinKey sink,

            boolean connectedInSeed,

            boolean staticReachable,

            boolean occupiedReachable
    ) {
    }

    // ==========================================
    // COMPLETE GRAPH REACHABILITY RESULT
    // ==========================================

    public record ReachabilityResult(

            Policy policy,

            List<SinkReachability> sinks,

            double elapsedMilliseconds
    ) {

        public ReachabilityResult {

            sinks = List.copyOf(sinks);
        }

        public long staticReachableCount() {

            return sinks.stream()

                    .filter(

                            SinkReachability::staticReachable
                    )

                    .count();
        }

        public long occupiedReachableCount() {

            return sinks.stream()

                    .filter(

                            SinkReachability::occupiedReachable
                    )

                    .count();
        }

        public long additionalReachableSinks() {

            return sinks.stream()

                    .filter(sink ->

                            !sink.connectedInSeed()

                            && sink.occupiedReachable()
                    )

                    .count();
        }

        public Set<PinKey> occupiedReachablePins() {

            Set<PinKey> result =

                    new LinkedHashSet<>();

            for (SinkReachability sink : sinks) {

                if (sink.occupiedReachable()) {

                    result.add(sink.sink());
                }
            }

            return Collections.unmodifiableSet(result);
        }
    }

    // ==========================================
    // GEOMETRIC REACHABILITY SEARCH
    // ==========================================

    public static Set<GridPoint> searchReachable(

            AccessNetlist access,

            GridPoint source,

            BitRef bit,

            Map<GridPoint, BitRef> owners
    ) {

        Set<GridPoint> visited =
                new LinkedHashSet<>();

        if (!access.canTraverse(

                source,

                bit,

                owners)) {

            return visited;
        }

        Deque<GridPoint> queue =
                new ArrayDeque<>();

        queue.add(source);

        visited.add(source);

        while (!queue.isEmpty()) {

            GridPoint current =

                    queue.removeFirst();

            for (GridPoint next :

                    access.getNeighbors(

                            current,

                            bit,

                            owners)) {

                if (visited.add(next)) {

                    queue.addLast(next);
                }
            }
        }

        return visited;
    }

    public static ReachabilityResult analyzeReachability(

            AccessNetlist access
    ) {

        long start = System.nanoTime();

        Audit seedAudit =

                audit(access, access.getSeedPaths());

        if (!seedAudit.isValid()) {

            throw new IllegalStateException(

                    "Reference route validation failed"
            );
        }

        List<SinkReachability> results =

                new ArrayList<>();

        for (RoutingNet net :

                access.getNetlist().getNets()) {

            if (!net.isRoutable()) {

                continue;
            }

            GridPoint driver =

                    net.getPrimaryDriver()

                    .orElseThrow()

                    .getLocation();

            Set<GridPoint> staticReach =

                    searchReachable(

                            access,

                            driver,

                            net.getBit(),

                            Collections.emptyMap()
                    );

            Set<GridPoint> occupiedReach =

                    searchReachable(

                            access,

                            driver,

                            net.getBit(),

                            access.getReferenceOwners()
                    );

            for (RoutingPin sink :

                    net.getSinks()) {

                results.add(

                        new SinkReachability(

                                net.getBit(),

                                net.getName(),

                                sink.getKey(),

                                seedAudit.connectedPins()

                                .contains(sink.getKey()),

                                staticReach.contains(

                                        sink.getLocation()
                                ),

                                occupiedReach.contains(

                                        sink.getLocation()
                                )
                        )
                );
            }
        }

        double elapsed =

                (System.nanoTime() - start)

                / 1_000_000.0;

        return new ReachabilityResult(

                access.getPolicy(),

                results,

                elapsed
        );
    }

    // ==========================================
    // SCENARIO RESULT
    // ==========================================

    public record Scenario(

            AccessNetlist access,

            Audit seedAudit,

            ReachabilityResult reachability
    ) {
    }

    // ==========================================
    // GRAPH CONSISTENCY VALIDATION
    // ==========================================

    public static boolean validateGraph(

            AccessNetlist access
    ) {

        RoutingConfig config =
                access.getConfig();

        for (GridPoint source :

                access.getNodes()) {

            if (!config.isValidNode(

                    source.x(),

                    source.y(),

                    source.layer())) {

                return false;
            }

            List<GridPoint> neighbors =

                    access.geometryNeighbors(source);

            if (new HashSet<>(neighbors).size()

                    != neighbors.size()) {

                return false;
            }

            for (GridPoint target : neighbors) {

                int distance =

                        Math.abs(source.x() - target.x())

                        + Math.abs(source.y() - target.y())

                        + Math.abs(

                                source.layer()

                                - target.layer()
                        );

                if (distance != 1

                        || !access.isNodeAvailable(target)

                        || !access.isLegalStep(target, source)

                        || !legalGeometryMove(

                                config,

                                source,

                                target,

                                access.getRelaxedNodes(),

                                access.getPolicy())) {

                    return false;
                }
            }
        }

        return true;
    }

    // ==========================================
    // REPORT UTILITIES
    // ==========================================

    private static String csv(Object... values) {

        StringJoiner row =

                new StringJoiner(",");

        for (Object value : values) {

            String text =
                    String.valueOf(value);

            row.add(

                    "\""

                    + text.replace("\"", "\"\"")

                    + "\""
            );
        }

        return row.toString();
    }

    private static String format(double value) {

        return String.format(

                Locale.US,

                "%.4f",

                value
        );
    }

    // ==========================================
    // SUMMARY REPORT
    // ==========================================

    public static String createSummary(

            List<Scenario> scenarios
    ) {

        StringBuilder report =
                new StringBuilder();

        report.append(

                "==========================================\n"

                + "SILICONROUTE V16 - ACCESS-AWARE NETLIST\n"

                + "==========================================\n\n"
        );

        AccessNetlist baseline =
                scenarios.get(0).access();

        Audit reference =
                scenarios.get(0).seedAudit();

        report.append("Module: ")

                .append(

                        baseline.getNetlist()

                        .getModuleName()
                )

                .append('\n');

        report.append("Logical gates: ")

                .append(

                        baseline.getNetlist()

                        .getGateCount()
                )

                .append('\n');

        report.append("Electrical nets: ")

                .append(

                        baseline.getNetlist()

                        .getNetCount()
                )

                .append('\n');

        report.append("Physical pins: ")

                .append(

                        baseline.getNetlist()

                        .getPinCount()
                )

                .append("\n\n");

        report.append("ACTUAL V15 REFERENCE\n");

        report.append(

                "------------------------------------------\n"
        );

        report.append("Connected sinks: ")

                .append(reference.connectedSinks())

                .append('\n');

        report.append("Disconnected sinks: ")

                .append(reference.disconnectedSinks())

                .append('\n');

        report.append("Connectivity: ")

                .append(format(reference.connectivity()))

                .append("%\n");

        report.append("Complete nets: ")

                .append(reference.fullyRoutedNets())

                .append('\n');

        report.append("Wire length: ")

                .append(reference.wireLength())

                .append('\n');

        report.append("Vias: ")

                .append(reference.vias())

                .append("\n\n");

        report.append("ROUTING GRAPH SCENARIOS\n");

        report.append(

                "------------------------------------------\n"
        );

        for (Scenario scenario : scenarios) {

            AccessNetlist access =
                    scenario.access();

            Audit audit =
                    scenario.seedAudit();

            ReachabilityResult reach =

                    scenario.reachability();

            report.append("\nPolicy: ")

                    .append(access.getPolicy())

                    .append('\n');

            report.append("Available nodes: ")

                    .append(access.nodeCount())

                    .append('\n');

            report.append("Added over-cell nodes: ")

                    .append(access.relaxedNodeCount())

                    .append('\n');

            report.append("Graph edges: ")

                    .append(access.edgeCount())

                    .append('\n');

            report.append("Via edges: ")

                    .append(access.viaEdgeCount())

                    .append('\n');

            report.append("Over-cell via edges: ")

                    .append(access.overCellViaEdges())

                    .append('\n');

            report.append("Seed connected sinks: ")

                    .append(audit.connectedSinks())

                    .append('\n');

            report.append("Seed integrity: ")

                    .append(

                            audit.isValid()

                            ? "PASSED"

                            : "FAILED"
                    )

                    .append('\n');

            report.append("Statically reachable sinks: ")

                    .append(

                            reach.staticReachableCount()
                    )

                    .append('\n');

            report.append("Occupied-graph reachable sinks: ")

                    .append(

                            reach.occupiedReachableCount()
                    )

                    .append('\n');

            report.append("Additional reachable sinks: ")

                    .append(

                            reach.additionalReachableSinks()
                    )

                    .append('\n');

            report.append("Reachability time: ")

                    .append(

                            format(
                                    reach.elapsedMilliseconds()
                            )
                    )

                    .append(" ms\n");
        }

        report.append("\nFINAL ACCESS-AWARE STATUS\n");

        report.append(

                "------------------------------------------\n"
        );

        report.append(

                "Logical connectivity: PRESERVED\n"

                + "Physical pin identities: PRESERVED\n"

                + "Original routing: PRESERVED\n"

                + "Experimental routing graphs: BUILT\n"

                + "Original grid obstacle removal: NOT PERFORMED\n"

                + "New full routes: NOT PERFORMED\n"

                + "Reachability does not reserve resources.\n"

                + "Technology legality: NOT ESTABLISHED\n"

                + "Manufacturing sign-off: NOT PERFORMED\n"
        );

        return report.toString();
    }

    // ==========================================
    // REPORT EXPORT
    // ==========================================

    private static void write(

            List<Path> files,

            String filename,

            List<String> rows

    ) throws IOException {

        Path file =
                OUTPUT.resolve(filename);

        Files.write(

                file,

                rows,

                StandardCharsets.UTF_8
        );

        files.add(file);
    }

    public static List<Path> export(

            List<Scenario> scenarios

    ) throws IOException {

        Files.createDirectories(OUTPUT);

        List<Path> files =
                new ArrayList<>();

        Path summary =

                OUTPUT.resolve(

                        "alu_access_netlist_summary.txt"
                );

        Files.writeString(

                summary,

                createSummary(scenarios),

                StandardCharsets.UTF_8
        );

        files.add(summary);

        List<String> comparison =
                new ArrayList<>();

        comparison.add(

                "Policy,Available_Nodes,Added_Nodes,"
                + "Graph_Edges,Via_Edges,Overcell_Via_Edges,"
                + "Seed_Connected,Static_Reachable,"
                + "Occupied_Reachable,Additional_Reachable,"
                + "Shorts,Integrity_Errors,Elapsed_ms"
        );

        List<String> layerRows =
                new ArrayList<>();

        layerRows.add(

                "Policy,Layer,Available_Nodes,"
                + "Relaxed_Nodes"
        );

        List<String> reachRows =
                new ArrayList<>();

        reachRows.add(

                "Policy,Bit,Net,Sink_Pin,Connected_In_Seed,"
                + "Static_Reachable,Occupied_Reachable"
        );

        List<String> relaxedRows =
                new ArrayList<>();

        relaxedRows.add(

                "Policy,X,Y,Layer,Technology_Status"
        );

        for (Scenario scenario : scenarios) {

            AccessNetlist access =
                    scenario.access();

            Audit audit =
                    scenario.seedAudit();

            ReachabilityResult reach =
                    scenario.reachability();

            comparison.add(

                    csv(

                            access.getPolicy(),

                            access.nodeCount(),

                            access.relaxedNodeCount(),

                            access.edgeCount(),

                            access.viaEdgeCount(),

                            access.overCellViaEdges(),

                            audit.connectedSinks(),

                            reach.staticReachableCount(),

                            reach.occupiedReachableCount(),

                            reach.additionalReachableSinks(),

                            audit.shortCircuits(),

                            audit.errors().size(),

                            reach.elapsedMilliseconds()
                    )
            );

            for (int layer = 0;

                    layer < access.getConfig()

                    .getLayerCount();

                    layer++) {

                final int currentLayer = layer;

                long relaxed =

                        access.getRelaxedNodes()

                        .stream()

                        .filter(point ->

                                point.layer() == currentLayer
                        )

                        .count();

                layerRows.add(

                        csv(

                                access.getPolicy(),

                                layer,

                                access.nodeCount(layer),

                                relaxed
                        )
                );
            }

            for (SinkReachability sink :

                    reach.sinks()) {

                reachRows.add(

                        csv(

                                access.getPolicy(),

                                sink.bit(),

                                sink.netName(),

                                sink.sink(),

                                sink.connectedInSeed(),

                                sink.staticReachable(),

                                sink.occupiedReachable()
                        )
                );
            }

            List<GridPoint> sorted =

                    new ArrayList<>(

                            access.getRelaxedNodes()
                    );

            sorted.sort(POINT_ORDER);

            for (GridPoint point : sorted) {

                relaxedRows.add(

                        csv(

                                access.getPolicy(),

                                point.x(),

                                point.y(),

                                point.layer(),

                                "HYPOTHETICAL"
                        )
                );
            }
        }

        write(

                files,

                "alu_access_scenario_comparison.csv",

                comparison
        );

        write(

                files,

                "alu_access_layer_capacity.csv",

                layerRows
        );

        write(

                files,

                "alu_access_sink_reachability.csv",

                reachRows
        );

        write(

                files,

                "alu_access_relaxed_nodes.csv",

                relaxedRows
        );

        AccessNetlist baseline =
                scenarios.get(0).access();

        List<String> hints =
                new ArrayList<>();

        hints.add(

                "Pin_Key,Bit,Candidate_Rank,Status,"
                + "Moves,Vias,Blockers,"
                + "Strict_Selected,Conditional_Selected"
        );

        for (var entry :

                baseline.getEscapeHints()

                .entrySet()) {

            PinKey key = entry.getKey();

            List<EscapeCandidate> candidates =

                    entry.getValue();

            for (int i = 0;

                    i < candidates.size();

                    i++) {

                EscapeCandidate candidate =

                        candidates.get(i);

                hints.add(

                        csv(

                                key,

                                candidate.bit(),

                                i + 1,

                                candidate.status(),

                                candidate.moves(),

                                candidate.vias(),

                                candidate.blockerCount(),

                                candidate.equals(

                                        baseline.getStrictHints()

                                        .get(key)
                                ),

                                candidate.equals(

                                        baseline.getConditionalHints()

                                        .get(key)
                                )
                        )
                );
            }
        }

        write(

                files,

                "alu_access_pin_hints.csv",

                hints
        );

        List<String> seedRows =
                new ArrayList<>();

        seedRows.add(

                "Bit,Path_Index,Point_Index,X,Y,Layer"
        );

        for (var entry :

                baseline.getSeedPaths()

                .entrySet()) {

            List<List<GridPoint>> paths =
                    entry.getValue();

            for (int i = 0;

                    i < paths.size();

                    i++) {

                List<GridPoint> path = paths.get(i);

                for (int j = 0;

                        j < path.size();

                        j++) {

                    GridPoint point = path.get(j);

                    seedRows.add(

                            csv(

                                    entry.getKey(),

                                    i,

                                    j,

                                    point.x(),

                                    point.y(),

                                    point.layer()
                            )
                    );
                }
            }
        }

        write(

                files,

                "alu_access_seed_paths.csv",

                seedRows
        );

        return List.copyOf(files);
    }

    // ==========================================
    // TEST UTILITIES
    // ==========================================

    private static void check(

            boolean condition,

            String description
    ) {

        if (!condition) {

            System.out.printf(

                    "TEST %02d FAILED | %s%n",

                    passedTests + 1,

                    description
            );

            throw new AssertionError(description);
        }

        passedTests++;

        System.out.printf(

                "TEST %02d PASSED | %s%n",

                passedTests,

                description
        );
    }

    // ==========================================
    // MAIN INTEGRATION TEST
    // ==========================================

    public static void main(

            String[] args

    ) throws Exception {

        passedTests = 0;

        long start = System.nanoTime();

        System.out.println(

                "=========================================="
        );

        System.out.println(

                "SILICONROUTE V16 - ACCESS-AWARE NETLIST"
        );

        System.out.println(

                "DAY 17 - STEP 4"
        );

        System.out.println(

                "=========================================="
        );

        Path previousReport =

                EDA.resolve("routing_resource_reports")

                .resolve("alu_routing_resource_summary.txt");

        byte[] previousBytes =

                Files.readAllBytes(previousReport);

        PlacementOptimizationVisualizer.Data data =

                PlacementOptimizationVisualizer.loadData();

        YosysDesign alu =

                new YosysNetlistImporter()

                .importNetlist(

                        EDA.resolve("alu_4bit.json")
                );

        PhysicalNetlist automatic =

                PhysicalNetlistBuilder.build(alu);

        RoutingConfig config =

                automatic.getConfig()

                .withLayerCount(4)

                .withSearchLimits(250000, 4);

        PhysicalNetlist reference =

                PhysicalNetlistBuilder.build(

                        alu,

                        config
                );

        List<PlacedGate> placement =

                PlacementLegalizer.loadPlacement(

                        JOINT.resolve(

                                "alu_joint_selected_placement.csv"
                        ),

                        reference.getPlacedGates()
                );

        PhysicalNetlist selected =

                new PlacementRoutingBridge()

                .rebuild(

                        alu,

                        reference,

                        placement
                );

        RoutingGrid grid =

                PinAccessAnalyzer.replay(

                        selected,

                        data.selected()
                );

        Set<PinKey> connected =

                new LinkedHashSet<>();

        Set<String> names =

                data.selected()

                .audit()

                .connectedPins();

        for (RoutingPin pin :

                selected.getPins()) {

            if (names.contains(

                    pin.getKey().toString())) {

                connected.add(pin.getKey());
            }
        }

        Map<GridPoint, BitRef> originalOwners =

                Map.copyOf(grid.getWireOwners());

        Set<GridPoint> originalObstacles =

                Set.copyOf(grid.getObstacles());

        Map<BitRef, List<List<GridPoint>>> originalPaths =

                snapshotPaths(grid);

        PinAccessAnalyzer.Result analysis =

                new PinAccessAnalyzer()

                .analyze(

                        "OPTIMIZED",

                        selected,

                        grid,

                        connected
                );

        PlanningResult escapes =

                new PinEscapePlanner()

                .plan(

                        selected,

                        grid,

                        analysis
                );

        RoutingResourcePlanner.Result resources =

                new RoutingResourcePlanner()

                .plan(

                        selected,

                        grid,

                        analysis,

                        escapes
                );

        AccessAwareNetlistBuilder builder =

                new AccessAwareNetlistBuilder();

        List<Scenario> scenarios =

                new ArrayList<>();

        for (Policy policy : Policy.values()) {

            System.out.println(

                    "\nBUILDING POLICY: " + policy
            );

            AccessNetlist access =

                    builder.build(

                            selected,

                            grid,

                            escapes,

                            resources,

                            policy
                    );

            Audit audit =

                    audit(

                            access,

                            access.getSeedPaths()
                    );

            ReachabilityResult reach =

                    analyzeReachability(access);

            scenarios.add(

                    new Scenario(

                            access,

                            audit,

                            reach
                    )
            );

            System.out.println(

                    "Available nodes: "

                    + access.nodeCount()
            );

            System.out.println(

                    "Seed connected sinks: "

                    + audit.connectedSinks()
            );

            System.out.println(

                    "Additional reachable sinks: "

                    + reach.additionalReachableSinks()
            );
        }

        AccessNetlist baseline =

                scenarios.get(0).access();

        AccessNetlist m4 =

                scenarios.get(1).access();

        AccessNetlist planar =

                scenarios.get(2).access();

        AccessNetlist upperVias =

                scenarios.get(3).access();

        Audit seed =

                scenarios.get(0).seedAudit();

        System.out.println(

                "\nRUNNING ACCESS-AWARE INTEGRATION TESTS\n"
        );

        // TEST 01

        check(

                selected.getGateCount() == 119

                && selected.getNetCount() == 130

                && selected.getPinCount() == 375,

                "ALU hardware inventory preserved"
        );

        // TEST 02

        check(

                seed.isValid()

                && seed.connectedSinks() == 137

                && seed.disconnectedSinks() == 108

                && seed.fullyRoutedNets() == 48

                && seed.wireLength() == 3309

                && seed.vias() == 394,

                "Actual V15 seed routing reproduced"
        );

        // TEST 03

        check(

                resources.strictPlan()

                .assignedConnections() == 14

                && resources.conditionalPlan()

                .assignedConnections() == 74,

                "Actual resource allocation reference"
        );

        // TEST 04

        check(

                resources.potentialOverCellNodes() == 2034,

                "Actual upper-layer resource reference"
        );

        // TEST 05

        check(

                baseline.nodeCount() == 7809

                && baseline.relaxedNodeCount() == 0,

                "Original routing geometry"
        );

        // TEST 06

        check(

                m4.nodeCount() == 8826

                && m4.relaxedNodeCount() == 1017,

                "M4 over-cell capacity"
        );

        // TEST 07

        check(

                planar.nodeCount() == 9843

                && upperVias.nodeCount() == 9843

                && upperVias.relaxedNodeCount() == 2034,

                "Combined M3 and M4 capacity"
        );

        // TEST 08

        check(

                upperVias.getRelaxedNodes()

                .stream()

                .allMatch(point ->

                        point.layer() >= 2),

                "Lower-layer gate obstacles preserved"
        );

        // TEST 09

        check(

                upperVias.getRelaxedNodes()

                .stream()

                .allMatch(point ->

                        grid.isBlocked(point)

                        && !selected.getLocationIndex()

                        .containsKey(point)

                        && grid.getWireOwner(point)

                        .isEmpty()),

                "Only approved over-cell proposals included"
        );

        // TEST 10

        check(

                scenarios.stream()

                .allMatch(scenario ->

                        scenario.access().nodeCount()

                        == 7809

                        + scenario.access().relaxedNodeCount()),

                "Scenario capacity accounting"
        );

        // TEST 11

        check(

                scenarios.stream()

                .allMatch(scenario ->

                        validateGraph(scenario.access())),

                "Independent routing graph validation"
        );

        // TEST 12

        RoutingGrid staticGrid =

                RoutingGrid.fromPhysicalNetlist(selected);

        long staticNodes = 0;

        boolean originalGeometry = true;

        for (int layer = 0;

                layer < config.getLayerCount();

                layer++) {

            for (int y = 0;

                    y < config.getGridHeight();

                    y++) {

                for (int x = 0;

                        x < config.getGridWidth();

                        x++) {

                    GridPoint point =

                            new GridPoint(x, y, layer);

                    boolean available =

                            !staticGrid.isBlocked(point);

                    if (available) {

                        staticNodes++;
                    }

                    if (available !=

                            baseline.isNodeAvailable(point)) {

                        originalGeometry = false;
                    }
                }
            }
        }

        check(

                originalGeometry

                && staticNodes == 7809,

                "Baseline geometry matches original grid"
        );

        // TEST 13

        check(

                scenarios.stream()

                .allMatch(scenario ->

                        selected.getPins()

                        .stream()

                        .allMatch(pin ->

                                scenario.access().canTraverse(

                                        pin.getLocation(),

                                        pin.getBit()
                                ))),

                "All physical pins remain accessible to own nets"
        );

        // TEST 14

        RoutingPin firstPin =

                selected.getPins().get(0);

        BitRef foreignBit =

                selected.getNets()

                .stream()

                .map(RoutingNet::getBit)

                .filter(bit ->

                        !bit.equals(firstPin.getBit()))

                .findFirst()

                .orElseThrow();

        check(

                scenarios.stream()

                .noneMatch(scenario ->

                        scenario.access().canTraverse(

                                firstPin.getLocation(),

                                foreignBit
                        )),

                "Foreign electrical pins protected"
        );

        // TEST 15

        check(

                upperVias.getRelaxedNodes()

                .stream()

                .noneMatch(

                        baseline::isNodeAvailable
                ),

                "Experimental resources isolated from baseline"
        );

        // TEST 16

        check(

                baseline.overCellViaEdges() == 0

                && m4.overCellViaEdges() == 0

                && planar.overCellViaEdges() == 0,

                "Conservative via restrictions verified"
        );

        // TEST 17

        check(

                upperVias.overCellViaEdges() > 0

                && upperVias.edgeCount()

                >= planar.edgeCount(),

                "Experimental upper-layer via access"
        );

        // TEST 18

        check(

                scenarios.stream()

                .allMatch(scenario ->

                        scenario.seedAudit().equals(seed)

                        && scenario.seedAudit().owners()

                        .equals(originalOwners)),

                "Exact seed ownership and connectivity preserved"
        );

        // TEST 19

        Audit invalid =

                audit(

                        upperVias,

                        Map.of(

                                foreignBit,

                                List.of(

                                        List.of(

                                                firstPin.getLocation()
                                        )
                                )
                        )
                );

        check(

                !invalid.isValid()

                && invalid.shortCircuits() > 0,

                "Independent foreign-pin short detection"
        );

        // TEST 20

        check(

                scenarios.stream()

                .allMatch(scenario ->

                        scenario.reachability()

                        .occupiedReachablePins()

                        .containsAll(seed.connectedPins())),

                "All original connected sinks remain reachable"
        );

        // TEST 21

        check(

                scenarios.stream()

                .allMatch(scenario ->

                        scenario.reachability()

                        .staticReachableCount() == 245),

                "Complete static ALU sink reachability"
        );

        // TEST 22

        check(

                scenarios.get(0)

                .reachability()

                .occupiedReachableCount() == 137,

                "Baseline occupied reachability reproduced"
        );

        // TEST 23

        boolean monotonic = true;

        for (int i = 1;

                i < scenarios.size();

                i++) {

            if (!scenarios.get(i)

                    .reachability()

                    .occupiedReachablePins()

                    .containsAll(

                            scenarios.get(i - 1)

                            .reachability()

                            .occupiedReachablePins())) {

                monotonic = false;
            }
        }

        check(

                monotonic,

                "Expanded geometry reachability is nonregressive"
        );

        // TEST 24

        long hintCount =

                baseline.getEscapeHints()

                .values()

                .stream()

                .mapToLong(List::size)

                .sum();

        boolean validHints = true;

        for (List<EscapeCandidate> candidates :

                baseline.getEscapeHints().values()) {

            for (EscapeCandidate candidate : candidates) {

                for (int i = 0;

                        i < candidate.path().size();

                        i++) {

                    GridPoint point =

                            candidate.path().get(i);

                    if (!baseline.canTraverse(

                            point,

                            candidate.bit())) {

                        validHints = false;
                    }

                    if (i > 0

                            && !baseline.isLegalStep(

                                    candidate.path().get(i - 1),

                                    point)) {

                        validHints = false;
                    }
                }
            }
        }

        check(

                hintCount == 281

                && validHints

                && baseline.getStrictHints().size() == 27

                && baseline.getConditionalHints().size() == 131,

                "All previous pin access hints integrated"
        );

        // TEST 25

        check(

                originalOwners.equals(grid.getWireOwners())

                && originalObstacles.equals(grid.getObstacles())

                && originalPaths.equals(snapshotPaths(grid))

                && grid.validateGrid().isEmpty(),

                "Original V15 routing grid unchanged"
        );

        List<Path> files = export(scenarios);

        // TEST 26

        check(

                files.size() == 7

                && files.stream()

                .allMatch(Files::isRegularFile),

                "Seven access-aware reports exported"
        );

        // TEST 27

        check(

                Arrays.equals(

                        previousBytes,

                        Files.readAllBytes(previousReport)),

                "Previous resource planning report preserved"
        );

        // TEST 28

        check(

                Files.readAllLines(

                        OUTPUT.resolve(

                                "alu_access_sink_reachability.csv"

                        )

                ).size() == 981

                && Files.readAllLines(

                        OUTPUT.resolve(

                                "alu_access_pin_hints.csv"

                        )

                ).size() == 282,

                "Complete reachability and pin hint export accounting"
        );

        System.out.println();

        System.out.println(

                createSummary(scenarios)
        );

        System.out.println(

                "=========================================="
        );

        System.out.println(

                "FINAL ACCESS-AWARE VERIFICATION REPORT"
        );

        System.out.println(

                "=========================================="
        );

        System.out.println(

                "ALL " + passedTests

                + " ACCESS-AWARE NETLIST TESTS PASSED!"
        );

        System.out.println(

                "119 LOGIC GATES: PRESERVED"
        );

        System.out.println(

                "130 ELECTRICAL NETS: PRESERVED"
        );

        System.out.println(

                "375 PHYSICAL PINS: PRESERVED"
        );

        System.out.println(

                "281 ESCAPE CANDIDATES: INTEGRATED"
        );

        System.out.println(

                "FOUR EXPERIMENTAL ROUTING MODELS: VERIFIED"
        );

        System.out.println(

                "7809 ORIGINAL ROUTING NODES: VERIFIED"
        );

        System.out.println(

                "9843 EXPERIMENTAL ROUTING NODES: VERIFIED"
        );

        System.out.println(

                "ACTUAL 55.9184% ALU REFERENCE: PRESERVED"
        );

        System.out.println(

                "NEW FULL ROUTING: NOT PERFORMED"
        );

        System.out.println(

                "REPORTS EXPORTED: " + files.size()
        );

        for (Path file : files) {

            System.out.println(

                    "EXPORTED: " + file.getFileName()
            );
        }

        System.out.printf(

                Locale.US,

                "TOTAL EXECUTION TIME: %.3f seconds%n",

                (System.nanoTime() - start)

                / 1_000_000_000.0
        );

        System.out.println(

                "=========================================="
        );

        System.out.println(

                "ACCESS-AWARE NETLIST ENGINE READY!"
        );

        System.out.println(

                "DAY 17 STEP 4 COMPLETE!"
        );

        System.out.println(

                "NEXT: AccessAwareRouter.java"
        );

        System.out.println(

                "=========================================="
        );
    }
}