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
import com.siliconroute.realrouting.RoutingPin;
import com.siliconroute.realrouting.RoutingPin.GridPoint;
import com.siliconroute.realrouting.RoutingPin.PinKey;
import com.siliconroute.realrouting.PhysicalNetlistBuilder;

import com.siliconroute.realrouting.PhysicalNetlistBuilder.PhysicalNetlist;

import com.siliconroute.placementopt.PlacementLegalizer;
import com.siliconroute.placementopt.PlacementRoutingBridge;
import com.siliconroute.placementopt.PlacementOptimizationVisualizer;

import com.siliconroute.pinaccess.PinAccessAnalyzer.SinkDiagnosis;
import com.siliconroute.pinaccess.PinAccessAnalyzer.LayerStatistics;

import com.siliconroute.pinaccess.PinEscapePlanner.EscapeCandidate;
import com.siliconroute.pinaccess.PinEscapePlanner.EscapeStatus;
import com.siliconroute.pinaccess.PinEscapePlanner.PinPlan;
import com.siliconroute.pinaccess.PinEscapePlanner.PlanningResult;

public final class RoutingResourcePlanner {

    private static final Path EDA = Path.of(

            System.getProperty("user.home"),

            "Documents",

            "SiliconRoute_EDA"
    );

    private static final Path JOINT =

            EDA.resolve("joint_optimization_reports");

    private static final Path OUTPUT =

            EDA.resolve("routing_resource_reports");

    private static int passedTests;

    // ==========================================
    // RESOURCE PLANNING MODES
    // ==========================================

    public enum PlanningMode {

        STRICT_AVAILABLE_ONLY,

        CONDITIONAL_EXTENSION
    }

    public enum AllocationStatus {

        AVAILABLE_PAIR,

        CONDITIONAL_PAIR,

        UNASSIGNED
    }

    // ==========================================
    // LAYER CAPACITY MODEL
    // ==========================================

    public record LayerCapacity(

            int layer,

            long totalNodes,

            long blockedNodes,

            long occupiedWireNodes,

            long emptyNodes,

            long potentialOverCellNodes

    ) {

        public long nonblockedNodes() {

            return totalNodes - blockedNodes;
        }

        public double wireUtilization() {

            return nonblockedNodes() == 0

                    ? 0.0

                    : 100.0 * occupiedWireNodes

                    / nonblockedNodes();
        }

        public long projectedNonblockedNodes() {

            return nonblockedNodes()

                    + potentialOverCellNodes;
        }

        public double projectedWireUtilization() {

            return projectedNonblockedNodes() == 0

                    ? 0.0

                    : 100.0 * occupiedWireNodes

                    / projectedNonblockedNodes();
        }
    }

    // ==========================================
    // HYPOTHETICAL UPPER-LAYER RESOURCE
    // ==========================================

    public record OverCellResource(

            GridPoint location,

            String gateName,

            String gateType
    ) {
    }

    // ==========================================
    // PAIRED ESCAPE CHOICE
    // ==========================================

    public record PairChoice(

            EscapeCandidate driver,

            EscapeCandidate sink,

            Set<BitRef> blockers,

            int foreignNodeHits,

            int newReservationNodes,

            long resourceCost,

            boolean immediatelyAvailable

    ) {

        public PairChoice {

            blockers = Set.copyOf(blockers);
        }

        public Set<GridPoint> resources() {

            Set<GridPoint> nodes =
                    new LinkedHashSet<>();

            nodes.addAll(driver.path());

            nodes.addAll(sink.path());

            return Collections.unmodifiableSet(nodes);
        }

        public AllocationStatus status() {

            return immediatelyAvailable

                    ? AllocationStatus.AVAILABLE_PAIR

                    : AllocationStatus.CONDITIONAL_PAIR;
        }
    }

    // ==========================================
    // CONNECTION ALLOCATION DECISION
    // ==========================================

    public record Allocation(

            SinkDiagnosis connection,

            PairChoice choice
    ) {

        public boolean assigned() {

            return choice != null;
        }

        public AllocationStatus status() {

            return assigned()

                    ? choice.status()

                    : AllocationStatus.UNASSIGNED;
        }
    }

    // ==========================================
    // IMMUTABLE RESOURCE PLAN
    // ==========================================

    public record ResourcePlan(

            PlanningMode mode,

            List<Allocation> allocations,

            Map<PinKey, EscapeCandidate> selectedPaths,

            Map<GridPoint, BitRef> reservations

    ) {

        public ResourcePlan {

            allocations =
                    List.copyOf(allocations);

            selectedPaths =
                    Map.copyOf(selectedPaths);

            reservations =
                    Map.copyOf(reservations);
        }

        public long count(
                AllocationStatus status
        ) {

            return allocations.stream()

                    .filter(item ->
                            item.status() == status)

                    .count();
        }

        public long assignedConnections() {

            return allocations.stream()

                    .filter(Allocation::assigned)

                    .count();
        }

        public long unassignedConnections() {

            return allocations.size()

                    - assignedConnections();
        }

        public long reservedNodes() {

            return reservations.size();
        }

        public long reservedNodes(
                int layer
        ) {

            return reservations.keySet()

                    .stream()

                    .filter(point ->
                            point.layer() == layer)

                    .count();
        }

        public Set<BitRef> blockingNets() {

            Set<BitRef> result =
                    new LinkedHashSet<>();

            for (Allocation allocation :
                    allocations) {

                if (allocation.assigned()) {

                    result.addAll(

                            allocation.choice()
                            .blockers()
                    );
                }
            }

            return Collections.unmodifiableSet(result);
        }
    }

    // ==========================================
    // COMPLETE RESOURCE PLANNING RESULT
    // ==========================================

