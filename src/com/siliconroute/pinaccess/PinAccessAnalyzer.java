package com.siliconroute.pinaccess;

import java.io.IOException;

import java.nio.charset.StandardCharsets;

import java.nio.file.Files;
import java.nio.file.Path;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import com.siliconroute.eda.YosysDesign;
import com.siliconroute.eda.YosysNetlistImporter;
import com.siliconroute.eda.YosysCell.BitRef;

import com.siliconroute.floorplan.RealGatePlacer.PlacedGate;

import com.siliconroute.realrouting.PhysicalNetlistBuilder;
import com.siliconroute.realrouting.PhysicalNetlistBuilder.PhysicalNetlist;

import com.siliconroute.realrouting.RoutingConfig;
import com.siliconroute.realrouting.RoutingGrid;
import com.siliconroute.realrouting.RoutingNet;
import com.siliconroute.realrouting.RoutingPin;
import com.siliconroute.realrouting.RoutingPin.GridPoint;
import com.siliconroute.realrouting.RoutingPin.PinKey;

import com.siliconroute.placementopt.PlacementLegalizer;
import com.siliconroute.placementopt.PlacementRoutingBridge;
import com.siliconroute.placementopt.PlacementOptimizationVisualizer;

public final class PinAccessAnalyzer {

    public static final String VERSION = "V16";

    private static final Path EDA_DIRECTORY = Path.of(
            System.getProperty("user.home"),
            "Documents",
            "SiliconRoute_EDA"
    );

    private static final Path JOINT_DIRECTORY =
            EDA_DIRECTORY.resolve(
                    "joint_optimization_reports"
            );

    private static final Path OUTPUT_DIRECTORY =
            EDA_DIRECTORY.resolve(
                    "pin_access_reports"
            );

    private static final int LOCAL_RADIUS = 2;

    private static int passedTests = 0;

    // ==================================================
    // PIN ACCESS CLASSIFICATION
    // ==================================================

    public enum AccessState {

        AVAILABLE_EMPTY,

        AVAILABLE_SAME_NET,

        STATIC_OBSTACLE,

        FOREIGN_PIN,

        OTHER_STATIC_BLOCK,

        FOREIGN_WIRE
    }

    // ==================================================
    // SINK FAILURE CLASSIFICATION
    // ==================================================

    public enum FailureType {

        CONNECTED,

        DRIVER_STATIC_ISOLATED,

        SINK_STATIC_ISOLATED,

        STATIC_TOPOLOGY_DISCONNECTED,

        DRIVER_OCCUPANCY_ISOLATED,

        SINK_OCCUPANCY_ISOLATED,

        GLOBAL_OCCUPANCY_CONFLICT,

        ROUTE_AVAILABLE_BUT_UNCONNECTED
    }

    // ==================================================
    // INDIVIDUAL PIN ESCAPE EDGE
    // ==================================================

    public record AccessEdge(
            GridPoint from,
            GridPoint to,
            AccessState state,
            BitRef blockingBit
    ) {

        public boolean via() {

            return from.layer()
                    != to.layer();
        }

        public boolean staticAvailable() {

            return state
                    == AccessState.AVAILABLE_EMPTY

                    || state
                    == AccessState.AVAILABLE_SAME_NET

                    || state
                    == AccessState.FOREIGN_WIRE;
        }

        public boolean available() {

            return state
                    == AccessState.AVAILABLE_EMPTY

                    || state
                    == AccessState.AVAILABLE_SAME_NET;
        }
    }

    // ==================================================
    // IMMUTABLE PHYSICAL PIN ACCESS MODEL
    // ==================================================

    public record PinAccess(
            PinKey key,
            String owner,
            String displayName,
            BitRef bit,
            String netName,
            boolean external,
            boolean sink,
            boolean connectedSink,
            GridPoint location,
            List<AccessEdge> edges,
            int staticNeighborhood,
            int availableNeighborhood
    ) {

        public PinAccess {

            edges = List.copyOf(edges);
        }

        public int legalMoves() {

            return edges.size();
        }

        public int staticExits() {

            return (int) edges.stream()

                    .filter(
                            AccessEdge::staticAvailable
                    )

                    .count();
        }

        public int availableExits() {

            return (int) edges.stream()

                    .filter(
                            AccessEdge::available
                    )

                    .count();
        }

        public int staticPlanarExits() {

            return (int) edges.stream()

                    .filter(edge ->
                            edge.staticAvailable()

                            && !edge.via()
                    )

                    .count();
        }

        public int staticViaExits() {

            return (int) edges.stream()

                    .filter(edge ->
                            edge.staticAvailable()

                            && edge.via()
                    )

                    .count();
        }

        public int availablePlanarExits() {

            return (int) edges.stream()

                    .filter(edge ->
                            edge.available()

                            && !edge.via()
                    )

                    .count();
        }

        public int availableViaExits() {

            return (int) edges.stream()

                    .filter(edge ->
                            edge.available()

                            && edge.via()
                    )

                    .count();
        }

        public long count(
                AccessState state
        ) {

            return edges.stream()

                    .filter(edge ->
                            edge.state() == state
                    )

                    .count();
        }

        public boolean staticIsolated() {

            return staticExits() == 0;
        }

        public boolean occupancyIsolated() {

            return staticExits() > 0

                    && availableExits() == 0;
        }

        public Set<BitRef> blockingNets() {

            Set<BitRef> result =
                    new HashSet<>();

            for (AccessEdge edge : edges) {

                if (edge.state()
                        == AccessState.FOREIGN_WIRE

                        && edge.blockingBit() != null) {

                    result.add(
                            edge.blockingBit()
                    );
                }
            }

            return Set.copyOf(result);
        }

        public int priorityScore() {

            int score = 0;

            if (sink && !connectedSink) {

                score += 100;
            }

            if (staticIsolated()) {

                score += 80;
            }

            if (occupancyIsolated()) {

                score += 60;
            }

            if (availableExits() == 1) {

                score += 20;
            }

            score += (int) (
                    count(
                            AccessState.FOREIGN_WIRE
                    ) * 10
            );

            score += Math.max(
                    0,
                    staticNeighborhood
                    - availableNeighborhood
            );

            return score;
        }
    }

    // ==================================================
    // FAILED SINK DIAGNOSTIC
    // ==================================================

    public record SinkDiagnosis(
            String netName,
            BitRef bit,
            PinKey driver,
            PinKey sink,
            String sinkName,
            GridPoint driverLocation,
            GridPoint sinkLocation,
            boolean connected,
            boolean staticReachable,
            boolean occupiedReachable,
            int driverStaticExits,
            int driverAvailableExits,
            int sinkStaticExits,
            int sinkAvailableExits,
            FailureType type
    ) {
    }

    // ==================================================
    // LAYER RESOURCE STATISTICS
    // ==================================================

    public record LayerStatistics(
            int layer,
            long totalNodes,
            long blockedNodes,
            long pinOnlyNodes,
            long wireOnlyNodes,
            long pinAndWireNodes,
            long emptyNodes,
            int physicalPins,
            int staticPlanarExits,
            int staticViaExits,
            int availablePlanarExits,
            int availableViaExits
    ) {

        public long wireOccupiedNodes() {

            return wireOnlyNodes
                    + pinAndWireNodes;
        }

        public long nonblockedNodes() {

            return totalNodes
                    - blockedNodes;
        }

        public double wireUtilization() {

            if (nonblockedNodes() == 0) {

                return 0.0;
            }

            return wireOccupiedNodes()
                    * 100.0
                    / nonblockedNodes();
        }

        public boolean accountingValid() {

            return blockedNodes

                    + pinOnlyNodes

                    + wireOnlyNodes

                    + pinAndWireNodes

                    + emptyNodes

                    == totalNodes;
        }
    }

