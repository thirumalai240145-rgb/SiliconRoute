package com.siliconroute.optimization;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.PriorityQueue;
import java.util.Set;

import com.siliconroute.eda.YosysCell.BitRef;
import com.siliconroute.eda.YosysDesign;
import com.siliconroute.eda.YosysNetlistImporter;

import com.siliconroute.realrouting.RoutingConfig;
import com.siliconroute.realrouting.RoutingGrid;
import com.siliconroute.realrouting.RoutingNet;
import com.siliconroute.realrouting.RoutingPin;
import com.siliconroute.realrouting.RoutingPin.GridPoint;
import com.siliconroute.realrouting.RoutingPin.PinKey;

import com.siliconroute.realrouting.PhysicalNetlistBuilder;
import com.siliconroute.realrouting.PhysicalNetlistBuilder.PhysicalNetlist;

import com.siliconroute.realrouting.MultiLayerRouter;
import com.siliconroute.realrouting.MultiLayerRouter.RouterOptions;
import com.siliconroute.realrouting.MultiLayerRouter.RoutingEdge;
import com.siliconroute.realrouting.MultiLayerRouter.NetRouteResult;
import com.siliconroute.realrouting.MultiLayerRouter.DesignRoutingResult;

import com.siliconroute.optimization.RipUpRerouteEngine.RoutingState;
import com.siliconroute.optimization.RipUpRerouteEngine.RoutingMetrics;
import com.siliconroute.optimization.RipUpRerouteEngine.RecoveryResult;

import com.siliconroute.optimization.NetPriorityOptimizer.PriorityResult;
import com.siliconroute.optimization.RoutingConflictAnalyzer.ConflictReport;

public final class NegotiatedCongestionRouter {

    public static final String VERSION = "V14";

    private static final Path EDA_DIRECTORY = Path.of(
            System.getProperty("user.home"),
            "Documents",
            "SiliconRoute_EDA"
    );

    private static final Path REPORT_DIRECTORY =
            EDA_DIRECTORY.resolve("negotiated_reports");

    private static int passedTests;

    // ==========================================
    // CONFIGURATION
    // ==========================================

    public record Options(

            int maximumRounds,

            int maximumSearchNodes,

            int initialPresentCost,

            int presentCostIncrement,

            int historicalCostIncrement,

            int maximumHistoricalCost

    ) {

        public Options {

            if (maximumRounds < 1

                    || maximumSearchNodes < 1

                    || initialPresentCost < 1

                    || presentCostIncrement < 1

                    || historicalCostIncrement < 1

                    || maximumHistoricalCost < 1) {

                throw new IllegalArgumentException(
                        "Invalid negotiated routing options"
                );
            }
        }

        public static Options createDefault() {

            return new Options(

                    6,

                    250000,

                    4,

                    8,

                    5,

                    500
            );
        }
    }

    public enum Ordering {

        FAILED_SINK_FIRST,

        CONGESTED_NET_FIRST,

        HIGH_FANOUT_FIRST,

        SHORT_NET_FIRST
    }

    private final Options options;

    public NegotiatedCongestionRouter() {

        this(Options.createDefault());
    }

    public NegotiatedCongestionRouter(Options options) {

        this.options = Objects.requireNonNull(options);
    }

    private static final Comparator<GridPoint> POINT_ORDER =

            Comparator.comparingInt(GridPoint::layer)

                    .thenComparingInt(GridPoint::x)

                    .thenComparingInt(GridPoint::y);

    // ==========================================
    // TEMPORARY MULTI-NET RESOURCE DEMAND
    // ==========================================

    private static final class Demand {

        private final Map<GridPoint, Set<BitRef>> owners =
                new HashMap<>();

        void add(BitRef bit, Set<GridPoint> points) {

            for (GridPoint point : points) {

                owners.computeIfAbsent(

                        point,

                        key -> new HashSet<>()

                ).add(bit);
            }
        }

        void remove(BitRef bit, Set<GridPoint> points) {

            for (GridPoint point : points) {

                Set<BitRef> bits = owners.get(point);

                if (bits == null) {
                    continue;
                }

                bits.remove(bit);

                if (bits.isEmpty()) {

                    owners.remove(point);
                }
            }
        }

        int count(GridPoint point) {

            Set<BitRef> bits = owners.get(point);

            return bits == null ? 0 : bits.size();
        }

        int foreign(GridPoint point, BitRef bit) {

            Set<BitRef> bits = owners.get(point);

            if (bits == null) {
                return 0;
            }

            return bits.size()

                    - (bits.contains(bit) ? 1 : 0);
        }

        int peakDemand() {

            int peak = 0;

            for (Set<BitRef> bits : owners.values()) {

                peak = Math.max(peak, bits.size());
            }

            return peak;
        }

        int overusedNodes() {

            int result = 0;

            for (Set<BitRef> bits : owners.values()) {

                if (bits.size() > 1) {

                    result++;
                }
            }

            return result;
        }

        long totalExcess() {

            long result = 0;

            for (Set<BitRef> bits : owners.values()) {

                result += Math.max(0, bits.size() - 1);
            }

            return result;
        }

        Map<GridPoint, Integer> counts() {

            Map<GridPoint, Integer> result =
                    new HashMap<>();

            for (var entry : owners.entrySet()) {

                result.put(

                        entry.getKey(),

                        entry.getValue().size()
                );
            }

            return Map.copyOf(result);
        }

        static Demand from(Layout layout) {

            Demand demand = new Demand();

            for (NetPlan plan : layout.getPlans().values()) {

                demand.add(

                        plan.net().getBit(),

                        plan.points()
                );
            }

            return demand;
        }
    }

    // ==========================================
    // HISTORICAL RESOURCE PENALTIES
    // ==========================================

    private static final class History {

        private final Map<GridPoint, Integer> costs =
                new HashMap<>();

        private final Map<GridPoint, Integer> observations =
                new HashMap<>();

        private final Map<GridPoint, Integer> peaks =
                new HashMap<>();

        History(Map<GridPoint, Integer> initial) {

            costs.putAll(initial);
        }

        int cost(GridPoint point) {

            return costs.getOrDefault(point, 0);
        }

        void update(Demand demand, Options options) {

            for (var entry : demand.counts().entrySet()) {

                GridPoint point = entry.getKey();

                int count = entry.getValue();

                peaks.merge(point, count, Math::max);

                if (count > 1) {

                    observations.merge(

                            point,

                            1,

                            Integer::sum
                    );

                    long increase =

                            (long) (count - 1)

                            * options.historicalCostIncrement();

                    int updated = (int) Math.min(

                            options.maximumHistoricalCost(),

                            cost(point) + increase
                    );

                    costs.put(point, updated);
                }
            }
        }
    }

    // ==========================================
    // ROUTE PLAN
    // ==========================================

    public static final class NetPlan {

        private final RoutingNet net;

        private final List<List<GridPoint>> paths;

        private final Set<GridPoint> points;

        private final Set<PinKey> connected;

        private final long wireLength;

        private final long vias;

        public NetPlan(

                RoutingNet net,

                List<List<GridPoint>> inputPaths) {

            this.net = Objects.requireNonNull(net);

            List<List<GridPoint>> copied =
                    new ArrayList<>();

            Set<GridPoint> allPoints =
                    new HashSet<>();

            Set<RoutingEdge> edges =
                    new HashSet<>();

            for (List<GridPoint> path : inputPaths) {

                copied.add(List.copyOf(path));

                allPoints.addAll(path);

                for (int i = 1; i < path.size(); i++) {

                    edges.add(

                            canonicalEdge(

                                    path.get(i - 1),

                                    path.get(i)
                            )
                    );
                }
            }

            this.paths = List.copyOf(copied);

            this.points = Set.copyOf(allPoints);

            Set<PinKey> sinks = new HashSet<>();

            if (net.isRoutable()) {

                GridPoint source = net.getPrimaryDriver()

                        .orElseThrow()

                        .getLocation();

                for (RoutingPin sink : net.getSinks()) {

                    if (allPoints.contains(sink.getLocation())

                            || source.equals(
                                    sink.getLocation())) {

                        sinks.add(sink.getKey());
                    }
                }
            }

            this.connected = Set.copyOf(sinks);

            this.wireLength = edges.stream()

                    .filter(edge -> !edge.isVia())

                    .count();

            this.vias = edges.stream()

                    .filter(RoutingEdge::isVia)

                    .count();
        }