    public record Result(

            String module,

            List<LayerCapacity> layers,

            List<OverCellResource> overCellResources,

            ResourcePlan strictPlan,

            ResourcePlan conditionalPlan,

            double elapsedMilliseconds

    ) {

        public Result {

            layers = List.copyOf(layers);

            overCellResources =
                    List.copyOf(overCellResources);
        }

        public long totalNodes() {

            return layers.stream()

                    .mapToLong(LayerCapacity::totalNodes)

                    .sum();
        }

        public long blockedNodes() {

            return layers.stream()

                    .mapToLong(LayerCapacity::blockedNodes)

                    .sum();
        }

        public long nonblockedNodes() {

            return totalNodes() - blockedNodes();
        }

        public long potentialOverCellNodes() {

            return overCellResources.size();
        }

        public long projectedNonblockedNodes() {

            return nonblockedNodes()

                    + potentialOverCellNodes();
        }

        public double projectedCapacityGain() {

            return nonblockedNodes() == 0

                    ? 0.0

                    : 100.0 * potentialOverCellNodes()

                    / nonblockedNodes();
        }
    }

    // ==========================================
    // POINT ORDERING
    // ==========================================

    private static final Comparator<GridPoint> POINT_ORDER =

            Comparator.comparingInt(GridPoint::layer)

                    .thenComparingInt(GridPoint::y)

                    .thenComparingInt(GridPoint::x);

    // ==========================================
    // GEOMETRY CHECK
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

    // ==========================================
    // UPPER-LAYER CAPACITY ANALYSIS
    // ==========================================

    private static List<OverCellResource>
            findOverCellResources(

                    PhysicalNetlist netlist,

                    RoutingGrid grid
            ) {

        List<OverCellResource> resources =
                new ArrayList<>();

        for (GridPoint point :

                grid.getObstacles()) {

            // M1 = layer 0
            // M2 = layer 1
            // Upper-layer experiment begins at M3.

            if (point.layer() < 2) {

                continue;
            }

            if (!grid.isBlocked(point)) {

                continue;
            }

            if (netlist.getLocationIndex()
                    .containsKey(point)) {

                continue;
            }

            if (grid.getWireOwner(point)
                    .isPresent()) {

                continue;
            }

            for (PlacedGate gate :

                    netlist.getPlacedGates()) {

                if (insideGate(point, gate)) {

                    resources.add(

                            new OverCellResource(

                                    point,

                                    gate.instanceName(),

                                    gate.gateType()
                            )
                    );

                    break;
                }
            }
        }

        resources.sort(

                Comparator.comparing(

                        OverCellResource::location,

                        POINT_ORDER
                )
        );

        return List.copyOf(resources);
    }

    private static List<LayerCapacity> analyzeLayers(

            PinAccessAnalyzer.Result analysis,

            List<OverCellResource> resources
    ) {

        List<LayerCapacity> result =
                new ArrayList<>();

        for (LayerStatistics layer :

                analysis.layers()) {

            long potential =
                    resources.stream()

                    .filter(resource ->

                            resource.location().layer()

                            == layer.layer()
                    )

                    .count();

            result.add(

                    new LayerCapacity(

                            layer.layer(),

                            layer.totalNodes(),

                            layer.blockedNodes(),

                            layer.wireOccupiedNodes(),

                            layer.emptyNodes(),

                            potential
                    )
            );
        }

        result.sort(

                Comparator.comparingInt(

                        LayerCapacity::layer
                )
        );

        return List.copyOf(result);
    }

    // ==========================================
    // MUTABLE PLANNING WORKSPACE
    // ==========================================

    private static final class Workspace {

        private final Map<PinKey, EscapeCandidate> paths =

                new LinkedHashMap<>();

        private final Map<GridPoint, BitRef> reservations =

                new LinkedHashMap<>();

        private final Map<PinKey, Allocation> allocations =

                new LinkedHashMap<>();

        private Workspace() {
        }

        private Workspace(
                ResourcePlan initial
        ) {

            paths.putAll(

                    initial.selectedPaths()
            );

            reservations.putAll(

                    initial.reservations()
            );

            for (Allocation allocation :

                    initial.allocations()) {

                if (allocation.assigned()) {

                    allocations.put(

                            allocation.connection().sink(),

                            allocation
                    );
                }
            }
        }
    }

    // ==========================================
    // LOCAL AVAILABILITY
    // ==========================================

    private static boolean readyNow(
            EscapeCandidate candidate
    ) {

        return candidate.immediatelyAvailable()

                && candidate.availableOnwardExits() > 0;
    }

    private static long availableCount(
            PinPlan plan
    ) {

        return plan.candidates().stream()

                .filter(RoutingResourcePlanner::readyNow)

                .count();
    }

    // ==========================================
    // FAILURE PRIORITIZATION
    // ==========================================

    private static List<SinkDiagnosis> orderFailures(

            PlanningResult escapeResult
    ) {

        Map<PinKey, PinPlan> index =
                escapeResult.planIndex();

        List<SinkDiagnosis> failures =
                new ArrayList<>(

                        escapeResult.failedConnections()
                );

        failures.sort(

                Comparator.comparingInt(

                        (SinkDiagnosis sink) ->

                        availableCount(
                                index.get(sink.driver())) > 0

                        && availableCount(
                                index.get(sink.sink())) > 0

                        ? 0 : 1
                )

                .thenComparingLong(sink ->

                        (long) index.get(sink.driver())

                        .candidates().size()

                        * index.get(sink.sink())

                        .candidates().size()
                )

                .thenComparing(SinkDiagnosis::netName)

                .thenComparing(sink ->
                        sink.sink().toString())
        );

        return failures;
    }

    // ==========================================
    // AVAILABLE PIN OPTIONS
    // ==========================================