    // ==================================================
    // LOCAL BLOCKING NET SUMMARY
    // ==================================================

    public record Blocker(
            BitRef bit,
            String netName,
            int affectedPins,
            int affectedFailedSinks,
            int blockedExitHits
    ) {
    }

    // ==================================================
    // COMPLETE ACCESS ANALYSIS RESULT
    // ==================================================

    public record Result(
            String scenario,
            String module,
            List<PinAccess> pins,
            List<SinkDiagnosis> sinks,
            List<LayerStatistics> layers,
            List<Blocker> blockers,
            double elapsedMilliseconds
    ) {

        public Result {

            pins = List.copyOf(pins);

            sinks = List.copyOf(sinks);

            layers = List.copyOf(layers);

            blockers = List.copyOf(blockers);
        }

        public long connectedSinks() {

            return sinks.stream()

                    .filter(
                            SinkDiagnosis::connected
                    )

                    .count();
        }

        public long failedSinks() {

            return sinks.size()
                    - connectedSinks();
        }

        public double connectivity() {

            if (sinks.isEmpty()) {

                return 100.0;
            }

            return connectedSinks()
                    * 100.0
                    / sinks.size();
        }

        public long count(
                FailureType type
        ) {

            return sinks.stream()

                    .filter(sink ->
                            sink.type() == type
                    )

                    .count();
        }

        public long staticIsolatedPins() {

            return pins.stream()

                    .filter(
                            PinAccess::staticIsolated
                    )

                    .count();
        }

        public long occupancyIsolatedPins() {

            return pins.stream()

                    .filter(
                            PinAccess::occupancyIsolated
                    )

                    .count();
        }

        public long singleExitPins() {

            return pins.stream()

                    .filter(pin ->
                            pin.availableExits() == 1
                    )

                    .count();
        }

        public long availableExits() {

            return pins.stream()

                    .mapToLong(
                            PinAccess::availableExits
                    )

                    .sum();
        }

        public Map<PinKey, PinAccess> pinIndex() {

            Map<PinKey, PinAccess> result =
                    new LinkedHashMap<>();

            for (PinAccess pin : pins) {

                result.put(
                        pin.key(),
                        pin
                );
            }

            return Map.copyOf(result);
        }

        public Map<FailureType, Long>
                failureDistribution() {

            Map<FailureType, Long> result =
                    new EnumMap<>(
                            FailureType.class
                    );

            for (FailureType type :
                    FailureType.values()) {

                result.put(
                        type,
                        count(type)
                );
            }

            return Map.copyOf(result);
        }
    }

    // ==================================================
    // ROUTING GRAPH SEARCH MODEL
    // ==================================================

    private record SearchNode(
            GridPoint point,
            int depth
    ) {
    }

    // ==================================================
    // VALID MOVEMENT
    // ==================================================

    private static boolean legalMove(
            RoutingConfig config,
            GridPoint a,
            GridPoint b
    ) {

        return config.canMove(
                a.x(),
                a.y(),
                a.layer(),
                b.x(),
                b.y(),
                b.layer()
        );
    }

    private static boolean available(
            RoutingGrid staticGrid,
            RoutingGrid occupiedGrid,
            GridPoint point,
            BitRef bit,
            boolean respectOccupancy
    ) {

        if (!staticGrid.canTraverse(
                point,
                bit
        )) {

            return false;
        }

        if (!respectOccupancy) {

            return true;
        }

        var owner =
                occupiedGrid.getWireOwner(
                        point
                );

        return owner.isEmpty()

                || owner.get().equals(bit);
    }

    // ==================================================
    // STATIC / OCCUPIED REACHABILITY
    // ==================================================

    private static Set<GridPoint> reachable(
            RoutingGrid staticGrid,
            RoutingGrid occupiedGrid,
            GridPoint source,
            BitRef bit,
            boolean respectOccupancy,
            int depthLimit
    ) {

        Set<GridPoint> visited =
                new HashSet<>();

        if (!available(
                staticGrid,
                occupiedGrid,
                source,
                bit,
                respectOccupancy
        )) {

            return visited;
        }

        RoutingConfig config =
                staticGrid.getConfig();

        ArrayDeque<SearchNode> queue =
                new ArrayDeque<>();

        visited.add(source);

        queue.add(
                new SearchNode(
                        source,
                        0
                )
        );

        while (!queue.isEmpty()) {

            SearchNode current =
                    queue.removeFirst();

            if (depthLimit >= 0

                    && current.depth()
                    >= depthLimit) {

                continue;
            }

            for (GridPoint next :
                    staticGrid.getNeighbors(
                            current.point()
                    )) {

                if (visited.contains(next)) {

                    continue;
                }

                if (!legalMove(
                        config,
                        current.point(),
                        next
                )) {

                    continue;
                }

                if (!available(
                        staticGrid,
                        occupiedGrid,
                        next,
                        bit,
                        respectOccupancy
                )) {

                    continue;
                }

                visited.add(next);

                queue.addLast(
                        new SearchNode(
                                next,
                                current.depth() + 1
                        )
                );
            }
        }

        return visited;
    }

    // ==================================================
    // CLASSIFY INDIVIDUAL ACCESS DIRECTION
    // ==================================================

    private static AccessEdge classifyEdge(
            RoutingGrid staticGrid,
            RoutingGrid occupiedGrid,
            GridPoint from,
            GridPoint to,
            BitRef bit
    ) {

        var pin =
                staticGrid.getPin(to);

        if (pin.isPresent()

                && !pin.get()
                        .getBit()
                        .equals(bit)) {

            return new AccessEdge(
                    from,
                    to,
                    AccessState.FOREIGN_PIN,
                    pin.get().getBit()
            );
        }

        if (staticGrid.isBlocked(to)) {

            return new AccessEdge(
                    from,
                    to,
                    AccessState.STATIC_OBSTACLE,
                    null
            );
        }

        if (!staticGrid.canTraverse(
                to,
                bit
        )) {

            return new AccessEdge(
                    from,
                    to,
                    AccessState.OTHER_STATIC_BLOCK,
                    null
            );
        }

        var owner =
                occupiedGrid.getWireOwner(to);

        if (owner.isPresent()

                && !owner.get().equals(bit)) {

            return new AccessEdge(
                    from,
                    to,
                    AccessState.FOREIGN_WIRE,
                    owner.get()
            );
        }

        if (owner.isPresent()

                || pin.isPresent()) {

            return new AccessEdge(
                    from,
                    to,
                    AccessState.AVAILABLE_SAME_NET,
                    null
            );
        }

        return new AccessEdge(
                from,
                to,
                AccessState.AVAILABLE_EMPTY,
                null
        );
    }

    // ==================================================
    // ANALYZE AN INDIVIDUAL PHYSICAL PIN
    // ==================================================