        public RoutingNet net() {

            return net;
        }

        public List<List<GridPoint>> paths() {

            return paths;
        }

        public Set<GridPoint> points() {

            return points;
        }

        public Set<PinKey> connected() {

            return connected;
        }

        public int connectedCount() {

            return connected.size();
        }

        public int failedCount() {

            return net.isRoutable()

                    ? net.getSinks().size() - connected.size()

                    : 0;
        }

        public boolean complete() {

            return net.isRoutable() && failedCount() == 0;
        }

        public long wireLength() {

            return wireLength;
        }

        public long vias() {

            return vias;
        }
    }

    // ==========================================
    // IMMUTABLE COMPLETE LAYOUT
    // ==========================================

    public static final class Layout {

        private final PhysicalNetlist netlist;

        private final Map<BitRef, NetPlan> plans;

        private final RoutingMetrics metrics;

        private Layout(

                PhysicalNetlist netlist,

                Map<BitRef, NetPlan> plans) {

            this.netlist = Objects.requireNonNull(netlist);

            this.plans = Collections.unmodifiableMap(

                    new LinkedHashMap<>(plans)
            );

            int routable = 0;

            int complete = 0;

            int connected = 0;

            int failed = 0;

            long length = 0;

            long vias = 0;

            for (NetPlan plan : plans.values()) {

                if (plan.net().isRoutable()) {

                    routable++;

                    if (plan.complete()) {

                        complete++;
                    }

                    connected += plan.connectedCount();

                    failed += plan.failedCount();
                }

                length += plan.wireLength();

                vias += plan.vias();
            }

            this.metrics = new RoutingMetrics(

                    plans.size(),

                    routable,

                    complete,

                    connected,

                    failed,

                    length,

                    vias
            );
        }

        public static Layout from(RoutingState state) {

            Map<BitRef, NetPlan> plans =
                    new LinkedHashMap<>();

            for (NetRouteResult route : state.getResults()) {

                plans.put(

                        route.net().getBit(),

                        new NetPlan(

                                route.net(),

                                route.paths()
                        )
                );
            }

            return new Layout(

                    state.getNetlist(),

                    plans
            );
        }

        public static Layout empty(PhysicalNetlist netlist) {

            Map<BitRef, NetPlan> plans =
                    new LinkedHashMap<>();

            for (RoutingNet net : netlist.getNetIndex().values()) {

                plans.put(

                        net.getBit(),

                        new NetPlan(net, List.of())
                );
            }

            return new Layout(netlist, plans);
        }

        public PhysicalNetlist getNetlist() {

            return netlist;
        }

        public Map<BitRef, NetPlan> getPlans() {

            return plans;
        }

        public RoutingMetrics getMetrics() {

            return metrics;
        }

        public Set<PinKey> getConnectedPins() {

            Set<PinKey> result = new HashSet<>();

            for (NetPlan plan : plans.values()) {

                result.addAll(plan.connected());
            }

            return Set.copyOf(result);
        }

        public Set<BitRef> getCompleteNets() {

            Set<BitRef> result = new HashSet<>();

            for (NetPlan plan : plans.values()) {

                if (plan.complete()) {

                    result.add(plan.net().getBit());
                }
            }

            return Set.copyOf(result);
        }

        public RoutingGrid createGrid() {

            RoutingGrid grid =

                    RoutingGrid.fromPhysicalNetlist(netlist);

            for (NetPlan plan : plans.values()) {

                for (List<GridPoint> path : plan.paths()) {

                    if (!grid.reservePath(

                            plan.net().getBit(),

                            path)) {

                        throw new IllegalStateException(

                                "Legal layout replay failed: "

                                + plan.net().getName()
                        );
                    }
                }
            }

            return grid;
        }
    }

    // ==========================================
    // GEOMETRY UTILITIES
    // ==========================================

    private static RoutingEdge canonicalEdge(

            GridPoint a,

            GridPoint b) {

        return POINT_ORDER.compare(a, b) <= 0

                ? new RoutingEdge(a, b)

                : new RoutingEdge(b, a);
    }

    private static long distance(

            GridPoint a,

            GridPoint b) {

        return Math.abs((long) a.x() - b.x())

                + Math.abs((long) a.y() - b.y())

                + Math.abs((long) a.layer() - b.layer());
    }

    private static boolean legalStep(

            RoutingConfig config,

            GridPoint a,

            GridPoint b) {

        return config.canMove(

                a.x(),

                a.y(),

                a.layer(),

                b.x(),

                b.y(),

                b.layer()
        );
    }

    // ==========================================
    // INDEPENDENT CONNECTIVITY VALIDATION
    // ==========================================

    public record Validation(

            int shortCircuits,

            int integrityErrors,

            int openNets,

            int disconnectedSinks,

            List<String> errors

    ) {

        public Validation {

            errors = List.copyOf(errors);
        }

        public boolean isValid() {

            return shortCircuits == 0

                    && integrityErrors == 0

                    && errors.isEmpty();
        }

        public boolean isComplete() {

            return isValid()

                    && openNets == 0

                    && disconnectedSinks == 0;
        }
    }

    private static Set<GridPoint> reachable(

            Map<GridPoint, Set<GridPoint>> graph,

            GridPoint source) {

        Set<GridPoint> visited = new HashSet<>();

        ArrayDeque<GridPoint> queue = new ArrayDeque<>();

        visited.add(source);

        queue.add(source);

        while (!queue.isEmpty()) {

            GridPoint point = queue.removeFirst();

            for (GridPoint next : graph.getOrDefault(

                    point,

                    Set.of())) {

                if (visited.add(next)) {

                    queue.addLast(next);
                }
            }
        }

        return visited;
    }