    private static List<EscapeCandidate> optionsFor(

            PinKey key,

            Map<PinKey, PinPlan> index,

            Workspace workspace,

            PlanningMode mode
    ) {

        EscapeCandidate existing =
                workspace.paths.get(key);

        if (existing != null) {

            return List.of(existing);
        }

        PinPlan plan =
                index.get(key);

        if (plan == null) {

            return List.of();
        }

        if (mode == PlanningMode.STRICT_AVAILABLE_ONLY) {

            return plan.candidates()

                    .stream()

                    .filter(
                            RoutingResourcePlanner::readyNow
                    )

                    .toList();
        }

        return plan.candidates();
    }

    // ==========================================
    // RESOURCE COST CALCULATION
    // ==========================================

    private static PairChoice evaluatePair(

            SinkDiagnosis failure,

            EscapeCandidate driver,

            EscapeCandidate sink,

            Workspace workspace,

            Map<GridPoint, BitRef> owners,

            Map<Integer, LayerCapacity> layers,

            PlanningMode mode
    ) {

        if (!driver.bit().equals(failure.bit())

                || !sink.bit().equals(failure.bit())) {

            return null;
        }

        boolean available =

                readyNow(driver)

                && readyNow(sink);

        if (mode == PlanningMode.STRICT_AVAILABLE_ONLY

                && !available) {

            return null;
        }

        Set<GridPoint> points =
                new LinkedHashSet<>();

        points.addAll(driver.path());

        points.addAll(sink.path());

        Set<BitRef> blockers =
                new LinkedHashSet<>();

        int foreignHits = 0;

        int newNodes = 0;

        long cost = 0;

        for (GridPoint point : points) {

            BitRef reservedBy =

                    workspace.reservations.get(point);

            // Different electrical nets cannot reserve
            // the same resource in one planning scenario.

            if (reservedBy != null

                    && !reservedBy.equals(failure.bit())) {

                return null;
            }

            BitRef existingOwner =
                    owners.get(point);

            if (existingOwner != null

                    && !existingOwner.equals(failure.bit())) {

                if (mode ==
                        PlanningMode.STRICT_AVAILABLE_ONLY) {

                    return null;
                }

                blockers.add(existingOwner);

                foreignHits++;
            }

            if (reservedBy == null) {

                newNodes++;

                LayerCapacity layer =
                        layers.get(point.layer());

                long pressure =

                        Math.round(
                                layer.wireUtilization()
                        );

                cost += 10 + pressure;
            }
        }

        cost += 8L *

                (driver.vias() + sink.vias());

        cost += 3L *

                (driver.moves() + sink.moves());

        cost += 25L * foreignHits;

        return new PairChoice(

                driver,

                sink,

                blockers,

                foreignHits,

                newNodes,

                cost,

                available && blockers.isEmpty()
        );
    }

    // ==========================================
    // DETERMINISTIC PAIR RANKING
    // ==========================================

    private static final Comparator<PairChoice> PAIR_ORDER =

            Comparator.comparingInt(

                    (PairChoice pair) ->

                    pair.immediatelyAvailable()

                    ? 0 : 1
            )

            .thenComparingInt(

                    pair -> pair.blockers().size()
            )

            .thenComparingInt(

                    PairChoice::foreignNodeHits
            )

            .thenComparingLong(

                    PairChoice::resourceCost
            )

            .thenComparingInt(

                    PairChoice::newReservationNodes
            )

            .thenComparing(pair ->

                    pair.driver().path().toString()
            )

            .thenComparing(pair ->

                    pair.sink().path().toString()
            );

    // ==========================================
    // FIND BEST COMPATIBLE PAIR
    // ==========================================

    private static PairChoice choosePair(

            SinkDiagnosis failure,

            Map<PinKey, PinPlan> index,

            Workspace workspace,

            Map<GridPoint, BitRef> owners,

            Map<Integer, LayerCapacity> layers,

            PlanningMode mode
    ) {

        PairChoice best = null;

        List<EscapeCandidate> drivers =

                optionsFor(

                        failure.driver(),

                        index,

                        workspace,

                        mode
                );

        List<EscapeCandidate> sinks =

                optionsFor(

                        failure.sink(),

                        index,

                        workspace,

                        mode
                );

        for (EscapeCandidate driver : drivers) {

            for (EscapeCandidate sink : sinks) {

                PairChoice candidate =

                        evaluatePair(

                                failure,

                                driver,

                                sink,

                                workspace,

                                owners,

                                layers,

                                mode
                        );

                if (candidate != null

                        && (best == null

                        || PAIR_ORDER.compare(

                                candidate,

                                best

                        ) < 0)) {

                    best = candidate;
                }
            }
        }

        return best;
    }

    // ==========================================
    // RESERVE PROPOSED RESOURCES
    // ==========================================

    private static void reserve(

            Workspace workspace,

            SinkDiagnosis failure,

            PairChoice choice
    ) {

        for (GridPoint point :

                choice.resources()) {

            BitRef existing =

                    workspace.reservations.putIfAbsent(

                            point,

                            failure.bit()
                    );

            if (existing != null

                    && !existing.equals(failure.bit())) {

                throw new IllegalStateException(

                        "Conflicting proposed reservation"
                );
            }
        }

        workspace.paths.put(

                choice.driver().pin(),

                choice.driver()
        );

        workspace.paths.put(

                choice.sink().pin(),

                choice.sink()
        );

        workspace.allocations.put(

                failure.sink(),

                new Allocation(failure, choice)
        );
    }

    // ==========================================
    // BUILD RESOURCE PLAN
    // ==========================================