    private static PinAccess analyzePin(
            PhysicalNetlist netlist,
            RoutingGrid staticGrid,
            RoutingGrid occupiedGrid,
            RoutingPin pin,
            Set<PinKey> connected
    ) {

        GridPoint source =
                pin.getLocation();

        RoutingConfig config =
                netlist.getConfig();

        int[][] directions = {

                {1, 0, 0},

                {-1, 0, 0},

                {0, 1, 0},

                {0, -1, 0},

                {0, 0, 1},

                {0, 0, -1}
        };

        List<AccessEdge> edges =
                new ArrayList<>();

        for (int[] direction :
                directions) {

            int x =
                    source.x() + direction[0];

            int y =
                    source.y() + direction[1];

            int layer =
                    source.layer() + direction[2];

            if (!config.isValidNode(
                    x,
                    y,
                    layer
            )) {

                continue;
            }

            GridPoint target =
                    new GridPoint(
                            x,
                            y,
                            layer
                    );

            if (!legalMove(
                    config,
                    source,
                    target
            )) {

                continue;
            }

            edges.add(
                    classifyEdge(
                            staticGrid,
                            occupiedGrid,
                            source,
                            target,
                            pin.getBit()
                    )
            );
        }

        int staticNeighborhood =
                Math.max(
                        0,
                        reachable(
                                staticGrid,
                                occupiedGrid,
                                source,
                                pin.getBit(),
                                false,
                                LOCAL_RADIUS
                        ).size() - 1
                );

        int availableNeighborhood =
                Math.max(
                        0,
                        reachable(
                                staticGrid,
                                occupiedGrid,
                                source,
                                pin.getBit(),
                                true,
                                LOCAL_RADIUS
                        ).size() - 1
                );

        RoutingNet net =
                netlist.getNetIndex()
                        .get(pin.getBit());

        return new PinAccess(
                pin.getKey(),
                pin.getOwnerName(),
                pin.getDisplayName(),
                pin.getBit(),
                net.getName(),
                pin.isExternal(),
                pin.isSink(),
                pin.isSink()
                        && connected.contains(
                                pin.getKey()
                        ),
                source,
                edges,
                staticNeighborhood,
                availableNeighborhood
        );
    }

    // ==================================================
    // FAILURE CLASSIFICATION POLICY
    // ==================================================

    public static FailureType classify(
            boolean connected,
            boolean staticReachable,
            boolean occupiedReachable,
            int driverStatic,
            int sinkStatic,
            int driverAvailable,
            int sinkAvailable
    ) {

        if (connected) {

            return FailureType.CONNECTED;
        }

        if (!staticReachable) {

            if (driverStatic == 0) {

                return FailureType
                        .DRIVER_STATIC_ISOLATED;
            }

            if (sinkStatic == 0) {

                return FailureType
                        .SINK_STATIC_ISOLATED;
            }

            return FailureType
                    .STATIC_TOPOLOGY_DISCONNECTED;
        }

        if (!occupiedReachable) {

            if (driverAvailable == 0) {

                return FailureType
                        .DRIVER_OCCUPANCY_ISOLATED;
            }

            if (sinkAvailable == 0) {

                return FailureType
                        .SINK_OCCUPANCY_ISOLATED;
            }

            return FailureType
                    .GLOBAL_OCCUPANCY_CONFLICT;
        }

        return FailureType
                .ROUTE_AVAILABLE_BUT_UNCONNECTED;
    }

    // ==================================================
    // ANALYZE ALL SINKS
    // ==================================================

    private static List<SinkDiagnosis> analyzeSinks(
            PhysicalNetlist netlist,
            RoutingGrid staticGrid,
            RoutingGrid occupiedGrid,
            Map<PinKey, PinAccess> pins,
            Set<PinKey> connected
    ) {

        List<SinkDiagnosis> result =
                new ArrayList<>();

        for (RoutingNet net :
                netlist.getRoutableNets()) {

            RoutingPin driver =
                    net.getPrimaryDriver()
                            .orElseThrow();

            PinAccess driverAccess =
                    pins.get(driver.getKey());

            // Reachability ignoring occupied wires.

            Set<GridPoint> staticReach =
                    reachable(
                            staticGrid,
                            occupiedGrid,
                            driver.getLocation(),
                            net.getBit(),
                            false,
                            -1
                    );

            // Reachability respecting foreign wires.

            Set<GridPoint> occupiedReach =
                    reachable(
                            staticGrid,
                            occupiedGrid,
                            driver.getLocation(),
                            net.getBit(),
                            true,
                            -1
                    );

            for (RoutingPin sink :
                    net.getSinks()) {

                PinAccess access =
                        pins.get(
                                sink.getKey()
                        );

                boolean isConnected =
                        connected.contains(
                                sink.getKey()
                        );

                boolean staticAvailable =
                        staticReach.contains(
                                sink.getLocation()
                        );

                boolean occupiedAvailable =
                        occupiedReach.contains(
                                sink.getLocation()
                        );

                FailureType failure =
                        classify(
                                isConnected,
                                staticAvailable,
                                occupiedAvailable,
                                driverAccess.staticExits(),
                                access.staticExits(),
                                driverAccess.availableExits(),
                                access.availableExits()
                        );

                result.add(
                        new SinkDiagnosis(
                                net.getName(),
                                net.getBit(),
                                driver.getKey(),
                                sink.getKey(),
                                sink.getDisplayName(),
                                driver.getLocation(),
                                sink.getLocation(),
                                isConnected,
                                staticAvailable,
                                occupiedAvailable,
                                driverAccess.staticExits(),
                                driverAccess.availableExits(),
                                access.staticExits(),
                                access.availableExits(),
                                failure
                        )
                );
            }
        }

        return result;
    }

    // ==================================================
    // ANALYZE LAYER-WISE GRID CAPACITY
    // ==================================================

    private static List<LayerStatistics> analyzeLayers(
            PhysicalNetlist netlist,
            RoutingGrid staticGrid,
            RoutingGrid occupiedGrid,
            List<PinAccess> pins
    ) {

        RoutingConfig config =
                netlist.getConfig();

        List<LayerStatistics> result =
                new ArrayList<>();

        for (int layer = 0;
                layer < config.getLayerCount();
                layer++) {

            long blocked = 0;

            long pinOnly = 0;

            long wireOnly = 0;

            long pinAndWire = 0;

            long empty = 0;

            for (int x = 0;
                    x < config.getGridWidth();
                    x++) {

                for (int y = 0;
                        y < config.getGridHeight();
                        y++) {

                    GridPoint point =
                            new GridPoint(
                                    x,
                                    y,
                                    layer
                            );

                    boolean hasPin =
                            staticGrid.getPin(
                                    point
                            ).isPresent();

                    boolean hasWire =
                            occupiedGrid.getWireOwner(
                                    point
                            ).isPresent();

                    if (staticGrid.isBlocked(point)) {

                        blocked++;

                    } else if (hasPin && hasWire) {

                        pinAndWire++;

                    } else if (hasPin) {

                        pinOnly++;

                    } else if (hasWire) {

                        wireOnly++;

                    } else {

                        empty++;
                    }
                }
            }

            int physicalPins = 0;

            int staticPlanar = 0;

            int staticVia = 0;

            int availablePlanar = 0;

            int availableVia = 0;

            for (PinAccess pin : pins) {

                if (pin.location().layer()
                        != layer) {

                    continue;
                }

                physicalPins++;

                staticPlanar +=
                        pin.staticPlanarExits();

                staticVia +=
                        pin.staticViaExits();

                availablePlanar +=
                        pin.availablePlanarExits();

                availableVia +=
                        pin.availableViaExits();
            }

            result.add(
                    new LayerStatistics(
                            layer,

                            (long) config.getGridWidth()

                                    * config.getGridHeight(),

                            blocked,

                            pinOnly,

                            wireOnly,

                            pinAndWire,

                            empty,

                            physicalPins,

                            staticPlanar,

                            staticVia,

                            availablePlanar,

                            availableVia
                    )
            );
        }

        return result;
    }

    // ==================================================
    // RANK LOCAL BLOCKING NETS
    // ==================================================