    public static Validation validate(Layout layout) {

        List<String> errors = new ArrayList<>();

        int shorts = 0;

        int open = 0;

        int failed = 0;

        long measuredWire = 0;

        long measuredVias = 0;

        PhysicalNetlist netlist = layout.getNetlist();

        RoutingConfig config = netlist.getConfig();

        RoutingGrid staticGrid =

                RoutingGrid.fromPhysicalNetlist(netlist);

        RoutingGrid rebuiltGrid =

                RoutingGrid.fromPhysicalNetlist(netlist);

        Map<GridPoint, BitRef> owners =
                new HashMap<>();

        if (!layout.getPlans().keySet().equals(

                netlist.getNetIndex().keySet())) {

            errors.add("Electrical net inventory mismatch");
        }

        for (var entry : layout.getPlans().entrySet()) {

            BitRef bit = entry.getKey();

            NetPlan plan = entry.getValue();

            RoutingNet knownNet = netlist.getNetIndex().get(bit);

            if (knownNet == null

                    || !plan.net().getBit().equals(bit)) {

                errors.add("Unknown electrical net");

                continue;
            }

            Map<GridPoint, Set<GridPoint>> graph =

                    new HashMap<>();

            Set<RoutingEdge> edges = new HashSet<>();

            for (List<GridPoint> path : plan.paths()) {

                if (path.isEmpty()) {

                    errors.add("Empty routing path");

                    continue;
                }

                for (int i = 0; i < path.size(); i++) {

                    GridPoint point = path.get(i);

                    if (!config.isValidNode(

                            point.x(),

                            point.y(),

                            point.layer())) {

                        errors.add("Out-of-bounds point");

                        continue;
                    }

                    if (!staticGrid.canTraverse(point, bit)) {

                        errors.add("Static geometry violation");
                    }

                    var pin = staticGrid.getPin(point);

                    if (pin.isPresent()

                            && !pin.get().getBit().equals(bit)) {

                        shorts++;

                        errors.add("Foreign pin access");
                    }

                    BitRef previous = owners.putIfAbsent(

                            point,

                            bit
                    );

                    if (previous != null

                            && !previous.equals(bit)) {

                        shorts++;

                        errors.add("Cross-net wire overlap");
                    }

                    graph.computeIfAbsent(

                            point,

                            key -> new HashSet<>()
                    );

                    if (i > 0) {

                        GridPoint a = path.get(i - 1);

                        if (!legalStep(config, a, point)) {

                            errors.add("Illegal routing movement");

                            continue;
                        }

                        graph.computeIfAbsent(

                                a,

                                key -> new HashSet<>()

                        ).add(point);

                        graph.get(point).add(a);

                        edges.add(canonicalEdge(a, point));
                    }
                }

                try {

                    if (!rebuiltGrid.reservePath(bit, path)) {

                        errors.add("Path replay rejected");
                    }

                } catch (RuntimeException exception) {

                    errors.add(

                            "Path replay exception: "

                            + exception.getMessage()
                    );
                }
            }

            measuredWire += edges.stream()

                    .filter(edge -> !edge.isVia())

                    .count();

            measuredVias += edges.stream()

                    .filter(RoutingEdge::isVia)

                    .count();

            if (!knownNet.isRoutable()) {

                if (!plan.paths().isEmpty()) {

                    errors.add("Unsupported net owns wires");
                }

                continue;
            }

            GridPoint source = knownNet.getPrimaryDriver()

                    .orElseThrow()

                    .getLocation();

            Set<GridPoint> visited =

                    reachable(graph, source);

            Set<PinKey> connected = new HashSet<>();

            int netFailed = 0;

            for (RoutingPin sink : knownNet.getSinks()) {

                if (visited.contains(sink.getLocation())) {

                    connected.add(sink.getKey());

                } else {

                    netFailed++;
                }
            }

            if (!connected.equals(plan.connected())) {

                errors.add(

                        "Sink connectivity mismatch: "

                        + knownNet.getName()
                );
            }

            if (!visited.containsAll(graph.keySet())) {

                errors.add(

                        "Disconnected routing fragment: "

                        + knownNet.getName()
                );
            }

            if (netFailed > 0) {

                open++;

                failed += netFailed;
            }
        }

        if (!owners.equals(rebuiltGrid.getWireOwners())) {

            errors.add("Routing ownership mismatch");
        }

        errors.addAll(rebuiltGrid.validateGrid());

        RoutingMetrics metrics = layout.getMetrics();

        if (metrics.getOpenNetCount() != open

                || metrics.failedSinks() != failed

                || metrics.wireLength() != measuredWire

                || metrics.viaCount() != measuredVias) {

            errors.add("Physical accounting mismatch");
        }

        return new Validation(

                shorts,

                errors.size(),

                open,

                failed,

                errors
        );
    }

    // ==========================================
    // CONGESTION-AWARE A* SEARCH
    // ==========================================

    private record SearchNode(

            GridPoint point,

            long cost,

            long estimate,

            long sequence

    ) {
    }

    private static final class SearchStatistics {

        long searches;

        long expandedNodes;

        long foundPaths;

        long searchLimits;
    }

    private static long resourceCost(

            long movement,

            int historical,

            int present,

            int foreignOwners,

            boolean outsideGuide) {

        return Math.max(1L, movement)

                + historical

                + (long) present * foreignOwners

                + (outsideGuide ? 2 : 0);
    }

    private List<GridPoint> findPath(

            RoutingGrid staticGrid,

            BitRef bit,

            Set<GridPoint> sources,

            GridPoint target,

            Demand demand,

            History history,

            int presentCost,

            boolean hardCapacity,

            Set<GridPoint> guide,

            SearchStatistics statistics) {

        statistics.searches++;

        if (!staticGrid.canTraverse(target, bit)) {

            return List.of();
        }

        PriorityQueue<SearchNode> queue =

                new PriorityQueue<>(

                        Comparator.comparingLong(
                                SearchNode::estimate
                        )

                        .thenComparingLong(
                                SearchNode::cost
                        )

                        .thenComparingLong(
                                SearchNode::sequence
                        )
                );

        Map<GridPoint, Long> bestCost = new HashMap<>();

        Map<GridPoint, GridPoint> parents = new HashMap<>();

        List<GridPoint> orderedSources =
                new ArrayList<>(sources);

        orderedSources.sort(POINT_ORDER);

        long sequence = 0;

        for (GridPoint source : orderedSources) {

            if (!staticGrid.canTraverse(source, bit)) {
                continue;
            }

            if (hardCapacity && demand.foreign(source, bit) > 0) {
                continue;
            }

            bestCost.put(source, 0L);

            queue.add(

                    new SearchNode(

                            source,

                            0,

                            distance(source, target),

                            sequence++
                    )
            );
        }

        RoutingConfig config = staticGrid.getConfig();

        int expanded = 0;

        while (!queue.isEmpty()) {

            SearchNode current = queue.poll();

            GridPoint point = current.point();

            if (current.cost() != bestCost.getOrDefault(

                    point,

                    Long.MAX_VALUE)) {

                continue;
            }

            if (expanded >= options.maximumSearchNodes()) {

                statistics.searchLimits++;

                return List.of();
            }

            expanded++;

            statistics.expandedNodes++;

            if (point.equals(target)) {

                List<GridPoint> path = new ArrayList<>();

                GridPoint cursor = target;

                while (cursor != null) {

                    path.add(cursor);

                    cursor = parents.get(cursor);
                }

                Collections.reverse(path);

                statistics.foundPaths++;

                return List.copyOf(path);
            }

            for (GridPoint next

                    : staticGrid.getNeighbors(point)) {

                if (!legalStep(config, point, next)

                        || !staticGrid.canTraverse(next, bit)) {

                    continue;
                }

                int foreign = demand.foreign(next, bit);

                // Hard-capacity mode is used only for legal routing.

                if (hardCapacity && foreign > 0) {

                    continue;
                }

                long movement = config.calculateBaseMoveCost(

                        point.x(),

                        point.y(),

                        point.layer(),

                        next.x(),

                        next.y(),

                        next.layer()
                );

                long cost = current.cost() + resourceCost(

                        movement,

                        history.cost(next),

                        presentCost,

                        foreign,

                        !guide.isEmpty() && !guide.contains(next)
                );

                if (cost < bestCost.getOrDefault(

                        next,

                        Long.MAX_VALUE)) {

                    bestCost.put(next, cost);

                    parents.put(next, point);

                    queue.add(

                            new SearchNode(

                                    next,

                                    cost,

                                    cost + distance(next, target),

                                    sequence++
                            )
                    );
                }
            }
        }

        return List.of();
    }

    // ==========================================
    // MULTI-SINK TREE ROUTING
    // ==========================================

    private NetPlan routeNet(

            NetPlan startingPlan,

            RoutingGrid staticGrid,

            Demand demand,

            History history,

            int presentCost,

            boolean hardCapacity,

            Set<GridPoint> guide,

            boolean farthestFirst,

            SearchStatistics statistics) {

        RoutingNet net = startingPlan.net();

        if (!net.isRoutable()) {

            return startingPlan;
        }

        List<List<GridPoint>> paths =

                new ArrayList<>(startingPlan.paths());

        Set<GridPoint> tree =

                new LinkedHashSet<>(startingPlan.points());

        GridPoint driver = net.getPrimaryDriver()

                .orElseThrow()

                .getLocation();

        tree.add(driver);

        List<RoutingPin> sinks =

                new ArrayList<>(net.getSinks());

        Comparator<RoutingPin> sinkOrder =

                Comparator.comparingLong(

                        sink -> distance(

                                driver,

                                sink.getLocation()
                        )
                );

        if (farthestFirst) {

            sinkOrder = sinkOrder.reversed();
        }

        sinks.sort(

                sinkOrder.thenComparing(

                        sink -> sink.getKey().toString()
                )
        );

        for (RoutingPin sink : sinks) {

            GridPoint destination = sink.getLocation();

            if (tree.contains(destination)) {

                continue;
            }

            List<GridPoint> path = findPath(

                    staticGrid,

                    net.getBit(),

                    tree,

                    destination,

                    demand,

                    history,

                    presentCost,

                    hardCapacity,

                    guide,

                    statistics
            );

            if (!path.isEmpty()) {

                paths.add(path);

                tree.addAll(path);
            }
        }

        return new NetPlan(net, paths);
    }