    private static ResourcePlan allocate(

            PlanningMode mode,

            PlanningResult escapeResult,

            Map<GridPoint, BitRef> owners,

            List<LayerCapacity> layerList,

            ResourcePlan initial
    ) {

        Workspace workspace =

                initial == null

                ? new Workspace()

                : new Workspace(initial);

        Map<Integer, LayerCapacity> layers =

                new LinkedHashMap<>();

        for (LayerCapacity layer : layerList) {

            layers.put(layer.layer(), layer);
        }

        Map<PinKey, PinPlan> index =
                escapeResult.planIndex();

        List<SinkDiagnosis> ordered =
                orderFailures(escapeResult);

        for (SinkDiagnosis failure : ordered) {

            if (workspace.allocations.containsKey(

                    failure.sink())) {

                continue;
            }

            PairChoice choice =

                    choosePair(

                            failure,

                            index,

                            workspace,

                            owners,

                            layers,

                            mode
                    );

            if (choice != null) {

                reserve(

                        workspace,

                        failure,

                        choice
                );
            }
        }

        List<Allocation> decisions =
                new ArrayList<>();

        for (SinkDiagnosis failure : ordered) {

            decisions.add(

                    workspace.allocations.getOrDefault(

                            failure.sink(),

                            new Allocation(failure, null)
                    )
            );
        }

        return new ResourcePlan(

                mode,

                decisions,

                workspace.paths,

                workspace.reservations
        );
    }

    // ==========================================
    // PUBLIC PLANNING API
    // ==========================================

    public Result plan(

            PhysicalNetlist netlist,

            RoutingGrid grid,

            PinAccessAnalyzer.Result analysis,

            PlanningResult escapeResult
    ) {

        if (!netlist.getModuleName()

                .equals(analysis.module())

                || !analysis.module()

                .equals(escapeResult.module())) {

            throw new IllegalArgumentException(

                    "Resource planner module mismatch"
            );
        }

        long start = System.nanoTime();

        Map<GridPoint, BitRef> owners =

                Map.copyOf(grid.getWireOwners());

        List<OverCellResource> potential =

                findOverCellResources(

                        netlist,

                        grid
                );

        List<LayerCapacity> layers =

                analyzeLayers(

                        analysis,

                        potential
                );

        ResourcePlan strict =

                allocate(

                        PlanningMode.STRICT_AVAILABLE_ONLY,

                        escapeResult,

                        owners,

                        layers,

                        null
                );

        ResourcePlan conditional =

                allocate(

                        PlanningMode.CONDITIONAL_EXTENSION,

                        escapeResult,

                        owners,

                        layers,

                        strict
                );

        double elapsed =

                (System.nanoTime() - start)

                / 1_000_000.0;

        return new Result(

                netlist.getModuleName(),

                layers,

                potential,

                strict,

                conditional,

                elapsed
        );
    }

    // ==========================================
    // INDEPENDENT RESOURCE PLAN VALIDATION
    // ==========================================

    public static boolean validate(

            ResourcePlan plan,

            PhysicalNetlist netlist,

            RoutingGrid grid,

            PlanningResult escapeResult
    ) {

        Map<GridPoint, BitRef> expectedReservations =

                new LinkedHashMap<>();

        Map<PinKey, EscapeCandidate> expectedPaths =

                new LinkedHashMap<>();

        Set<PinKey> expectedSinks =
                new HashSet<>();

        for (SinkDiagnosis failure :

                escapeResult.failedConnections()) {

            expectedSinks.add(failure.sink());
        }

        Set<PinKey> actualSinks =
                new HashSet<>();

        Map<GridPoint, BitRef> owners =

                grid.getWireOwners();

        for (Allocation allocation :

                plan.allocations()) {

            SinkDiagnosis failure =
                    allocation.connection();

            if (!actualSinks.add(failure.sink())) {

                return false;
            }

            if (!expectedSinks.contains(

                    failure.sink())) {

                return false;
            }

            if (!allocation.assigned()) {

                continue;
            }

            PairChoice choice =
                    allocation.choice();

            if (!choice.driver().pin()

                    .equals(failure.driver())

                    || !choice.sink().pin()

                    .equals(failure.sink())) {

                return false;
            }

            Set<BitRef> actualBlockers =
                    new HashSet<>();

            int actualForeignHits = 0;

            for (GridPoint point :

                    choice.resources()) {

                BitRef previous =

                        expectedReservations.putIfAbsent(

                                point,

                                failure.bit()
                        );

                if (previous != null

                        && !previous.equals(failure.bit())) {

                    return false;
                }

                BitRef owner =
                        owners.get(point);

                if (owner != null

                        && !owner.equals(failure.bit())) {

                    actualBlockers.add(owner);

                    actualForeignHits++;
                }
            }

            if (!actualBlockers.equals(

                    choice.blockers())

                    || actualForeignHits !=

                    choice.foreignNodeHits()) {

                return false;
            }

            boolean actualAvailable =

                    actualBlockers.isEmpty()

                    && readyNow(choice.driver())

                    && readyNow(choice.sink());

            if (actualAvailable !=

                    choice.immediatelyAvailable()) {

                return false;
            }

            if (plan.mode() ==

                    PlanningMode.STRICT_AVAILABLE_ONLY

                    && !actualAvailable) {

                return false;
            }

            for (EscapeCandidate path :

                    List.of(

                            choice.driver(),

                            choice.sink()
                    )) {

                EscapeCandidate previous =

                        expectedPaths.putIfAbsent(

                                path.pin(),

                                path
                        );

                if (previous != null

                        && !previous.equals(path)) {

                    return false;
                }
            }
        }

        if (!expectedSinks.equals(actualSinks)

                || !expectedPaths.equals(

                        plan.selectedPaths())

                || !expectedReservations.equals(

                        plan.reservations())) {

            return false;
        }

        // Validate every unique selected path using
        // the independent Step 2 validator.

        for (EscapeCandidate path :

                plan.selectedPaths().values()) {

            if (!PinEscapePlanner.verifyCandidate(

                    path,

                    netlist,

                    grid,

                    escapeResult.options())) {

                return false;
            }
        }

        return true;
    }