    private static List<Blocker> analyzeBlockers(
            PhysicalNetlist netlist,
            List<PinAccess> pins
    ) {

        Map<BitRef, Set<PinKey>> affected =
                new HashMap<>();

        Map<BitRef, Set<PinKey>> failed =
                new HashMap<>();

        Map<BitRef, Integer> hits =
                new HashMap<>();

        for (PinAccess pin : pins) {

            for (AccessEdge edge :
                    pin.edges()) {

                if (edge.state()
                        != AccessState.FOREIGN_WIRE) {

                    continue;
                }

                BitRef bit =
                        edge.blockingBit();

                affected.computeIfAbsent(
                        bit,
                        ignored -> new HashSet<>()
                ).add(pin.key());

                if (pin.sink()

                        && !pin.connectedSink()) {

                    failed.computeIfAbsent(
                            bit,
                            ignored -> new HashSet<>()
                    ).add(pin.key());
                }

                hits.merge(
                        bit,
                        1,
                        Integer::sum
                );
            }
        }

        List<Blocker> result =
                new ArrayList<>();

        for (BitRef bit :
                affected.keySet()) {

            RoutingNet net =
                    netlist.getNetIndex()
                            .get(bit);

            result.add(
                    new Blocker(
                            bit,

                            net == null

                                    ? bit.toString()

                                    : net.getName(),

                            affected.get(bit).size(),

                            failed.getOrDefault(
                                    bit,
                                    Set.of()
                            ).size(),

                            hits.getOrDefault(
                                    bit,
                                    0
                            )
                    )
            );
        }

        result.sort(
                Comparator
                        .comparingInt(
                                Blocker::affectedFailedSinks
                        )

                        .reversed()

                        .thenComparing(
                                Comparator
                                        .comparingInt(
                                                Blocker::blockedExitHits
                                        )
                                        .reversed()
                        )

                        .thenComparing(
                                Blocker::netName
                        )
        );

        return result;
    }

    // ==================================================
    // PUBLIC ANALYSIS ENGINE
    // ==================================================

    public Result analyze(
            String scenario,
            PhysicalNetlist netlist,
            RoutingGrid occupiedGrid,
            Set<PinKey> connected
    ) {

        Objects.requireNonNull(netlist);

        Objects.requireNonNull(occupiedGrid);

        Objects.requireNonNull(connected);

        long start =
                System.nanoTime();

        if (!netlist.isReadyForRouting()

                || !occupiedGrid.isValid()) {

            throw new IllegalArgumentException(
                    "Invalid physical layout"
            );
        }

        RoutingGrid staticGrid =
                RoutingGrid.fromPhysicalNetlist(
                        netlist
                );

        List<PinAccess> pins =
                new ArrayList<>();

        Map<PinKey, PinAccess> pinIndex =
                new LinkedHashMap<>();

        for (RoutingPin pin :
                netlist.getPins()) {

            PinAccess access =
                    analyzePin(
                            netlist,
                            staticGrid,
                            occupiedGrid,
                            pin,
                            connected
                    );

            pins.add(access);

            pinIndex.put(
                    access.key(),
                    access
            );
        }

        pins.sort(
                Comparator
                        .comparingInt(
                                PinAccess::priorityScore
                        )

                        .reversed()

                        .thenComparing(
                                PinAccess::displayName
                        )
        );

        List<SinkDiagnosis> sinks =
                analyzeSinks(
                        netlist,
                        staticGrid,
                        occupiedGrid,
                        pinIndex,
                        connected
                );

        List<LayerStatistics> layers =
                analyzeLayers(
                        netlist,
                        staticGrid,
                        occupiedGrid,
                        pins
                );

        List<Blocker> blockers =
                analyzeBlockers(
                        netlist,
                        pins
                );

        return new Result(
                scenario,
                netlist.getModuleName(),
                pins,
                sinks,
                layers,
                blockers,
                elapsed(start)
        );
    }

    // ==================================================
    // REPLAY ACTUAL V15 ELECTRICAL ROUTES
    // ==================================================

    public static RoutingGrid replay(
            PhysicalNetlist netlist,
            PlacementOptimizationVisualizer.LayoutData layout
    ) {

        RoutingGrid grid =
                RoutingGrid.fromPhysicalNetlist(
                        netlist
                );

        Map<String, BitRef> bitIndex =
                new HashMap<>();

        for (BitRef bit :
                netlist.getNetIndex().keySet()) {

            bitIndex.put(
                    bit.toString(),
                    bit
            );
        }

        for (var path :
                layout.paths()) {

            BitRef bit =
                    bitIndex.get(
                            path.key().bit()
                    );

            if (bit == null) {

                throw new IllegalStateException(
                        "Unknown electrical bit"
                );
            }

            List<GridPoint> points =
                    new ArrayList<>();

            for (var point :
                    path.points()) {

                points.add(
                        new GridPoint(
                                point.x(),
                                point.y(),
                                point.layer()
                        )
                );
            }

            for (int i = 1;
                    i < points.size();
                    i++) {

                if (!legalMove(
                        netlist.getConfig(),
                        points.get(i - 1),
                        points.get(i)
                )) {

                    throw new IllegalStateException(
                            "Illegal replay movement"
                    );
                }
            }

            if (!grid.reservePath(
                    bit,
                    points
            )) {

                throw new IllegalStateException(
                        "Actual routing replay failed: "
                        + path.key().net()
                );
            }
        }

        if (!grid.isValid()) {

            throw new IllegalStateException(
                    "Replayed grid invalid"
            );
        }

        return grid;
    }

    // ==================================================
    // REPLAY OWNERSHIP VERIFICATION
    // ==================================================

    private static boolean matchesReplay(
            RoutingGrid grid,
            PlacementOptimizationVisualizer.LayoutData layout
    ) {

        Map<GridPoint, BitRef> owners =
                grid.getWireOwners();

        Map<PlacementOptimizationVisualizer.Node, String>
                expected =
                        layout.audit().owners();

        if (owners.size() != expected.size()) {

            return false;
        }

        for (var entry : owners.entrySet()) {

            GridPoint point =
                    entry.getKey();

            var key =
                    new PlacementOptimizationVisualizer.Node(
                            point.x(),
                            point.y(),
                            point.layer()
                    );

            if (!entry.getValue()
                    .toString()
                    .equals(expected.get(key))) {

                return false;
            }
        }

        return true;
    }

    // ==================================================
    // CONNECTED PIN IDENTITIES
    // ==================================================

    private static Set<PinKey> connectedKeys(
            PhysicalNetlist netlist,
            PlacementOptimizationVisualizer.LayoutData layout
    ) {

        Set<PinKey> result =
                new HashSet<>();

        Set<String> expected =
                layout.audit()
                        .connectedPins();

        for (RoutingPin pin :
                netlist.getPins()) {

            if (pin.isSink()

                    && expected.contains(
                            pin.getKey().toString()
                    )) {

                result.add(
                        pin.getKey()
                );
            }
        }

        if (result.size()
                != expected.size()) {

            throw new IllegalStateException(
                    "Connected sink identity mismatch"
            );
        }

        return Set.copyOf(result);
    }

    // ==================================================
    // ACCESS ACCOUNTING TESTS
    // ==================================================

    private static boolean validAccessAccounting(
            Result result
    ) {

        for (PinAccess pin :
                result.pins()) {

            long blocked =
                    pin.count(
                            AccessState.STATIC_OBSTACLE
                    )

                    + pin.count(
                            AccessState.FOREIGN_PIN
                    )

                    + pin.count(
                            AccessState.OTHER_STATIC_BLOCK
                    );

            if (pin.staticExits() + blocked

                    != pin.legalMoves()) {

                return false;
            }

            if (pin.availableExits()

                    + pin.count(
                            AccessState.FOREIGN_WIRE
                    )

                    != pin.staticExits()) {

                return false;
            }

            if (pin.availablePlanarExits()

                    + pin.availableViaExits()

                    != pin.availableExits()) {

                return false;
            }
        }

        return true;
    }