    // ==========================================
    // DYNAMIC GLOBAL NET ORDERING
    // ==========================================

    private static Ordering orderingForRound(int round) {

        return switch ((round - 1) % 4) {

            case 0 -> Ordering.FAILED_SINK_FIRST;

            case 1 -> Ordering.CONGESTED_NET_FIRST;

            case 2 -> Ordering.HIGH_FANOUT_FIRST;

            default -> Ordering.SHORT_NET_FIRST;
        };
    }

    private static List<BitRef> rankNets(

            Layout reference,

            Demand demand,

            Map<BitRef, Double> historicalPriority,

            Ordering ordering) {

        List<BitRef> bits = new ArrayList<>();

        Map<BitRef, Double> scores = new HashMap<>();

        for (NetPlan plan : reference.getPlans().values()) {

            if (!plan.net().isRoutable()) {
                continue;
            }

            BitRef bit = plan.net().getBit();

            long conflictPressure = 0;

            for (GridPoint point : plan.points()) {

                conflictPressure += demand.foreign(point, bit);
            }

            double history = Math.log1p(

                    Math.max(

                            0,

                            historicalPriority.getOrDefault(
                                    bit,
                                    0.0
                            )
                    )
            );

            double score = switch (ordering) {

                case FAILED_SINK_FIRST ->

                        plan.failedCount() * 20.0

                        + plan.net().getFanOut() * 2.0

                        + history;

                case CONGESTED_NET_FIRST ->

                        conflictPressure * 10.0

                        + plan.failedCount() * 4.0

                        + history;

                case HIGH_FANOUT_FIRST ->

                        plan.net().getFanOut() * 20.0

                        + history;

                case SHORT_NET_FIRST ->

                        -plan.net().calculateHPWL()

                        + history * 0.01;
            };

            bits.add(bit);

            scores.put(bit, score);
        }

        bits.sort(

                Comparator.comparingDouble(

                        (BitRef bit) -> scores.get(bit)

                ).reversed()

                .thenComparing(BitRef::toString)
        );

        return bits;
    }

    // ==========================================
    // SOFT-CAPACITY NEGOTIATED ROUTING
    // ==========================================

    private Layout negotiate(

            Layout previous,

            RoutingGrid staticGrid,

            History history,

            int presentCost,

            Ordering ordering,

            Map<BitRef, Double> historicalPriority,

            int round,

            SearchStatistics statistics) {

        Demand demand = Demand.from(previous);

        Map<BitRef, NetPlan> plans =

                new LinkedHashMap<>(previous.getPlans());

        List<BitRef> order = rankNets(

                previous,

                demand,

                historicalPriority,

                ordering
        );

        for (BitRef bit : order) {

            NetPlan old = plans.get(bit);

            // Remove the current net's previous demand.

            demand.remove(bit, old.points());

            NetPlan routed = routeNet(

                    new NetPlan(old.net(), List.of()),

                    staticGrid,

                    demand,

                    history,

                    presentCost,

                    false,

                    Set.of(),

                    round % 2 == 0,

                    statistics
            );

            plans.put(bit, routed);

            // Temporary resource sharing is intentionally allowed.

            demand.add(bit, routed.points());
        }

        return new Layout(previous.getNetlist(), plans);
    }

    // ==========================================
    // LEGALIZATION ENGINE
    // ==========================================

    private Layout legalize(

            Layout starting,

            Layout guideLayout,

            RoutingGrid staticGrid,

            History history,

            Ordering ordering,

            Map<BitRef, Double> historicalPriority,

            int round,

            SearchStatistics statistics) {

        Demand demand = Demand.from(starting);

        Map<BitRef, NetPlan> plans =

                new LinkedHashMap<>(starting.getPlans());

        List<BitRef> order = rankNets(

                guideLayout,

                Demand.from(guideLayout),

                historicalPriority,

                ordering
        );

        for (BitRef bit : order) {

            NetPlan previous = plans.get(bit);

            if (previous.complete()) {

                continue;
            }

            demand.remove(bit, previous.points());

            Set<GridPoint> guide =

                    guideLayout.getPlans()

                            .get(bit)

                            .points();

            NetPlan result = routeNet(

                    previous,

                    staticGrid,

                    demand,

                    history,

                    0,

                    true,

                    guide,

                    round % 2 != 0,

                    statistics
            );

            plans.put(bit, result);

            demand.add(bit, result.points());
        }

        return new Layout(starting.getNetlist(), plans);
    }

    // ==========================================
    // QUALITY COMPARISON
    // ==========================================

    private static int lostPins(

            Layout seed,

            Layout candidate) {

        Set<PinKey> original = seed.getConnectedPins();

        Set<PinKey> actual = candidate.getConnectedPins();

        int lost = 0;

        for (PinKey pin : original) {

            if (!actual.contains(pin)) {

                lost++;
            }
        }

        return lost;
    }

    private static boolean eligible(

            Layout candidate,

            Layout seed,

            Validation validation) {

        return validation.isValid()

                && candidate.getMetrics().connectedSinks()

                    >= seed.getMetrics().connectedSinks()

                && candidate.getMetrics().fullyRoutedNets()

                    >= seed.getMetrics().fullyRoutedNets();
    }

    private static int compare(

            Layout a,

            Layout b,

            Layout seed) {

        RoutingMetrics first = a.getMetrics();

        RoutingMetrics second = b.getMetrics();

        int result = Integer.compare(

                first.connectedSinks(),

                second.connectedSinks()
        );

        if (result != 0) {
            return result;
        }

        result = Integer.compare(

                first.fullyRoutedNets(),

                second.fullyRoutedNets()
        );

        if (result != 0) {
            return result;
        }

        result = Integer.compare(

                lostPins(seed, b),

                lostPins(seed, a)
        );

        if (result != 0) {
            return result;
        }

        result = Long.compare(

                second.wireLength(),

                first.wireLength()
        );

        if (result != 0) {
            return result;
        }

        return Long.compare(

                second.viaCount(),

                first.viaCount()
        );
    }

    // ==========================================
    // CONVERGENCE AND RESULT MODELS
    // ==========================================

    public record RoundResult(

            int round,

            Ordering ordering,

            int presentCost,

            int softConnected,

            int overusedNodes,

            long excessDemand,

            int peakDemand,

            int globalConnected,

            int protectedConnected,

            boolean globalValid,

            boolean protectedValid,

            int bestConnected,

            int bestCompleteNets,

            int lostOriginalSinkIdentities,

            long searches,

            long expandedNodes,

            long searchLimits,

            double elapsedMilliseconds

    ) {
    }

    public record Result(

            Layout initial,

            Layout best,

            Layout protectedBest,

            String selectedStrategy,

            List<RoundResult> rounds,

            Validation validation,

            Map<GridPoint, Integer> historicalCosts,

            Map<GridPoint, Integer> overuseObservations,

            Map<GridPoint, Integer> peakResourceDemand,

            Map<GridPoint, Integer> finalSoftDemand,

            double elapsedMilliseconds

    ) {

        public Result {

            rounds = List.copyOf(rounds);

            historicalCosts = Map.copyOf(historicalCosts);

            overuseObservations = Map.copyOf(overuseObservations);

            peakResourceDemand = Map.copyOf(peakResourceDemand);

            finalSoftDemand = Map.copyOf(finalSoftDemand);
        }

        public int recoveredSinks() {

            return best.getMetrics().connectedSinks()

                    - initial.getMetrics().connectedSinks();
        }

        public double connectivityGain() {

            return best.getMetrics().getConnectivityPercentage()

                    - initial.getMetrics().getConnectivityPercentage();
        }
    }

    // ==========================================
    // MAIN NEGOTIATED OPTIMIZATION
    // ==========================================