    // ==========================================
    // REPORT UTILITIES
    // ==========================================

    private static String csv(Object... values) {

        StringJoiner line =
                new StringJoiner(",");

        for (Object value : values) {

            String text =
                    String.valueOf(value);

            line.add(

                    "\""

                    + text.replace("\"", "\"\"")

                    + "\""
            );
        }

        return line.toString();
    }

    private static String nameOf(

            PhysicalNetlist netlist,

            BitRef bit
    ) {

        var net =
                netlist.getNetIndex().get(bit);

        return net == null

                ? bit.toString()

                : net.getName();
    }

    private static String format(
            double value
    ) {

        return String.format(

                Locale.US,

                "%.4f",

                value
        );
    }

    // ==========================================
    // RESOURCE SUMMARY
    // ==========================================

    public static String createSummary(

            Result result,

            PinAccessAnalyzer.Result analysis
    ) {

        StringBuilder report =
                new StringBuilder();

        report.append(

                "==========================================\n"

                + "SILICONROUTE V16 - ROUTING RESOURCE PLANNER\n"

                + "==========================================\n\n"
        );

        report.append("Module: ")
                .append(result.module())
                .append('\n');

        report.append("Actual connected sinks: ")
                .append(analysis.connectedSinks())
                .append('\n');

        report.append("Actual disconnected sinks: ")
                .append(analysis.failedSinks())
                .append('\n');

        report.append("Actual connectivity: ")
                .append(format(

                        100.0 * analysis.connectedSinks()

                        / analysis.sinks().size()
                ))
                .append("%\n\n");

        report.append("CURRENT ROUTING CAPACITY\n");

        report.append(
                "------------------------------------------\n"
        );

        report.append("Total grid nodes: ")
                .append(result.totalNodes())
                .append('\n');

        report.append("Blocked nodes: ")
                .append(result.blockedNodes())
                .append('\n');

        report.append("Nonblocked routing nodes: ")
                .append(result.nonblockedNodes())
                .append("\n\n");

        report.append("LAYER CAPACITY ANALYSIS\n");

        report.append(
                "------------------------------------------\n"
        );

        for (LayerCapacity layer :

                result.layers()) {

            report.append(
                    String.format(

                            Locale.US,

                            "M%d | Total=%d | Blocked=%d"
                            + " | Wire=%d | Empty=%d"
                            + " | Utilization=%.2f%%"
                            + " | Potential=%d%n",

                            layer.layer() + 1,

                            layer.totalNodes(),

                            layer.blockedNodes(),

                            layer.occupiedWireNodes(),

                            layer.emptyNodes(),

                            layer.wireUtilization(),

                            layer.potentialOverCellNodes()
                    )
            );
        }

        report.append("\nUPPER-LAYER CAPACITY EXPERIMENT\n");

        report.append(
                "------------------------------------------\n"
        );

        report.append("Potential over-cell nodes: ")
                .append(result.potentialOverCellNodes())
                .append('\n');

        report.append("Projected nonblocked capacity: ")
                .append(result.projectedNonblockedNodes())
                .append('\n');

        report.append("Projected capacity gain: ")
                .append(format(

                        result.projectedCapacityGain()
                ))
                .append("%\n");

        report.append(
                "Obstacle removal: NOT PERFORMED\n"
        );

        report.append(
                "Technology legality: NOT ESTABLISHED\n"
        );

        report.append("\nRESOURCE RESERVATION COMPARISON\n");

        report.append(
                "------------------------------------------\n"
        );

        ResourcePlan strict =
                result.strictPlan();

        ResourcePlan mixed =
                result.conditionalPlan();

        report.append(String.format(

                "%-30s %12s %12s%n",

                "Metric",

                "Strict",

                "Conditional"
        ));

        appendMetric(

                report,

                "Assigned connections",

                strict.assignedConnections(),

                mixed.assignedConnections()
        );

        appendMetric(

                report,

                "Available pairs",

                strict.count(
                        AllocationStatus.AVAILABLE_PAIR
                ),

                mixed.count(
                        AllocationStatus.AVAILABLE_PAIR
                )
        );

        appendMetric(

                report,

                "Conditional pairs",

                strict.count(
                        AllocationStatus.CONDITIONAL_PAIR
                ),

                mixed.count(
                        AllocationStatus.CONDITIONAL_PAIR
                )
        );

        appendMetric(

                report,

                "Unassigned connections",

                strict.unassignedConnections(),

                mixed.unassignedConnections()
        );

        appendMetric(

                report,

                "Selected pin paths",

                strict.selectedPaths().size(),

                mixed.selectedPaths().size()
        );

        appendMetric(

                report,

                "Reserved nodes",

                strict.reservedNodes(),

                mixed.reservedNodes()
        );

        appendMetric(

                report,

                "Blocking nets",

                strict.blockingNets().size(),

                mixed.blockingNets().size()
        );

        report.append("\nLAYER RESERVATION DISTRIBUTION\n");

        report.append(
                "------------------------------------------\n"
        );

        for (LayerCapacity layer :

                result.layers()) {

            report.append(

                    String.format(

                            "M%d | Strict=%d"
                            + " | Conditional=%d%n",

                            layer.layer() + 1,

                            strict.reservedNodes(
                                    layer.layer()
                            ),

                            mixed.reservedNodes(
                                    layer.layer()
                            )
                    )
            );
        }

        report.append("\nFINAL RESOURCE PLANNING STATUS\n");

        report.append(
                "------------------------------------------\n"
        );

        report.append(
                "Reservations are read-only proposals.\n"
        );

        report.append(
                "Conditional paths require further recovery.\n"
        );

        report.append(
                "Onward routing space is not reserved.\n"
        );

        report.append(
                "Full connection recovery: NOT PERFORMED\n"
        );

        report.append(
                "Upper-layer obstacle removal: NOT PERFORMED\n"
        );

        report.append(
                "Previous V15 routing: PRESERVED\n"
        );

        report.append(
                "Manufacturing sign-off: NOT PERFORMED\n"
        );

        report.append("Planning time: ")
                .append(format(

                        result.elapsedMilliseconds()
                ))
                .append(" ms\n");

        return report.toString();
    }