    private static boolean validBlockers(
            Result result
    ) {

        long expected = 0;

        for (PinAccess pin :
                result.pins()) {

            for (AccessEdge edge :
                    pin.edges()) {

                if (edge.state()
                        == AccessState.FOREIGN_WIRE) {

                    if (edge.blockingBit() == null

                            || edge.blockingBit()
                                    .equals(pin.bit())) {

                        return false;
                    }

                    expected++;
                }
            }
        }

        return expected

                == result.blockers()
                        .stream()

                        .mapToLong(
                                Blocker::blockedExitHits
                        )

                        .sum();
    }

    private static double elapsed(
            long start
    ) {

        return (System.nanoTime() - start)
                / 1_000_000.0;
    }

    // ==================================================
    // SUMMARY REPORT
    // ==================================================

    public String createReport(
            Result control,
            Result selected
    ) {

        StringBuilder output =
                new StringBuilder();

        output.append(
                "==========================================\n"
        );

        output.append(
                "SILICONROUTE V16 - PIN ACCESS ANALYSIS\n"
        );

        output.append(
                "==========================================\n\n"
        );

        output.append(
                "Module: alu_4bit\n"
        );

        output.append(
                "Physical pins: 375\n"
        );

        output.append(
                "Electrical nets: 130\n"
        );

        output.append(
                "Metal layers: 4\n"
        );

        output.append(
                "\nCONTROL AND OPTIMIZED COMPARISON\n"
        );

        output.append(
                "------------------------------------------\n"
        );

        output.append(
                String.format(
                        Locale.US,
                        "%-33s %12s %12s%n",
                        "Metric",
                        "Control",
                        "Optimized"
                )
        );

        metric(
                output,
                "Connected sinks",
                control.connectedSinks(),
                selected.connectedSinks()
        );

        metric(
                output,
                "Failed sinks",
                control.failedSinks(),
                selected.failedSinks()
        );

        metric(
                output,
                "Connectivity percent",
                control.connectivity(),
                selected.connectivity()
        );

        metric(
                output,
                "Static isolated pins",
                control.staticIsolatedPins(),
                selected.staticIsolatedPins()
        );

        metric(
                output,
                "Occupancy isolated pins",
                control.occupancyIsolatedPins(),
                selected.occupancyIsolatedPins()
        );

        metric(
                output,
                "Single-exit pins",
                control.singleExitPins(),
                selected.singleExitPins()
        );

        metric(
                output,
                "Available direct exits",
                control.availableExits(),
                selected.availableExits()
        );

        output.append(
                "\nFAILURE CLASSIFICATION\n"
        );

        output.append(
                "------------------------------------------\n"
        );

        for (FailureType type :
                FailureType.values()) {

            metric(
                    output,
                    type.name(),
                    control.count(type),
                    selected.count(type)
            );
        }

        output.append(
                "\nTOP OPTIMIZED PIN ACCESS PRIORITIES\n"
        );

        output.append(
                "------------------------------------------\n"
        );

        int rank = 1;

        for (PinAccess pin :
                selected.pins()
                        .stream()
                        .limit(15)
                        .toList()) {

            output.append(rank++)

                    .append(". ")

                    .append(pin.displayName())

                    .append(" | Net=")

                    .append(pin.netName())

                    .append(" | Static exits=")

                    .append(pin.staticExits())

                    .append(" | Available exits=")

                    .append(pin.availableExits())

                    .append(" | Score=")

                    .append(pin.priorityScore())

                    .append('\n');
        }

        output.append(
                "\nTOP LOCAL BLOCKING NETS\n"
        );

        output.append(
                "------------------------------------------\n"
        );

        rank = 1;

        for (Blocker blocker :
                selected.blockers()
                        .stream()
                        .limit(10)
                        .toList()) {

            output.append(rank++)

                    .append(". ")

                    .append(blocker.netName())

                    .append(" | Affected pins=")

                    .append(blocker.affectedPins())

                    .append(" | Failed sinks=")

                    .append(
                            blocker.affectedFailedSinks()
                    )

                    .append(" | Exit hits=")

                    .append(
                            blocker.blockedExitHits()
                    )

                    .append('\n');
        }

        output.append(
                "\nOPTIMIZED LAYER RESOURCE CAPACITY\n"
        );

        output.append(
                "------------------------------------------\n"
        );

        for (LayerStatistics layer :
                selected.layers()) {

            output.append(
                    String.format(
                            Locale.US,
                            "M%d | Blocked=%d "
                            + "| Wire nodes=%d "
                            + "| Empty nodes=%d "
                            + "| Wire utilization=%.2f%%%n",

                            layer.layer() + 1,

                            layer.blockedNodes(),

                            layer.wireOccupiedNodes(),

                            layer.emptyNodes(),

                            layer.wireUtilization()
                    )
            );
        }

        output.append(
                "\nFINAL DIAGNOSTIC STATUS\n"
        );

        output.append(
                "Actual V15 connectivity: 55.9184%\n"
        );

        output.append(
                "Routing modification: NOT PERFORMED\n"
        );

        output.append(
                "Pin relocation: NOT PERFORMED\n"
        );

        output.append(
                "Diagnostic reachability is not a "
                + "committed physical route.\n"
        );

        output.append(
                "Local blocking nets are immediate "
                + "pin-neighborhood blockers.\n"
        );

        output.append(
                "Layout units: ABSTRACT\n"
        );

        output.append(
                "Manufacturing sign-off: NOT PERFORMED\n"
        );

        return output.toString();
    }

    private static void metric(
            StringBuilder output,
            String name,
            double control,
            double selected
    ) {

        output.append(
                String.format(
                        Locale.US,
                        "%-33s %12.4f %12.4f%n",
                        name,
                        control,
                        selected
                )
        );
    }

    // ==================================================
    // CSV UTILITIES
    // ==================================================

    private static String csv(Object value) {

        String text =
                String.valueOf(value);

        if (text.contains(",")

                || text.contains("\"")

                || text.contains("\n")) {

            return "\""
                    + text.replace("\"", "\"\"")
                    + "\"";
        }

        return text;
    }

    private static void row(
            StringBuilder output,
            Object... values
    ) {

        for (int i = 0;
                i < values.length;
                i++) {

            if (i > 0) {

                output.append(',');
            }

            output.append(
                    csv(values[i])
            );
        }

        output.append('\n');
    }

    private static Path write(
            String filename,
            String content
    ) throws IOException {

        Path file =
                OUTPUT_DIRECTORY.resolve(
                        filename
                );

        Files.writeString(
                file,
                content,
                StandardCharsets.UTF_8
        );

        return file;
    }

    // ==================================================
    // PIN ACCESS CSV
    // ==================================================