    public Result optimize(

            Layout seed,

            Map<GridPoint, Integer> initialHistory,

            Map<BitRef, Double> historicalPriority) {

        long start = System.nanoTime();

        if (!validate(seed).isValid()) {

            throw new IllegalArgumentException(
                    "Initial legal layout is invalid"
            );
        }

        Map<GridPoint, Integer> sanitizedHistory =

                new HashMap<>();

        for (var entry : initialHistory.entrySet()) {

            sanitizedHistory.put(

                    entry.getKey(),

                    Math.max(

                            0,

                            Math.min(

                                    options.maximumHistoricalCost(),

                                    entry.getValue()
                            )
                    )
            );
        }

        History history = new History(sanitizedHistory);

        Layout soft = seed;

        Layout best = seed;

        Layout protectedBest = seed;

        String selected = "PREVIOUS_VALIDATED_STATE";

        List<RoundResult> rounds = new ArrayList<>();

        SearchStatistics statistics = new SearchStatistics();

        RoutingGrid staticGrid =

                RoutingGrid.fromPhysicalNetlist(
                        seed.getNetlist()
                );

        for (int round = 1;

                round <= options.maximumRounds();

                round++) {

            long roundStart = System.nanoTime();

            long previousSearches = statistics.searches;

            long previousExpanded = statistics.expandedNodes;

            long previousLimits = statistics.searchLimits;

            Ordering ordering = orderingForRound(round);

            int presentCost =

                    options.initialPresentCost()

                    + (round - 1)
                        * options.presentCostIncrement();

            System.out.println();

            System.out.println(

                    "NEGOTIATION ROUND " + round

                    + " | " + ordering

                    + " | Present cost: " + presentCost
            );

            // Phase A: temporary congestion negotiation.

            soft = negotiate(

                    soft,

                    staticGrid,

                    history,

                    presentCost,

                    ordering,

                    historicalPriority,

                    round,

                    statistics
            );

            Demand demand = Demand.from(soft);

            // Phase B: history accumulation.

            history.update(demand, options);

            // Phase C: global legal reconstruction.

            Layout global = legalize(

                    Layout.empty(seed.getNetlist()),

                    soft,

                    staticGrid,

                    history,

                    ordering,

                    historicalPriority,

                    round,

                    statistics
            );

            Validation globalValidation = validate(global);

            // Phase D: extension preserving original identities.

            Layout protectedCandidate = legalize(

                    protectedBest,

                    soft,

                    staticGrid,

                    history,

                    ordering,

                    historicalPriority,

                    round,

                    statistics
            );

            Validation protectedValidation =

                    validate(protectedCandidate);

            if (eligible(

                    protectedCandidate,

                    seed,

                    protectedValidation)

                    && protectedCandidate.getConnectedPins()

                            .containsAll(seed.getConnectedPins())

                    && protectedCandidate.getCompleteNets()

                            .containsAll(seed.getCompleteNets())

                    && compare(

                            protectedCandidate,

                            protectedBest,

                            seed) > 0) {

                protectedBest = protectedCandidate;
            }

            // Only legal layouts can become the selected best.

            if (eligible(global, seed, globalValidation)

                    && compare(global, best, seed) > 0) {

                best = global;

                selected = "GLOBAL_LEGALIZATION_ROUND_" + round;
            }

            if (compare(protectedBest, best, seed) > 0) {

                best = protectedBest;

                selected = "PROTECTED_RECOVERY_ROUND_" + round;
            }

            rounds.add(

                    new RoundResult(

                            round,

                            ordering,

                            presentCost,

                            soft.getMetrics().connectedSinks(),

                            demand.overusedNodes(),

                            demand.totalExcess(),

                            demand.peakDemand(),

                            global.getMetrics().connectedSinks(),

                            protectedCandidate.getMetrics()
                                    .connectedSinks(),

                            globalValidation.isValid(),

                            protectedValidation.isValid(),

                            best.getMetrics().connectedSinks(),

                            best.getMetrics().fullyRoutedNets(),

                            lostPins(seed, best),

                            statistics.searches - previousSearches,

                            statistics.expandedNodes - previousExpanded,

                            statistics.searchLimits - previousLimits,

                            elapsed(roundStart)
                    )
            );

            System.out.println(

                    "Soft connected sinks: "

                    + soft.getMetrics().connectedSinks()
            );

            System.out.println(

                    "Temporary overused nodes: "

                    + demand.overusedNodes()
            );

            System.out.println(

                    "Total excess demand: "

                    + demand.totalExcess()
            );

            System.out.println(

                    "Global legal connected sinks: "

                    + global.getMetrics().connectedSinks()

                    + " | Valid: "

                    + globalValidation.isValid()
            );

            System.out.println(

                    "Protected connected sinks: "

                    + protectedBest.getMetrics().connectedSinks()
            );

            System.out.println(

                    "Best legal connectivity: "

                    + format(

                            best.getMetrics()
                                    .getConnectivityPercentage()

                    ) + "%"
            );

            if (best.getMetrics().failedSinks() == 0) {

                break;
            }
        }

        Validation finalValidation = validate(best);

        if (!finalValidation.isValid()) {

            throw new IllegalStateException(

                    "Selected best state failed validation"
            );
        }

        return new Result(

                seed,

                best,

                protectedBest,

                selected,

                rounds,

                finalValidation,

                history.costs,

                history.observations,

                history.peaks,

                Demand.from(soft).counts(),

                elapsed(start)
        );
    }

    // ==========================================
    // REPORT HELPERS
    // ==========================================

    private static double elapsed(long start) {

        return (System.nanoTime() - start) / 1_000_000.0;
    }

    private static String format(double value) {

        return String.format(Locale.US, "%.4f", value);
    }

    private static String csv(Object... values) {

        StringBuilder line = new StringBuilder();

        for (int i = 0; i < values.length; i++) {

            if (i > 0) {

                line.append(',');
            }

            Object value = values[i];

            if (value instanceof Number

                    || value instanceof Boolean) {

                line.append(value);

            } else {

                line.append('"')

                        .append(

                                String.valueOf(value)

                                        .replace("\"", "\"\"")

                        )

                        .append('"');
            }
        }

        return line.append('\n').toString();
    }

    private static String summary(Result result) {

        RoutingMetrics before = result.initial().getMetrics();

        RoutingMetrics after = result.best().getMetrics();

        RoutingMetrics protectedMetrics =

                result.protectedBest().getMetrics();

        return """

                ==========================================

                SILICONROUTE V14 - NEGOTIATED ROUTING REPORT

                ==========================================
                """

                + "\nModule: "

                + result.best().getNetlist().getModuleName()

                + "\nMetal layers: "

                + result.best().getNetlist()

                        .getConfig().getLayerCount()

                + "\nElectrical nets: " + after.totalNets()

                + "\nTotal sinks: " + after.getTotalSinks()

                + "\nInitial connected sinks: "

                + before.connectedSinks()

                + "\nFinal connected sinks: "

                + after.connectedSinks()

                + "\nRecovered sinks: "

                + result.recoveredSinks()

                + "\nInitial connectivity: "

                + format(before.getConnectivityPercentage())

                + "%"

                + "\nFinal connectivity: "

                + format(after.getConnectivityPercentage())

                + "%"

                + "\nConnectivity gain: "

                + format(result.connectivityGain())

                + " percentage points"

                + "\nInitial complete nets: "

                + before.fullyRoutedNets()

                + "\nFinal complete nets: "

                + after.fullyRoutedNets()

                + "\nRemaining open nets: "

                + after.getOpenNetCount()

                + "\nRemaining disconnected sinks: "

                + after.failedSinks()

                + "\nInitial wire length: "

                + before.wireLength()

                + "\nFinal wire length: "

                + after.wireLength()

                + "\nInitial vias: "

                + before.viaCount()

                + "\nFinal vias: "

                + after.viaCount()

                + "\nProtected candidate connectivity: "

                + format(

                        protectedMetrics.getConnectivityPercentage()

                ) + "%"

                + "\nOriginal sink identities changed in global result: "

                + lostPins(result.initial(), result.best())

                + "\nProtected candidate original sinks lost: "

                + lostPins(

                        result.initial(),

                        result.protectedBest()
                )

                + "\nSelected strategy: "

                + result.selectedStrategy()

                + "\nNegotiation rounds: "

                + result.rounds().size()

                + "\nHistorical resource records: "

                + result.historicalCosts().size()

                + "\nShort circuits: "

                + result.validation().shortCircuits()

                + "\nIntegrity errors: "

                + result.validation().integrityErrors()

                + "\nIndependent validation: "

                + (result.validation().isValid()

                        ? "PASSED"

                        : "FAILED")

                + "\nRouting completion: "

                + (result.validation().isComplete()

                        ? "COMPLETE"

                        : "INCOMPLETE")

                + "\nElapsed milliseconds: "

                + format(result.elapsedMilliseconds())

                + "\nManufacturing sign-off: NOT PERFORMED\n";
    }