    private static void appendMetric(

            StringBuilder report,

            String label,

            long strict,

            long conditional
    ) {

        report.append(

                String.format(

                        "%-30s %12d %12d%n",

                        label,

                        strict,

                        conditional
                )
        );
    }

    // ==========================================
    // CSV EXPORT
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

    private static List<String> allocationRows(

            ResourcePlan plan
    ) {

        List<String> rows =
                new ArrayList<>();

        rows.add(

                "Net,Bit,Driver_Pin,Sink_Pin,"
                + "Failure_Type,Status,Blockers,"
                + "Foreign_Hits,Resource_Cost"
        );

        for (Allocation allocation :

                plan.allocations()) {

            SinkDiagnosis failure =
                    allocation.connection();

            PairChoice choice =
                    allocation.choice();

            rows.add(

                    csv(

                            failure.netName(),

                            failure.bit(),

                            failure.driver(),

                            failure.sink(),

                            failure.type(),

                            allocation.status(),

                            choice == null

                            ? ""

                            : choice.blockers()

                            .stream()

                            .map(Object::toString)

                            .sorted()

                            .toList(),

                            choice == null

                            ? 0

                            : choice.foreignNodeHits(),

                            choice == null

                            ? 0

                            : choice.resourceCost()
                    )
            );
        }

        return rows;
    }