    private static String pinCsv(
            Result result
    ) {

        StringBuilder output =
                new StringBuilder();

        row(
                output,
                "Pin_Key",
                "Owner",
                "Display_Name",
                "Net",
                "Electrical_Bit",
                "External",
                "Sink",
                "Connected_Sink",
                "X",
                "Y",
                "Layer",
                "Legal_Moves",
                "Static_Exits",
                "Available_Exits",
                "Static_Planar",
                "Static_Vias",
                "Available_Planar",
                "Available_Vias",
                "Obstacle_Blocks",
                "Foreign_Pin_Blocks",
                "Foreign_Wire_Blocks",
                "Static_Neighborhood",
                "Available_Neighborhood",
                "Priority_Score"
        );

        for (PinAccess pin :
                result.pins()) {

            row(
                    output,
                    pin.key(),
                    pin.owner(),
                    pin.displayName(),
                    pin.netName(),
                    pin.bit(),
                    pin.external(),
                    pin.sink(),
                    pin.connectedSink(),
                    pin.location().x(),
                    pin.location().y(),
                    pin.location().layer(),
                    pin.legalMoves(),
                    pin.staticExits(),
                    pin.availableExits(),
                    pin.staticPlanarExits(),
                    pin.staticViaExits(),
                    pin.availablePlanarExits(),
                    pin.availableViaExits(),
                    pin.count(
                            AccessState.STATIC_OBSTACLE
                    ),
                    pin.count(
                            AccessState.FOREIGN_PIN
                    ),
                    pin.count(
                            AccessState.FOREIGN_WIRE
                    ),
                    pin.staticNeighborhood(),
                    pin.availableNeighborhood(),
                    pin.priorityScore()
            );
        }

        return output.toString();
    }

    // ==================================================
    // SINK DIAGNOSIS CSV
    // ==================================================

    private static String sinkCsv(
            Result result
    ) {

        StringBuilder output =
                new StringBuilder();

        row(
                output,
                "Net",
                "Electrical_Bit",
                "Driver",
                "Sink",
                "Sink_Name",
                "Connected",
                "Static_Reachable",
                "Occupied_Reachable",
                "Driver_Static_Exits",
                "Driver_Available_Exits",
                "Sink_Static_Exits",
                "Sink_Available_Exits",
                "Failure_Type"
        );

        for (SinkDiagnosis sink :
                result.sinks()) {

            row(
                    output,
                    sink.netName(),
                    sink.bit(),
                    sink.driver(),
                    sink.sink(),
                    sink.sinkName(),
                    sink.connected(),
                    sink.staticReachable(),
                    sink.occupiedReachable(),
                    sink.driverStaticExits(),
                    sink.driverAvailableExits(),
                    sink.sinkStaticExits(),
                    sink.sinkAvailableExits(),
                    sink.type()
            );
        }

        return output.toString();
    }

    // ==================================================
    // EXPORT NINE REPORTS
    // ==================================================

    public List<Path> export(
            Result control,
            Result selected
    ) throws IOException {

        Files.createDirectories(
                OUTPUT_DIRECTORY
        );

        List<Path> files =
                new ArrayList<>();

        // FILE 1: SUMMARY

        files.add(
                write(
                        "alu_pin_access_summary.txt",
                        createReport(
                                control,
                                selected
                        )
                )
        );

        // FILE 2: CONTROL PIN ACCESS

        files.add(
                write(
                        "alu_control_pin_access.csv",
                        pinCsv(control)
                )
        );

        // FILE 3: SELECTED PIN ACCESS

        files.add(
                write(
                        "alu_selected_pin_access.csv",
                        pinCsv(selected)
                )
        );

        // FILE 4: CONTROL SINK DIAGNOSIS

        files.add(
                write(
                        "alu_control_sink_diagnosis.csv",
                        sinkCsv(control)
                )
        );

        // FILE 5: SELECTED SINK DIAGNOSIS

        files.add(
                write(
                        "alu_selected_sink_diagnosis.csv",
                        sinkCsv(selected)
                )
        );

        // FILE 6: PIN ACCESS COMPARISON

        StringBuilder comparison =
                new StringBuilder();

        row(
                comparison,
                "Pin_Key",
                "Owner",
                "Net",
                "Control_Static_Exits",
                "Selected_Static_Exits",
                "Control_Available_Exits",
                "Selected_Available_Exits",
                "Available_Exit_Change",
                "Control_Neighborhood",
                "Selected_Neighborhood",
                "Control_Connected_Sink",
                "Selected_Connected_Sink"
        );

        Map<PinKey, PinAccess> old =
                control.pinIndex();

        for (PinAccess pin :
                selected.pins()) {

            PinAccess before =
                    old.get(pin.key());

            row(
                    comparison,
                    pin.key(),
                    pin.owner(),
                    pin.netName(),
                    before.staticExits(),
                    pin.staticExits(),
                    before.availableExits(),
                    pin.availableExits(),
                    pin.availableExits()
                            - before.availableExits(),
                    before.availableNeighborhood(),
                    pin.availableNeighborhood(),
                    before.connectedSink(),
                    pin.connectedSink()
            );
        }

        files.add(
                write(
                        "alu_pin_access_comparison.csv",
                        comparison.toString()
                )
        );

        // FILE 7: LAYER CAPACITY

        StringBuilder layerCsv =
                new StringBuilder();

        row(
                layerCsv,
                "Scenario",
                "Layer",
                "Total_Nodes",
                "Blocked",
                "Pin_Only",
                "Wire_Only",
                "Pin_And_Wire",
                "Empty_Nodes",
                "Wire_Utilization_Percent",
                "Physical_Pins",
                "Static_Planar_Exits",
                "Static_Via_Exits",
                "Available_Planar_Exits",
                "Available_Via_Exits"
        );

        for (Result result :
                List.of(control, selected)) {

            for (LayerStatistics layer :
                    result.layers()) {

                row(
                        layerCsv,
                        result.scenario(),
                        "M" + (layer.layer() + 1),
                        layer.totalNodes(),
                        layer.blockedNodes(),
                        layer.pinOnlyNodes(),
                        layer.wireOnlyNodes(),
                        layer.pinAndWireNodes(),
                        layer.emptyNodes(),
                        layer.wireUtilization(),
                        layer.physicalPins(),
                        layer.staticPlanarExits(),
                        layer.staticViaExits(),
                        layer.availablePlanarExits(),
                        layer.availableViaExits()
                );
            }
        }

        files.add(
                write(
                        "alu_pin_access_layer_summary.csv",
                        layerCsv.toString()
                )
        );

        // FILE 8: BLOCKING NET PRIORITIES

        StringBuilder blockers =
                new StringBuilder();

        row(
                blockers,
                "Scenario",
                "Blocking_Net",
                "Electrical_Bit",
                "Affected_Pins",
                "Affected_Failed_Sinks",
                "Blocked_Exit_Hits"
        );

        for (Result result :
                List.of(control, selected)) {

            for (Blocker blocker :
                    result.blockers()) {

                row(
                        blockers,
                        result.scenario(),
                        blocker.netName(),
                        blocker.bit(),
                        blocker.affectedPins(),
                        blocker.affectedFailedSinks(),
                        blocker.blockedExitHits()
                );
            }
        }

        files.add(
                write(
                        "alu_pin_access_blockers.csv",
                        blockers.toString()
                )
        );

        // FILE 9: INDIVIDUAL ESCAPE DIRECTIONS

        StringBuilder escapes =
                new StringBuilder();

        row(
                escapes,
                "Scenario",
                "Pin_Key",
                "Net",
                "Electrical_Bit",
                "From_X",
                "From_Y",
                "From_Layer",
                "To_X",
                "To_Y",
                "To_Layer",
                "Via",
                "Static_Available",
                "Currently_Available",
                "Access_State",
                "Blocking_Bit"
        );

        for (Result result :
                List.of(control, selected)) {

            for (PinAccess pin :
                    result.pins()) {

                for (AccessEdge edge :
                        pin.edges()) {

                    row(
                            escapes,
                            result.scenario(),
                            pin.key(),
                            pin.netName(),
                            pin.bit(),
                            edge.from().x(),
                            edge.from().y(),
                            edge.from().layer(),
                            edge.to().x(),
                            edge.to().y(),
                            edge.to().layer(),
                            edge.via(),
                            edge.staticAvailable(),
                            edge.available(),
                            edge.state(),

                            edge.blockingBit() == null

                                    ? ""

                                    : edge.blockingBit()
                    );
                }
            }
        }

        files.add(
                write(
                        "alu_pin_escape_candidates.csv",
                        escapes.toString()
                )
        );

        return List.copyOf(files);
    }