    // ==========================================
    // REPORT EXPORTS
    // ==========================================

    private static Path write(

            String name,

            String content) throws IOException {

        Path file = REPORT_DIRECTORY.resolve(name);

        Files.writeString(file, content);

        return file;
    }

    private static String routesCSV(Layout layout) {

        StringBuilder result = new StringBuilder(

                "Electrical_Net,Net_Name,Path_Index,"

                + "Point_Index,X,Y,Layer\n"
        );

        for (NetPlan plan : layout.getPlans().values()) {

            int pathIndex = 0;

            for (List<GridPoint> path : plan.paths()) {

                int pointIndex = 0;

                for (GridPoint point : path) {

                    result.append(csv(

                            plan.net().getBit(),

                            plan.net().getName(),

                            pathIndex,

                            pointIndex++,

                            point.x(),

                            point.y(),

                            point.layer()
                    ));
                }

                pathIndex++;
            }
        }

        return result.toString();
    }

    public static List<Path> exportReports(Result result)

            throws IOException {

        Files.createDirectories(REPORT_DIRECTORY);

        List<Path> files = new ArrayList<>();

        // REPORT 1: MAIN SUMMARY

        files.add(write(

                "alu_negotiated_summary.txt",

                summary(result)
        ));

        // REPORT 2: ROUND CONVERGENCE

        StringBuilder convergence = new StringBuilder(

                "Round,Ordering,Present_Cost,"

                + "Soft_Connected,Overused_Nodes,Excess_Demand,"

                + "Peak_Demand,Global_Legal_Connected,"

                + "Protected_Connected,Global_Valid,"

                + "Protected_Valid,Best_Connected,"

                + "Best_Complete_Nets,Lost_Original_Sinks,"

                + "Searches,Expanded_Nodes,Search_Limits,"

                + "Elapsed_ms\n"
        );

        for (RoundResult round : result.rounds()) {

            convergence.append(csv(

                    round.round(),

                    round.ordering(),

                    round.presentCost(),

                    round.softConnected(),

                    round.overusedNodes(),

                    round.excessDemand(),

                    round.peakDemand(),

                    round.globalConnected(),

                    round.protectedConnected(),

                    round.globalValid(),

                    round.protectedValid(),

                    round.bestConnected(),

                    round.bestCompleteNets(),

                    round.lostOriginalSinkIdentities(),

                    round.searches(),

                    round.expandedNodes(),

                    round.searchLimits(),

                    round.elapsedMilliseconds()
            ));
        }

        files.add(write(

                "alu_negotiated_convergence.csv",

                convergence.toString()
        ));

        // REPORT 3: HISTORICAL RESOURCE COSTS

        StringBuilder history = new StringBuilder(

                "X,Y,Layer,Historical_Cost,"

                + "Overuse_Observations,Peak_Demand,"

                + "Final_Temporary_Demand\n"
        );

        Set<GridPoint> historyPoints = new HashSet<>();

        historyPoints.addAll(result.historicalCosts().keySet());

        historyPoints.addAll(result.peakResourceDemand().keySet());

        List<GridPoint> sortedPoints =

                new ArrayList<>(historyPoints);

        sortedPoints.sort(POINT_ORDER);

        for (GridPoint point : sortedPoints) {

            history.append(csv(

                    point.x(),

                    point.y(),

                    point.layer(),

                    result.historicalCosts()
                            .getOrDefault(point, 0),

                    result.overuseObservations()
                            .getOrDefault(point, 0),

                    result.peakResourceDemand()
                            .getOrDefault(point, 0),

                    result.finalSoftDemand()
                            .getOrDefault(point, 0)
            ));
        }

        files.add(write(

                "alu_negotiated_resource_history.csv",

                history.toString()
        ));

        // REPORT 4: NET COMPARISON

        StringBuilder comparison = new StringBuilder(

                "Electrical_Net,Net_Name,Initial_Connected,"

                + "Global_Final_Connected,Protected_Connected,"

                + "Recovered_Sinks,Initial_Failed,Final_Failed,"

                + "Initial_Wire_Length,Final_Wire_Length,"

                + "Initial_Vias,Final_Vias\n"
        );

        for (var entry : result.initial().getPlans().entrySet()) {

            BitRef bit = entry.getKey();

            NetPlan before = entry.getValue();

            NetPlan after = result.best().getPlans().get(bit);

            NetPlan protectedPlan =

                    result.protectedBest().getPlans().get(bit);

            comparison.append(csv(

                    bit,

                    before.net().getName(),

                    before.connectedCount(),

                    after.connectedCount(),

                    protectedPlan.connectedCount(),

                    after.connectedCount() - before.connectedCount(),

                    before.failedCount(),

                    after.failedCount(),

                    before.wireLength(),

                    after.wireLength(),

                    before.vias(),

                    after.vias()
            ));
        }

        files.add(write(

                "alu_negotiated_net_comparison.csv",

                comparison.toString()
        ));

        // REPORT 5: SELECTED FINAL LEGAL ROUTES

        files.add(write(

                "alu_negotiated_final_routes.csv",

                routesCSV(result.best())
        ));

        // REPORT 6: PROTECTED LEGAL ROUTES

        files.add(write(

                "alu_negotiated_protected_routes.csv",

                routesCSV(result.protectedBest())
        ));

        // REPORT 7: REMAINING FAILED SINKS

        StringBuilder failed = new StringBuilder(

                "Electrical_Net,Net_Name,Sink_Identity,X,Y,Layer\n"
        );

        for (NetPlan plan : result.best().getPlans().values()) {

            if (!plan.net().isRoutable()) {

                continue;
            }

            for (RoutingPin sink : plan.net().getSinks()) {

                if (!plan.connected().contains(sink.getKey())) {

                    GridPoint point = sink.getLocation();

                    failed.append(csv(

                            plan.net().getBit(),

                            plan.net().getName(),

                            sink.getKey(),

                            point.x(),

                            point.y(),

                            point.layer()
                    ));
                }
            }
        }

        files.add(write(

                "alu_negotiated_failed_sinks.csv",

                failed.toString()
        ));

        // REPORT 8: LAYER-WISE CONGESTION

        StringBuilder layers = new StringBuilder(

                "Metal_Layer,Temporary_Occupied_Nodes,"

                + "Temporary_Overused_Nodes,Excess_Demand,"

                + "Historical_Records,Final_Legal_Nodes\n"
        );

        Map<GridPoint, BitRef> legalOwners =

                result.best().createGrid().getWireOwners();

        for (int layer = 0;

                layer < result.best().getNetlist()

                        .getConfig().getLayerCount();

                layer++) {

            int temporaryOccupied = 0;

            int temporaryOverused = 0;

            long excess = 0;

            int historicalRecords = 0;

            int legalNodes = 0;

            for (var entry : result.finalSoftDemand().entrySet()) {

                if (entry.getKey().layer() == layer) {

                    temporaryOccupied++;

                    if (entry.getValue() > 1) {

                        temporaryOverused++;

                        excess += entry.getValue() - 1;
                    }
                }
            }

            for (GridPoint point

                    : result.historicalCosts().keySet()) {

                if (point.layer() == layer) {

                    historicalRecords++;
                }
            }

            for (GridPoint point : legalOwners.keySet()) {

                if (point.layer() == layer) {

                    legalNodes++;
                }
            }

            layers.append(csv(

                    "M" + (layer + 1),

                    temporaryOccupied,

                    temporaryOverused,

                    excess,

                    historicalRecords,

                    legalNodes
            ));
        }

        files.add(write(

                "alu_negotiated_layer_analysis.csv",

                layers.toString()
        ));

        return List.copyOf(files);
    }