    public static List<Path> export(

            Result result,

            PhysicalNetlist netlist,

            PinAccessAnalyzer.Result analysis

    ) throws IOException {

        Files.createDirectories(OUTPUT);

        List<Path> files =
                new ArrayList<>();

        Path summary = OUTPUT.resolve(

                "alu_routing_resource_summary.txt"
        );

        Files.writeString(

                summary,

                createSummary(result, analysis),

                StandardCharsets.UTF_8
        );

        files.add(summary);

        List<String> layers =
                new ArrayList<>();

        layers.add(

                "Layer,Total_Nodes,Blocked_Nodes,"
                + "Nonblocked_Nodes,Wire_Nodes,Empty_Nodes,"
                + "Wire_Utilization,Potential_Overcell_Nodes,"
                + "Projected_Capacity,Projected_Utilization,"
                + "Strict_Reservations,Conditional_Reservations"
        );

        for (LayerCapacity layer :
                result.layers()) {

            layers.add(

                    csv(

                            layer.layer(),

                            layer.totalNodes(),

                            layer.blockedNodes(),

                            layer.nonblockedNodes(),

                            layer.occupiedWireNodes(),

                            layer.emptyNodes(),

                            layer.wireUtilization(),

                            layer.potentialOverCellNodes(),

                            layer.projectedNonblockedNodes(),

                            layer.projectedWireUtilization(),

                            result.strictPlan()

                            .reservedNodes(layer.layer()),

                            result.conditionalPlan()

                            .reservedNodes(layer.layer())
                    )
            );
        }

        write(

                files,

                "alu_layer_resource_capacity.csv",

                layers
        );

        write(

                files,

                "alu_strict_resource_allocations.csv",

                allocationRows(result.strictPlan())
        );

        write(

                files,

                "alu_conditional_resource_allocations.csv",

                allocationRows(result.conditionalPlan())
        );

        List<String> pathPoints =
                new ArrayList<>();

        pathPoints.add(

                "Planning_Mode,Pin_Key,Bit,"
                + "Point_Index,X,Y,Layer"
        );

        for (ResourcePlan plan :

                List.of(

                        result.strictPlan(),

                        result.conditionalPlan()
                )) {

            List<EscapeCandidate> selected =

                    new ArrayList<>(

                            plan.selectedPaths().values()
                    );

            selected.sort(

                    Comparator.comparing(

                            path -> path.pin().toString()
                    )
            );

            for (EscapeCandidate path : selected) {

                for (int i = 0;

                        i < path.path().size();

                        i++) {

                    GridPoint point =
                            path.path().get(i);

                    pathPoints.add(

                            csv(

                                    plan.mode(),

                                    path.pin(),

                                    path.bit(),

                                    i,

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

                "alu_planned_escape_resources.csv",

                pathPoints
        );

        List<String> upper =
                new ArrayList<>();

        upper.add(

                "X,Y,Layer,Gate_Name,Gate_Type,Status"
        );

        for (OverCellResource resource :

                result.overCellResources()) {

            upper.add(

                    csv(

                            resource.location().x(),

                            resource.location().y(),

                            resource.location().layer(),

                            resource.gateName(),

                            resource.gateType(),

                            "HYPOTHETICAL_ONLY"
                    )
            );
        }

        write(

                files,

                "alu_upper_layer_resource_candidates.csv",

                upper
        );

        List<String> blockers =
                new ArrayList<>();

        blockers.add(

                "Rank,Bit,Net,Affected_Allocations"
        );

        Map<BitRef, Integer> frequencies =

                new LinkedHashMap<>();

        for (Allocation allocation :

                result.conditionalPlan().allocations()) {

            if (!allocation.assigned()) {

                continue;
            }

            for (BitRef bit :

                    allocation.choice().blockers()) {

                frequencies.merge(bit, 1, Integer::sum);
            }
        }

        List<Map.Entry<BitRef, Integer>> ranking =

                new ArrayList<>(frequencies.entrySet());

        ranking.sort(

                Comparator

                .<Map.Entry<BitRef, Integer>>

                comparingInt(Map.Entry::getValue)

                .reversed()

                .thenComparing(entry ->

                        entry.getKey().toString())
        );

        for (int i = 0; i < ranking.size(); i++) {

            var entry = ranking.get(i);

            blockers.add(

                    csv(

                            i + 1,

                            entry.getKey(),

                            nameOf(netlist, entry.getKey()),

                            entry.getValue()
                    )
            );
        }

        write(

                files,

                "alu_resource_blocking_nets.csv",

                blockers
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

    private static boolean immutable(
            List<?> list
    ) {

        try {

            list.add(null);

            list.remove(list.size() - 1);

            return false;

        } catch (UnsupportedOperationException ex) {

            return true;
        }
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

                "SILICONROUTE V16 - ROUTING RESOURCE PLANNER"
        );

        System.out.println(

                "DAY 17 - STEP 3"
        );

        System.out.println(

                "=========================================="
        );

        Path previousV15 =

                JOINT.resolve(

                        "alu_joint_optimization_summary.txt"
                );

        Path previousEscape =

                EDA.resolve("pin_escape_reports")

                .resolve("alu_pin_escape_summary.txt");

        byte[] previousV15Bytes =

                Files.readAllBytes(previousV15);

        byte[] previousEscapeBytes =

                Files.readAllBytes(previousEscape);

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

        Set<String> connectedNames =

                data.selected()

                .audit()

                .connectedPins();

        for (RoutingPin pin :

                selected.getPins()) {

            if (connectedNames.contains(

                    pin.getKey().toString())) {

                connected.add(pin.getKey());
            }
        }

        Map<GridPoint, BitRef> originalOwners =

                Map.copyOf(grid.getWireOwners());

        Set<GridPoint> originalObstacles =

                Set.copyOf(grid.getObstacles());

        Map<PinKey, RoutingPin> originalPins =

                Map.copyOf(selected.getPinIndex());

        PinAccessAnalyzer.Result analysis =

                new PinAccessAnalyzer()

                .analyze(

                        "OPTIMIZED",

                        selected,

                        grid,

                        connected
                );

        PlanningResult escapeResult =

                new PinEscapePlanner()

                .plan(

                        selected,

                        grid,

                        analysis
                );

        RoutingResourcePlanner planner =

                new RoutingResourcePlanner();

        Result result =

                planner.plan(

                        selected,

                        grid,

                        analysis,

                        escapeResult
                );

        ResourcePlan strict =
                result.strictPlan();

        ResourcePlan mixed =
                result.conditionalPlan();

        System.out.println(

                "\nRUNNING RESOURCE PLANNING TESTS\n"
        );

        // TEST 01

        check(

                selected.getGateCount() == 119

                && selected.getNetCount() == 130

                && selected.getPinCount() == 375,

                "Actual ALU hardware inventory"
        );

        // TEST 02

        check(

                selected.getConfig().getLayerCount() == 4,

                "Four metal layers preserved"
        );

        // TEST 03

        check(

                analysis.connectedSinks() == 137

                && analysis.failedSinks() == 108,

                "Actual V15 connectivity reference"
        );

        // TEST 04

        check(

                escapeResult.plans().size() == 190

                && escapeResult.failedConnections()

                .size() == 108,

                "Actual escape target reference"
        );

        // TEST 05

        check(

                escapeResult.count(
                        EscapeStatus.AVAILABLE) == 99

                && escapeResult.count(
                        EscapeStatus.CONDITIONAL_REQUIRES_RIPUP)
                        == 91

                && escapeResult.count(
                        EscapeStatus.NO_ESCAPE_WITHIN_LIMIT)
                        == 0,

                "Actual pin escape classification"
        );

        // TEST 06

        check(

                escapeResult.totalCandidates() == 281

                && escapeResult.availableCandidates() == 130

                && escapeResult.conditionalCandidates() == 151,

                "Actual 281 escape candidates reproduced"
        );

        // TEST 07

        Map<PinKey, PinPlan> escapeIndex =

                escapeResult.planIndex();

        long bothAvailable =

                escapeResult.failedConnections()

                .stream()

                .filter(failure ->

                        escapeIndex.get(failure.driver())

                        .status() == EscapeStatus.AVAILABLE

                        && escapeIndex.get(failure.sink())

                        .status() == EscapeStatus.AVAILABLE
                )

                .count();

        check(

                bothAvailable == 18,

                "Actual available endpoint pair reference"
        );

        // TEST 08

        check(

                result.totalNodes() == 11520

                && result.blockedNodes() == 3711

                && result.nonblockedNodes() == 7809,

                "Actual routing grid capacity"
        );

        // TEST 09

        check(

                grid.validateGrid().isEmpty(),

                "Original routing grid valid"
        );

        // TEST 10

        check(

                strict.allocations().size() == 108,

                "Strict plan covers all failed connections"
        );

        // TEST 11

        check(

                mixed.allocations().size() == 108,

                "Conditional plan covers all failed connections"
        );

        // TEST 12

        check(

                strict.assignedConnections() <= 18

                && strict.count(

                        AllocationStatus.CONDITIONAL_PAIR

                ) == 0,

                "Strict availability constraints"
        );

        // TEST 13

        check(

                validate(

                        strict,

                        selected,

                        grid,

                        escapeResult
                ),

                "Independent strict reservation validation"
        );

        // TEST 14

        check(

                validate(

                        mixed,

                        selected,

                        grid,

                        escapeResult
                ),

                "Independent conditional reservation validation"
        );

        // TEST 15

        check(

                strict.selectedPaths()

                .entrySet()

                .stream()

                .allMatch(entry ->

                        entry.getValue().equals(

                                mixed.selectedPaths()

                                .get(entry.getKey())
                        )
                ),

                "Strict escape paths preserved"
        );

        // TEST 16

        check(

                mixed.assignedConnections()

                >= strict.assignedConnections(),

                "Conditional extension is nonregressive"
        );

        // TEST 17

        check(

                mixed.allocations()

                .stream()

                .filter(Allocation::assigned)

                .noneMatch(allocation ->

                        allocation.choice()

                        .blockers()

                        .contains(

                                allocation.connection().bit()
                        )
                ),

                "Same-net resources shared correctly"
        );

        // TEST 18

        check(

                result.overCellResources()

                .stream()

                .allMatch(resource ->

                        resource.location().layer() >= 2

                        && grid.isBlocked(

                                resource.location())

                        && !selected.getLocationIndex()

                        .containsKey(resource.location())

                        && grid.getWireOwner(

                                resource.location())

                        .isEmpty()
                ),

                "Upper-layer proposal protection"
        );

        // TEST 19

        long upperBlocked =

                result.layers().stream()

                .filter(layer -> layer.layer() >= 2)

                .mapToLong(LayerCapacity::blockedNodes)

                .sum();

        check(

                result.potentialOverCellNodes() > 0

                && result.potentialOverCellNodes()

                <= upperBlocked

                && result.overCellResources()

                .stream()

                .map(OverCellResource::location)

                .distinct()

                .count()

                == result.potentialOverCellNodes(),

                "Unique upper-layer capacity candidates"
        );

        // TEST 20

        check(

                result.projectedNonblockedNodes()

                == result.nonblockedNodes()

                + result.potentialOverCellNodes()

                && result.layers().stream()

                .mapToLong(

                        LayerCapacity::projectedNonblockedNodes

                ).sum()

                == result.projectedNonblockedNodes(),

                "Projected capacity accounting"
        );

        // TEST 21

        check(

                originalOwners.equals(

                        grid.getWireOwners())

                && originalObstacles.equals(

                        grid.getObstacles()),

                "Original wires and obstacles unchanged"
        );

        // TEST 22

        check(

                originalPins.equals(

                        selected.getPinIndex())

                && grid.validateGrid().isEmpty(),

                "Physical pin and routing integrity"
        );

        // TEST 23

        check(

                immutable(result.layers())

                && immutable(

                        result.overCellResources())

                && immutable(strict.allocations())

                && immutable(mixed.allocations()),

                "Immutable resource planning results"
        );

        // TEST 24

        Result repeated =

                planner.plan(

                        selected,

                        grid,

                        analysis,

                        escapeResult
                );

        check(

                strict.equals(repeated.strictPlan())

                && mixed.equals(repeated.conditionalPlan())

                && result.overCellResources().equals(

                        repeated.overCellResources()),

                "Deterministic resource allocation"
        );

        List<Path> exported =

                export(

                        result,

                        selected,

                        analysis
                );

        // TEST 25

        check(

                exported.size() == 7

                && exported.stream()

                .allMatch(Files::isRegularFile),

                "Seven resource reports exported"
        );

        // TEST 26

        check(

                Arrays.equals(

                        previousV15Bytes,

                        Files.readAllBytes(previousV15))

                && Arrays.equals(

                        previousEscapeBytes,

                        Files.readAllBytes(previousEscape)),

                "Previous development reports preserved"
        );

        // TEST 27

        check(

                Files.readAllLines(

                        OUTPUT.resolve(

                                "alu_strict_resource_allocations.csv"
                        )

                ).size() == 109

                && Files.readAllLines(

                        OUTPUT.resolve(

                                "alu_conditional_resource_allocations.csv"
                        )

                ).size() == 109,

                "Complete resource allocation CSV accounting"
        );

        System.out.println();

        System.out.println(

                createSummary(

                        result,

                        analysis
                )
        );

        System.out.println(

                "=========================================="
        );

        System.out.println(

                "FINAL ROUTING RESOURCE VERIFICATION"
        );

        System.out.println(

                "=========================================="
        );

        System.out.println(

                "ALL " + passedTests

                + " RESOURCE PLANNING TESTS PASSED!"
        );

        System.out.println(

                "119 ALU PHYSICAL GATES: VERIFIED"
        );

        System.out.println(

                "375 PHYSICAL PINS: VERIFIED"
        );

        System.out.println(

                "281 PIN ESCAPE CANDIDATES: VERIFIED"
        );

        System.out.println(

                "ACTUAL 55.9184% ALU REFERENCE: VERIFIED"
        );

        System.out.println(

                "STRICT RESOURCE PLANNING: VERIFIED"
        );

        System.out.println(

                "CONDITIONAL RESOURCE PLANNING: VERIFIED"
        );

        System.out.println(

                "UPPER-LAYER CAPACITY ANALYSIS: VERIFIED"
        );

        System.out.println(

                "ORIGINAL V15 ROUTING: PRESERVED"
        );

        System.out.println(

                "ACTUAL ROUTING MODIFICATION: NOT PERFORMED"
        );

        System.out.println(

                "REPORTS EXPORTED: " + exported.size()
        );

        for (Path path : exported) {

            System.out.println(

                    "EXPORTED: " + path.getFileName()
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

                "ROUTING RESOURCE PLANNER READY!"
        );

        System.out.println(

                "DAY 17 STEP 3 COMPLETE!"
        );

        System.out.println(

                "NEXT: AccessAwareNetlistBuilder.java"
        );

        System.out.println(

                "=========================================="
        );
    }
}