    // ==================================================
    // TEST UTILITIES
    // ==================================================

    private static void test(
            boolean condition,
            String description
    ) {

        if (!condition) {

            throw new AssertionError(
                    "TEST FAILED | "
                    + description
            );
        }

        passedTests++;

        System.out.printf(
                Locale.US,
                "TEST %02d PASSED | %s%n",
                passedTests,
                description
        );
    }

    private static boolean validExports(
            List<Path> files
    ) throws IOException {

        if (files.size() != 9) {

            return false;
        }

        for (Path file : files) {

            if (!Files.isRegularFile(file)

                    || Files.size(file) <= 0) {

                return false;
            }
        }

        return true;
    }

    // ==================================================
    // MAIN PROGRAM
    // ==================================================

    public static void main(
            String[] args
    ) throws Exception {

        Locale.setDefault(Locale.US);

        passedTests = 0;

        long start =
                System.nanoTime();

        System.out.println(
                "=========================================="
        );

        System.out.println(
                "SILICONROUTE V16 - PIN ACCESS ANALYZER"
        );

        System.out.println(
                "DAY 17 - STEP 1"
        );

        System.out.println(
                "=========================================="
        );

        // ==============================================
        // PHASE 1: LOAD VERIFIED V15 DATA
        // ==============================================

        System.out.println(
                "\nPHASE 1: VERIFIED V15 HARDWARE IMPORT"
        );

        PlacementOptimizationVisualizer.Data data =
                PlacementOptimizationVisualizer.loadData();

        List<Path> protectedFiles =
                List.of(

                        JOINT_DIRECTORY.resolve(
                                "alu_joint_control_routes.csv"
                        ),

                        JOINT_DIRECTORY.resolve(
                                "alu_joint_selected_routes.csv"
                        ),

                        JOINT_DIRECTORY.resolve(
                                "alu_joint_control_placement.csv"
                        ),

                        JOINT_DIRECTORY.resolve(
                                "alu_joint_selected_placement.csv"
                        ),

                        JOINT_DIRECTORY.resolve(
                                "alu_joint_control_pins.csv"
                        ),

                        JOINT_DIRECTORY.resolve(
                                "alu_joint_selected_pins.csv"
                        ),

                        JOINT_DIRECTORY.resolve(
                                "alu_joint_optimization_summary.txt"
                        ),

                        EDA_DIRECTORY.resolve(
                                "v15_final_reports"
                        ).resolve(
                                "v15_final_test_summary.txt"
                        )
                );

        Map<Path, byte[]> snapshots =
                new LinkedHashMap<>();

        for (Path file :
                protectedFiles) {

            snapshots.put(
                    file,
                    Files.readAllBytes(file)
            );
        }

        YosysDesign alu =
                new YosysNetlistImporter()
                        .importNetlist(
                                EDA_DIRECTORY.resolve(
                                        "alu_4bit.json"
                                )
                        );

        PhysicalNetlist automatic =
                PhysicalNetlistBuilder.build(alu);

        RoutingConfig config =
                automatic.getConfig()

                        .withLayerCount(4)

                        .withSearchLimits(
                                250000,
                                4
                        );

        PhysicalNetlist reference =
                PhysicalNetlistBuilder.build(
                        alu,
                        config
                );

        List<PlacedGate> controlPlacement =
                PlacementLegalizer.loadPlacement(
                        JOINT_DIRECTORY.resolve(
                                "alu_joint_control_placement.csv"
                        ),
                        reference.getPlacedGates()
                );

        List<PlacedGate> selectedPlacement =
                PlacementLegalizer.loadPlacement(
                        JOINT_DIRECTORY.resolve(
                                "alu_joint_selected_placement.csv"
                        ),
                        reference.getPlacedGates()
                );

        PlacementRoutingBridge bridge =
                new PlacementRoutingBridge();

        PhysicalNetlist controlNetlist =
                bridge.rebuild(
                        alu,
                        reference,
                        controlPlacement
                );

        PhysicalNetlist selectedNetlist =
                bridge.rebuild(
                        alu,
                        reference,
                        selectedPlacement
                );

        test(
                data.control()
                        .audit()
                        .connectedPins()
                        .size() == 113

                && data.selected()
                        .audit()
                        .connectedPins()
                        .size() == 137,

                "Actual V15 routing reference verified"
        );

        test(
                selectedNetlist.getGateCount() == 119

                && selectedNetlist.getPinCount() == 375

                && selectedNetlist.getNetCount() == 130

                && config.getLayerCount() == 4,

                "Actual ALU physical hardware preserved"
        );

        RoutingGrid controlGrid =
                replay(
                        controlNetlist,
                        data.control()
                );

        RoutingGrid selectedGrid =
                replay(
                        selectedNetlist,
                        data.selected()
                );

        test(
                matchesReplay(
                        controlGrid,
                        data.control()
                )

                && matchesReplay(
                        selectedGrid,
                        data.selected()
                ),

                "Actual complete routing ownership replay"
        );

        test(
                controlGrid.isValid()

                && selectedGrid.isValid(),

                "Both occupied routing grids valid"
        );

        test(
                controlNetlist.getPinIndex()
                        .keySet()
                        .equals(
                                selectedNetlist.getPinIndex()
                                        .keySet()
                        ),

                "All logical pin identities preserved"
        );

        Map<GridPoint, BitRef> controlOwners =
                Map.copyOf(
                        controlGrid.getWireOwners()
                );

        Map<GridPoint, BitRef> selectedOwners =
                Map.copyOf(
                        selectedGrid.getWireOwners()
                );

        Set<GridPoint> controlObstacles =
                Set.copyOf(
                        controlGrid.getObstacles()
                );

        Set<GridPoint> selectedObstacles =
                Set.copyOf(
                        selectedGrid.getObstacles()
                );

        // ==============================================
        // PHASE 2: CLASSIFICATION TESTS
        // ==============================================

        System.out.println(
                "\nPHASE 2: FAILURE CLASSIFICATION"
        );

        test(
                classify(
                        true, true, true,
                        2, 2, 1, 1
                ) == FailureType.CONNECTED,

                "Connected sink classification"
        );

        test(
                classify(
                        false, false, false,
                        0, 2, 0, 1
                ) == FailureType.DRIVER_STATIC_ISOLATED,

                "Static driver isolation classification"
        );

        test(
                classify(
                        false, false, false,
                        2, 0, 1, 0
                ) == FailureType.SINK_STATIC_ISOLATED,

                "Static sink isolation classification"
        );

        test(
                classify(
                        false, false, false,
                        2, 2, 1, 1
                ) == FailureType.STATIC_TOPOLOGY_DISCONNECTED,

                "Static topology classification"
        );

        test(
                classify(
                        false, true, false,
                        2, 2, 0, 1
                ) == FailureType.DRIVER_OCCUPANCY_ISOLATED,

                "Occupied driver isolation classification"
        );

        test(
                classify(
                        false, true, false,
                        2, 2, 1, 0
                ) == FailureType.SINK_OCCUPANCY_ISOLATED,

                "Occupied sink isolation classification"
        );

        test(
                classify(
                        false, true, false,
                        2, 2, 1, 1
                ) == FailureType.GLOBAL_OCCUPANCY_CONFLICT,

                "Global occupancy conflict classification"
        );

        test(
                classify(
                        false, true, true,
                        2, 2, 1, 1
                ) == FailureType.ROUTE_AVAILABLE_BUT_UNCONNECTED,

                "Available but uncommitted route classification"
        );

        // ==============================================
        // PHASE 3: ACTUAL PIN ACCESS ANALYSIS
        // ==============================================

        System.out.println(
                "\nPHASE 3: CONTROL PIN ACCESS ANALYSIS"
        );

        PinAccessAnalyzer analyzer =
                new PinAccessAnalyzer();

        Result control =
                analyzer.analyze(
                        "CONTROL",
                        controlNetlist,
                        controlGrid,
                        connectedKeys(
                                controlNetlist,
                                data.control()
                        )
                );

        System.out.println(
                "\nPHASE 4: OPTIMIZED PIN ACCESS ANALYSIS"
        );

        Result selected =
                analyzer.analyze(
                        "OPTIMIZED",
                        selectedNetlist,
                        selectedGrid,
                        connectedKeys(
                                selectedNetlist,
                                data.selected()
                        )
                );

        // ==============================================
        // PHASE 5: INTEGRATION TESTS
        // ==============================================

        System.out.println(
                "\nPHASE 5: HARDWARE ACCESS VALIDATION"
        );

        List<Result> results =
                List.of(
                        control,
                        selected
                );

        test(
                control.pins().size() == 375

                && selected.pins().size() == 375,

                "All 375 physical pin access points analyzed"
        );

        test(
                control.sinks().size() == 245

                && selected.sinks().size() == 245,

                "All sink endpoints diagnosed"
        );

        test(
                control.connectedSinks() == 113

                && selected.connectedSinks() == 137,

                "Actual connected sink counts preserved"
        );

        test(
                control.failedSinks() == 132

                && selected.failedSinks() == 108,

                "Actual disconnected sink counts preserved"
        );

        test(
                results.stream()

                        .flatMap(
                                result ->
                                        result.sinks()
                                                .stream()
                        )

                        .allMatch(sink ->
                                !sink.connected()

                                || sink.occupiedReachable()
                        ),

                "Connected sinks remain reachable in occupied grids"
        );

        test(
                results.stream()

                        .flatMap(
                                result ->
                                        result.sinks()
                                                .stream()
                        )

                        .allMatch(sink ->
                                !sink.occupiedReachable()

                                || sink.staticReachable()
                        ),

                "Occupied reachability is a subset of static reachability"
        );

        test(
                results.stream()

                        .allMatch(
                                PinAccessAnalyzer
                                        ::validAccessAccounting
                        ),

                "Direct escape direction accounting"
        );

        test(
                results.stream()

                        .flatMap(
                                result ->
                                        result.pins()
                                                .stream()
                        )

                        .allMatch(pin ->
                                pin.availableNeighborhood()

                                <= pin.staticNeighborhood()
                        ),

                "Local pin neighborhood accounting"
        );

        test(
                results.stream()

                        .allMatch(result ->

                                result.layers()
                                        .size() == 4

                                && result.layers()
                                        .stream()
                                        .allMatch(
                                                LayerStatistics
                                                        ::accountingValid
                                        )

                                && result.layers()
                                        .stream()
                                        .mapToLong(
                                                LayerStatistics
                                                        ::totalNodes
                                        )
                                        .sum() == 11520
                        ),

                "All four layer resource partitions verified"
        );

        test(
                validBlockers(control)

                && validBlockers(selected),

                "Foreign-wire blocking counts independently verified"
        );

        test(
                controlOwners.equals(
                        controlGrid.getWireOwners()
                )

                && selectedOwners.equals(
                        selectedGrid.getWireOwners()
                )

                && controlObstacles.equals(
                        controlGrid.getObstacles()
                )

                && selectedObstacles.equals(
                        selectedGrid.getObstacles()
                ),

                "Access analysis is completely read-only"
        );

        // ==============================================
        // PHASE 6: REPORT EXPORT
        // ==============================================

        System.out.println(
                "\nPHASE 6: PIN ACCESS REPORT EXPORT"
        );

        List<Path> exported =
                analyzer.export(
                        control,
                        selected
                );

        test(
                validExports(exported),

                "Nine pin access reports exported"
        );

        boolean previousPreserved =
                true;

        for (var entry :
                snapshots.entrySet()) {

            if (!Arrays.equals(
                    entry.getValue(),

                    Files.readAllBytes(
                            entry.getKey()
                    )
            )) {

                previousPreserved = false;

                break;
            }
        }

        test(
                previousPreserved,

                "Previous V15 reports preserved"
        );

        // ==============================================
        // FINAL SUMMARY
        // ==============================================

        System.out.println(
                "\n"
                + analyzer.createReport(
                        control,
                        selected
                )
        );

        System.out.println(
                "=========================================="
        );

        System.out.println(
                "ALL " + passedTests

                + " PIN ACCESS ANALYZER TESTS PASSED!"
        );

        System.out.println(
                "=========================================="
        );

        System.out.println(
                "PHYSICAL GATES: 119"
        );

        System.out.println(
                "ELECTRICAL NETS: 130"
        );

        System.out.println(
                "PHYSICAL PINS ANALYZED: 375"
        );

        System.out.println(
                "TOTAL ROUTING GRID NODES: 11520"
        );

        System.out.printf(
                Locale.US,
                "V15 CONNECTIVITY: %.4f%%%n",
                selected.connectivity()
        );

        System.out.println(
                "DISCONNECTED SINKS ANALYZED: "
                + selected.failedSinks()
        );

        System.out.println(
                "STATIC ISOLATED PINS: "
                + selected.staticIsolatedPins()
        );

        System.out.println(
                "OCCUPANCY ISOLATED PINS: "
                + selected.occupancyIsolatedPins()
        );

        System.out.println(
                "SINGLE-EXIT PINS: "
                + selected.singleExitPins()
        );

        System.out.println(
                "AVAILABLE PIN EXITS: "
                + selected.availableExits()
        );

        System.out.println(
                "LOCAL BLOCKING NETS: "
                + selected.blockers().size()
        );

        for (FailureType type :
                FailureType.values()) {

            System.out.println(
                    type + ": "
                    + selected.count(type)
            );
        }

        System.out.println(
                "PIN ACCESS ANALYSIS: VERIFIED"
        );

        System.out.println(
                "PREVIOUS ROUTING: PRESERVED"
        );

        System.out.println(
                "NEW PHYSICAL ROUTING: NOT PERFORMED"
        );

        System.out.println(
                "REPORTS EXPORTED: "
                + exported.size()
        );

        for (Path file : exported) {

            System.out.println(
                    "EXPORTED: "
                    + file.getFileName()
            );
        }

        System.out.println(
                "REPORT DIRECTORY: "
                + OUTPUT_DIRECTORY
        );

        System.out.printf(
                Locale.US,
                "TOTAL EXECUTION TIME: %.3f seconds%n",
                elapsed(start) / 1000.0
        );

        System.out.println(
                "\nPIN ACCESS ANALYSIS ENGINE READY!"
        );

        System.out.println(
                "DAY 17 STEP 1 COMPLETE!"
        );

        System.out.println(
                "NEXT: PinEscapePlanner.java"
        );

        System.out.println(
                "=========================================="
        );
    }
}