    // ==========================================
    // TEST UTILITIES
    // ==========================================

    private static void check(

            String name,

            boolean condition) {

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

    private static void configurationTests() {

        check(

                "Default round limit",

                Options.createDefault().maximumRounds() == 6
        );

        boolean rejected = false;

        try {

            new Options(0, 250000, 4, 8, 5, 500);

        } catch (IllegalArgumentException exception) {

            rejected = true;
        }

        check("Invalid configuration rejected", rejected);

        check(

                "Failed-sink-first ordering",

                orderingForRound(1)

                        == Ordering.FAILED_SINK_FIRST
        );

        check(

                "Congestion-first ordering",

                orderingForRound(2)

                        == Ordering.CONGESTED_NET_FIRST
        );

        check(

                "High-fanout-first ordering",

                orderingForRound(3)

                        == Ordering.HIGH_FANOUT_FIRST
        );

        check(

                "Short-net-first ordering",

                orderingForRound(4)

                        == Ordering.SHORT_NET_FIRST
        );

        check(

                "Dynamic resource cost increases with occupancy",

                resourceCost(1, 0, 10, 2, false)

                    > resourceCost(1, 0, 10, 0, false)
        );

        check(

                "Historical congestion increases search cost",

                resourceCost(1, 20, 4, 0, false)

                    > resourceCost(1, 0, 4, 0, false)
        );

        check(

                "Increasing present cost discourages sharing",

                resourceCost(1, 0, 20, 1, false)

                    > resourceCost(1, 0, 4, 1, false)
        );
    }

    private static void resourceTests(Layout seed) {

        List<BitRef> bits =

                new ArrayList<>(seed.getPlans().keySet());

        BitRef a = bits.get(0);

        BitRef b = bits.get(1);

        GridPoint point = new GridPoint(1, 1, 0);

        Set<GridPoint> points = Set.of(point);

        Demand demand = new Demand();

        demand.add(a, points);

        demand.add(a, points);

        check(

                "Same-net demand counted only once",

                demand.count(point) == 1
        );

        demand.add(b, points);

        check(

                "Temporary cross-net overuse detected",

                demand.count(point) == 2

                        && demand.overusedNodes() == 1
        );

        check(

                "Excess resource demand accounting",

                demand.totalExcess() == 1
        );

        check(

                "Own-net occupancy excluded",

                demand.foreign(point, a) == 1
        );

        History history = new History(Map.of());

        history.update(demand, Options.createDefault());

        int first = history.cost(point);

        history.update(demand, Options.createDefault());

        check(

                "Recurring congestion penalty increases",

                history.cost(point) > first
        );

        check(

                "Recurring resource observations recorded",

                history.observations.get(point) == 2
        );

        demand.remove(b, points);

        check(

                "Removing blocker resolves temporary overuse",

                demand.overusedNodes() == 0
        );

        demand.remove(a, points);

        check(

                "Unused resource released completely",

                demand.count(point) == 0
        );
    }

    private static void faultInjectionTest(Layout seed) {

        NetPlan source = seed.getPlans().values().stream()

                .filter(plan -> !plan.points().isEmpty())

                .findFirst()

                .orElseThrow();

        NetPlan victim = seed.getPlans().values().stream()

                .filter(plan ->

                        plan.net().isRoutable()

                        && !plan.net().getBit().equals(

                                source.net().getBit()
                        )
                )

                .findFirst()

                .orElseThrow();

        GridPoint occupied = source.points().iterator().next();

        List<List<GridPoint>> damagedPaths =

                new ArrayList<>(victim.paths());

        damagedPaths.add(List.of(occupied));

        Map<BitRef, NetPlan> damaged =

                new LinkedHashMap<>(seed.getPlans());

        damaged.put(

                victim.net().getBit(),

                new NetPlan(victim.net(), damagedPaths)
        );

        Validation validation = validate(

                new Layout(seed.getNetlist(), damaged)
        );

        check(

                "Independent validator detects cross-net short",

                !validation.isValid()

                        && validation.shortCircuits() > 0
        );

        check(

                "Fault injection does not damage initial layout",

                validate(seed).isValid()
        );
    }

    // ==========================================
    // SMALL REAL DESIGN INTEGRATION
    // ==========================================

    private static void smallDesignTest() throws IOException {

        YosysDesign design = new YosysNetlistImporter()

                .importNetlist(

                        EDA_DIRECTORY.resolve("simple_and.json")
                );

        DesignRoutingResult routing =

                new MultiLayerRouter().route(design);

        Layout seed = Layout.from(RoutingState.from(routing));

        NegotiatedCongestionRouter router =

                new NegotiatedCongestionRouter(

                        new Options(1, 250000, 4, 8, 5, 500)
                );

        Result result = router.optimize(

                seed,

                Map.of(),

                Map.of()
        );

        check(

                "Simple AND netlist preserved",

                result.best().getMetrics().totalNets() == 3
        );

        check(

                "Small-design routing integrity",

                result.validation().isValid()
        );

        check(

                "Small-design connectivity preserved",

                result.best().getMetrics().connectedSinks()

                        >= seed.getMetrics().connectedSinks()
        );
    }

    // ==========================================
    // MAIN PROGRAM
    // ==========================================

    public static void main(String[] args)

            throws IOException {

        passedTests = 0;

        long totalStart = System.nanoTime();

        System.out.println(

                "=========================================="
        );

        System.out.println(

                "SILICONROUTE V14 - NEGOTIATED CONGESTION ROUTER"
        );

        System.out.println("DAY 15 - STEP 6");

        System.out.println(

                "=========================================="
        );

        // ======================================
        // PHASE 1: CONFIGURATION TESTS
        // ======================================

        System.out.println(

                "\nPHASE 1: CONFIGURATION TESTS"
        );

        configurationTests();

        // ======================================
        // PHASE 2: SMALL HARDWARE TEST
        // ======================================

        System.out.println(

                "\nPHASE 2: SIMPLE AND INTEGRATION"
        );

        smallDesignTest();

        // ======================================
        // PHASE 3: ACTUAL ALU PREPARATION
        // ======================================

        System.out.println(

                "\nPHASE 3: REAL ALU REFERENCE PREPARATION"
        );

        YosysDesign alu = new YosysNetlistImporter()

                .importNetlist(

                        EDA_DIRECTORY.resolve("alu_4bit.json")
                );

        DesignRoutingResult baseline =

                new MultiLayerRouter().route(alu);

        RoutingConfig config = baseline.getNetlist()

                .getConfig()

                .withLayerCount(4)

                .withSearchLimits(250000, 4);

        PhysicalNetlist netlist =

                PhysicalNetlistBuilder.build(alu, config);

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

        check(

                "119 ALU gates preserved",

                netlist.getGateCount() == 119
        );

        check(

                "130 electrical nets preserved",

                netlist.getNetCount() == 130
        );

        check(

                "375 physical pins preserved",

                netlist.getPinCount() == 375
        );

        check(

                "Four metal layers preserved",

                config.getLayerCount() == 4
        );

        check(

                "Original four-layer reference reproduced",

                fourLayers.getConnectedSinkCount() == 98

                        && fourLayers.getRoutedNetCount() == 36
        );

        Map<GridPoint, BitRef> originalOwners = Map.copyOf(

                fourLayers.getGrid().getWireOwners()
        );

        // ======================================
        // PHASE 4: RECOVER THE 40.4082% REFERENCE
        // ======================================

        System.out.println(

                "\nPHASE 4: VERIFIED RECOVERY REFERENCE"
        );

        ConflictReport conflicts =

                RoutingConflictAnalyzer.analyze(fourLayers);

        CongestionHistory congestionHistory =

                new CongestionHistory(

                        fourLayers.getModuleName(),

                        config
                );

        congestionHistory.recordRouting(

                "FOUR_LAYER_RECOVERY",

                fourLayers,

                conflicts
        );

        PriorityResult priorities =

                new NetPriorityOptimizer()

                        .optimize(

                                fourLayers,

                                conflicts,

                                congestionHistory
                        );

        check(

                "Existing priority engine valid",

                priorities.isValid()
        );

        RecoveryResult recovery =

                new RipUpRerouteEngine()

                        .optimize(fourLayers, priorities);

        RoutingState recoveredState = recovery.getFinalState();

        check(

                "Existing recovery engine integrity valid",

                RipUpRerouteEngine.validateState(

                        recoveredState

                ).isIntegrityValid()
        );

        Layout seed = Layout.from(recoveredState);

        RoutingMetrics initial = seed.getMetrics();

        check(

                "Step 5 measured connectivity reference reproduced",

                initial.connectedSinks() == 99

                        && initial.getTotalSinks() == 245
        );

        check(

                "Step 5 complete-net reference reproduced",

                initial.fullyRoutedNets() == 36
        );

        check(

                "Step 5 wire length and via reference reproduced",

                initial.wireLength() == 2549

                        && initial.viaCount() == 202
        );

        check(

                "Initial legal layout independently validated",

                validate(seed).isValid()
        );

        Map<GridPoint, BitRef> recoveredOwners =

                recoveredState.getWireOwners();

        check(

                "Recovered layout replay exact",

                seed.createGrid().getWireOwners()

                        .equals(recoveredOwners)
        );

        System.out.println(

                "INITIAL CONNECTIVITY: "

                + format(initial.getConnectivityPercentage())

                + "%"
        );

        // ======================================
        // PHASE 5: RESOURCE AND VALIDATION TESTS
        // ======================================

        System.out.println(

                "\nPHASE 5: NEGOTIATED RESOURCE TESTS"
        );

        resourceTests(seed);

        faultInjectionTest(seed);

        // Import actual historical congestion observations.

        Map<GridPoint, Integer> historicalCosts =

                new HashMap<>();

        for (var node : congestionHistory.getNodeHistory()) {

            historicalCosts.put(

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

        Map<BitRef, Double> historicalPriority =

                new HashMap<>();

        for (var priority : priorities.getPriorities()) {

            historicalPriority.put(

                    priority.bit(),

                    priority.priorityScore()
            );
        }

        check(

                "Actual historical congestion data imported",

                !historicalCosts.isEmpty()
        );

        check(

                "Actual net priority data imported",

                !historicalPriority.isEmpty()
        );

        // ======================================
        // PHASE 6: ACTUAL NEGOTIATED ROUTING
        // ======================================

        System.out.println(

                "\nPHASE 6: NEGOTIATED CONGESTION OPTIMIZATION"
        );

        Result result =

                new NegotiatedCongestionRouter()

                        .optimize(

                                seed,

                                historicalCosts,

                                historicalPriority
                        );

        // ======================================
        // PHASE 7: INDEPENDENT INTEGRATION TESTS
        // ======================================

        System.out.println(

                "\nPHASE 7: FINAL HARDWARE INTEGRATION"
        );

        RoutingMetrics after = result.best().getMetrics();

        check(

                "Negotiation rounds executed",

                !result.rounds().isEmpty()

                        && result.rounds().size() <= 6
        );

        check(

                "Real congestion-aware searches executed",

                result.rounds().stream()

                        .mapToLong(RoundResult::searches)

                        .sum() > 0
        );

        check(

                "All 130 electrical nets retained",

                after.totalNets() == 130
        );

        check(

                "All 245 sink endpoints accounted for",

                after.getTotalSinks() == 245
        );

        check(

                "Final connectivity not below 40.4082 percent",

                after.connectedSinks() >= 99
        );

        check(

                "Fully routed net count not below reference",

                after.fullyRoutedNets() >= 36
        );

        check(

                "Final independent validation passed",

                result.validation().isValid()
        );

        check(

                "Final short circuits absent",

                result.validation().shortCircuits() == 0
        );

        check(

                "Final integrity errors absent",

                result.validation().integrityErrors() == 0
        );

        check(

                "Temporary overuse excluded from final layout",

                Demand.from(result.best())

                        .overusedNodes() == 0
        );

        check(

                "Protected candidate retains all original sinks",

                result.protectedBest().getConnectedPins()

                        .containsAll(seed.getConnectedPins())
        );

        check(

                "Protected candidate retains original complete nets",

                result.protectedBest().getCompleteNets()

                        .containsAll(seed.getCompleteNets())
        );

        check(

                "Protected candidate independently valid",

                validate(result.protectedBest()).isValid()
        );

        check(

                "Final route replay valid",

                result.best().createGrid().isValid()
        );

        check(

                "Original four-layer routing unchanged",

                fourLayers.getGrid().getWireOwners()

                        .equals(originalOwners)
        );

        check(

                "Recovered Step 5 reference state unchanged",

                recoveredState.getWireOwners()

                        .equals(recoveredOwners)
        );

        check(

                "Final disconnected sink accounting valid",

                result.validation().disconnectedSinks()

                        == after.failedSinks()
        );

        check(

                "Final open-net accounting valid",

                result.validation().openNets()

                        == after.getOpenNetCount()
        );

        boolean monotonic = true;

        int previousBest = initial.connectedSinks();

        for (RoundResult round : result.rounds()) {

            if (round.bestConnected() < previousBest) {

                monotonic = false;
            }

            previousBest = round.bestConnected();
        }

        check(

                "Best legal convergence is monotonic",

                monotonic
        );

        check(

                "Historical resource costs remain bounded",

                result.historicalCosts().values().stream()

                        .allMatch(cost -> cost >= 0 && cost <= 500)
        );

        boolean immutable = false;

        try {

            result.best().getPlans().clear();

        } catch (UnsupportedOperationException exception) {

            immutable = true;
        }

        check("Final route collection immutable", immutable);

        // ======================================
        // PHASE 8: REPORT EXPORT
        // ======================================

        System.out.println(

                "\nPHASE 8: NEGOTIATED ROUTING REPORT EXPORT"
        );

        List<Path> files = exportReports(result);

        check(

                "Eight negotiated routing reports exported",

                files.size() == 8
        );

        boolean validFiles = true;

        for (Path file : files) {

            if (!Files.isRegularFile(file)

                    || Files.size(file) == 0) {

                validFiles = false;
            }

            System.out.println(

                    "EXPORTED: " + file.getFileName()
            );
        }

        check(

                "All report files verified",

                validFiles
        );

        // ======================================
        // FINAL SUMMARY
        // ======================================

        System.out.println(summary(result));

        System.out.println(

                "=========================================="
        );

        System.out.println(

                "ALL " + passedTests

                        + " NEGOTIATED ROUTING TESTS PASSED!"
        );

        System.out.println(

                "=========================================="
        );

        System.out.println(

                "ALU INITIAL CONNECTIVITY: "

                + format(initial.getConnectivityPercentage())

                + "%"
        );

        System.out.println(

                "ALU OPTIMIZED CONNECTIVITY: "

                + format(after.getConnectivityPercentage())

                + "%"
        );

        System.out.println(

                "ADDITIONAL RECOVERED SINKS: "

                + result.recoveredSinks()
        );

        System.out.println(

                "NEGOTIATED CONGESTION ROUTING: PERFORMED"
        );

        System.out.println(

                "HISTORICAL RESOURCE PENALTIES: VERIFIED"
        );

        System.out.println(

                "PROTECTED ROUTING FALLBACK: VERIFIED"
        );

        System.out.println(

                "FINAL LEGAL CAPACITY: VERIFIED"
        );

        System.out.println(

                "INDEPENDENT VALIDATION: PASSED"
        );

        System.out.println(

                "REPORT DIRECTORY: " + REPORT_DIRECTORY
        );

        System.out.println(

                "TOTAL EXECUTION TIME: "

                + format(elapsed(totalStart) / 1000.0)

                + " seconds"
        );

        System.out.println("DAY 15 STEP 6 COMPLETE!");

        System.out.println(

                "NEXT: OptimizationVisualizer.java"
        );

        System.out.println(

                "=========================================="
        );
    }
}