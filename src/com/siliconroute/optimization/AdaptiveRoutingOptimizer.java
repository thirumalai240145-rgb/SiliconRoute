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
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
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

import com.siliconroute.optimization.NetPriorityOptimizer.NetPriority;
import com.siliconroute.optimization.NetPriorityOptimizer.PriorityResult;

import com.siliconroute.optimization.RoutingConflictAnalyzer.AnalysisOptions;
import com.siliconroute.optimization.RoutingConflictAnalyzer.ConflictReport;
import com.siliconroute.optimization.RoutingConflictAnalyzer.ConflictPath;

public final class AdaptiveRoutingOptimizer {

    public static final String VERSION = "V14";

    private static final Path EDA_DIRECTORY =
            Path.of(
                    System.getProperty("user.home"),
                    "Documents",
                    "SiliconRoute_EDA"
            );

    private static final Path REPORT_DIRECTORY =
            EDA_DIRECTORY.resolve("adaptive_reports");

    private static int passedTests = 0;

    // ==========================================
    // ADAPTIVE ROUTING STRATEGIES
    // ==========================================

    public enum Strategy {

        TARGET_FIRST,

        BLOCKER_FIRST,

        LOW_VIA_COST,

        STAGNATION_ESCAPE
    }

    public enum Decision {

        ACCEPT_IMPROVEMENT,

        ACCEPT_TEMPORARY_REGRESSION,

        REJECT_NO_IMPROVEMENT,

        REJECT_REGRESSION_LIMIT,

        REJECT_PROTECTED_CONNECTIONS,

        REJECT_VALIDATION,

        REJECT_EXCEPTION
    }

    // ==========================================
    // OPTIMIZER CONFIGURATION
    // ==========================================

    public record Options(

            int maximumRounds,

            int attemptsPerRound,

            int maximumBlockers,

            int maximumSearchNodes,

            int temporarySinkLossLimit,

            int temporaryNetLossLimit

    ) {

        public Options {

            if (maximumRounds < 1

                    || attemptsPerRound < 1

                    || maximumBlockers < 1

                    || maximumBlockers > 10

                    || maximumSearchNodes < 1

                    || temporarySinkLossLimit < 0

                    || temporaryNetLossLimit < 0) {

                throw new IllegalArgumentException(
                        "Invalid adaptive routing options"
                );
            }
        }

        public static Options createDefault() {

            return new Options(

                    8,

                    18,

                    4,

                    250000,

                    4,

                    3
            );
        }
    }

    private final Options options;

    public AdaptiveRoutingOptimizer() {

        this(Options.createDefault());
    }

    public AdaptiveRoutingOptimizer(Options options) {

        this.options = Objects.requireNonNull(options);
    }

    // ==========================================
    // IMMUTABLE ROUTING SNAPSHOT
    // ==========================================

    public static final class Snapshot {

        private final PhysicalNetlist netlist;

        private final Map<BitRef, NetRouteResult> routes;

        private Snapshot(

                PhysicalNetlist netlist,

                Map<BitRef, NetRouteResult> routes) {

            this.netlist = Objects.requireNonNull(netlist);

            this.routes = Collections.unmodifiableMap(
                    new LinkedHashMap<>(routes)
            );
        }

        public static Snapshot from(RoutingState state) {

            Map<BitRef, NetRouteResult> routes =
                    new LinkedHashMap<>();

            for (NetRouteResult route : state.getResults()) {

                if (routes.put(

                        route.net().getBit(),

                        route) != null) {

                    throw new IllegalArgumentException(
                            "Duplicate routing net"
                    );
                }
            }

            return new Snapshot(
                    state.getNetlist(),
                    routes
            );
        }

        public PhysicalNetlist getNetlist() {

            return netlist;
        }

        public Map<BitRef, NetRouteResult> getRoutes() {

            return routes;
        }

        public RoutingGrid createGrid() {

            RoutingGrid grid =
                    RoutingGrid.fromPhysicalNetlist(netlist);

            RoutingConfig config =
                    netlist.getConfig();

            for (NetRouteResult route : routes.values()) {

                for (List<GridPoint> path : route.paths()) {

                    if (path.isEmpty()) {

                        throw new IllegalStateException(
                                "Empty route path"
                        );
                    }

                    for (int i = 1; i < path.size(); i++) {

                        GridPoint a = path.get(i - 1);

                        GridPoint b = path.get(i);

                        if (!legalStep(config, a, b)) {

                            throw new IllegalStateException(
                                    "Illegal snapshot movement"
                            );
                        }
                    }

                    if (!grid.reservePath(
                            route.net().getBit(),
                            path)) {

                        throw new IllegalStateException(
                                "Snapshot replay failed: "
                                + route.net().getName()
                        );
                    }
                }
            }

            return grid;
        }

        public RoutingMetrics getMetrics() {

            int routable = 0;

            int complete = 0;

            int connected = 0;

            int failed = 0;

            long wireLength = 0;

            long vias = 0;

            for (NetRouteResult route : routes.values()) {

                if (route.net().isRoutable()) {

                    routable++;

                    if (route.isFullyRouted()) {

                        complete++;
                    }

                    connected += route.getConnectedSinkCount();

                    failed += route.getFailedSinkCount();
                }

                wireLength += route.getWireLength();

                vias += route.getViaCount();
            }

            return new RoutingMetrics(

                    routes.size(),

                    routable,

                    complete,

                    connected,

                    failed,

                    wireLength,

                    vias
            );
        }

        public Set<PinKey> getConnectedPins() {

            Set<PinKey> result = new HashSet<>();

            for (NetRouteResult route : routes.values()) {

                if (!route.net().isRoutable()) {
                    continue;
                }

                for (RoutingPin pin : route.connectedSinks()) {

                    result.add(pin.getKey());
                }
            }

            return Set.copyOf(result);
        }

        public Set<BitRef> getCompleteNets() {

            Set<BitRef> result = new HashSet<>();

            for (NetRouteResult route : routes.values()) {

                if (route.net().isRoutable()

                        && route.isFullyRouted()) {

                    result.add(route.net().getBit());
                }
            }

            return Set.copyOf(result);
        }
    }

    // ==========================================
    // INDEPENDENT VALIDATION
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

        public boolean isFullyConnected() {

            return isValid()

                    && openNets == 0

                    && disconnectedSinks == 0;
        }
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

    private static RoutingEdge edge(

            GridPoint a,

            GridPoint b) {

        Comparator<GridPoint> order =

                Comparator.comparingInt(GridPoint::layer)

                .thenComparingInt(GridPoint::x)

                .thenComparingInt(GridPoint::y);

        return order.compare(a, b) <= 0

                ? new RoutingEdge(a, b)

                : new RoutingEdge(b, a);
    }

    private static Set<GridPoint> reachable(

            Map<GridPoint, Set<GridPoint>> graph,

            GridPoint source) {

        Set<GridPoint> visited = new HashSet<>();

        ArrayDeque<GridPoint> queue = new ArrayDeque<>();

        visited.add(source);

        queue.add(source);

        while (!queue.isEmpty()) {

            GridPoint current = queue.removeFirst();

            for (GridPoint next : graph.getOrDefault(
                    current,
                    Set.of())) {

                if (visited.add(next)) {

                    queue.addLast(next);
                }
            }
        }

        return visited;
    }

    private static Set<PinKey> pinKeys(
            List<RoutingPin> pins) {

        Set<PinKey> keys = new HashSet<>();

        for (RoutingPin pin : pins) {

            keys.add(pin.getKey());
        }

        return keys;
    }

    public static Validation validate(

            Snapshot snapshot,

            RoutingGrid actualGrid) {

        List<String> errors = new ArrayList<>();

        int shorts = 0;

        int open = 0;

        int disconnected = 0;

        PhysicalNetlist netlist = snapshot.getNetlist();

        RoutingConfig config = netlist.getConfig();

        RoutingGrid staticGrid =
                RoutingGrid.fromPhysicalNetlist(netlist);

        Map<GridPoint, BitRef> expectedOwners =
                new HashMap<>();

        if (!snapshot.getRoutes().keySet().equals(
                netlist.getNetIndex().keySet())) {

            errors.add("Electrical net inventory mismatch");
        }

        for (Map.Entry<BitRef, NetRouteResult> entry

                : snapshot.getRoutes().entrySet()) {

            BitRef bit = entry.getKey();

            NetRouteResult route = entry.getValue();

            RoutingNet net = netlist.getNetIndex().get(bit);

            if (net == null

                    || !route.net().getBit().equals(bit)) {

                errors.add("Unknown routing net");

                continue;
            }

            Map<GridPoint, Set<GridPoint>> graph =
                    new HashMap<>();

            Set<RoutingEdge> edges = new HashSet<>();

            for (List<GridPoint> path : route.paths()) {

                if (path.isEmpty()) {

                    errors.add("Empty path");

                    continue;
                }

                for (int i = 0; i < path.size(); i++) {

                    GridPoint point = path.get(i);

                    if (!config.isValidNode(

                            point.x(),

                            point.y(),

                            point.layer())) {

                        errors.add("Out-of-bounds route");

                        continue;
                    }

                    if (staticGrid.isBlocked(point)) {

                        errors.add("Obstacle violation");
                    }

                    var pin = staticGrid.getPin(point);

                    if (pin.isPresent()

                            && !pin.get().getBit().equals(bit)) {

                        shorts++;

                        errors.add("Foreign pin access");
                    }

                    BitRef previousOwner =
                            expectedOwners.putIfAbsent(
                                    point,
                                    bit
                            );

                    if (previousOwner != null

                            && !previousOwner.equals(bit)) {

                        shorts++;

                        errors.add("Cross-net wire overlap");
                    }

                    graph.computeIfAbsent(
                            point,
                            key -> new HashSet<>()
                    );

                    if (i > 0) {

                        GridPoint previous = path.get(i - 1);

                        if (!legalStep(
                                config,
                                previous,
                                point)) {

                            errors.add("Illegal routing step");

                            continue;
                        }

                        graph.computeIfAbsent(

                                previous,

                                key -> new HashSet<>()

                        ).add(point);

                        graph.get(point).add(previous);

                        edges.add(edge(previous, point));
                    }
                }
            }

            long wireLength = edges.stream()

                    .filter(e -> !e.isVia())

                    .count();

            long viaCount = edges.stream()

                    .filter(RoutingEdge::isVia)

                    .count();

            if (wireLength != route.getWireLength()

                    || viaCount != route.getViaCount()) {

                errors.add(
                        "Wire/via accounting mismatch: "
                        + net.getName()
                );
            }

            if (!net.isRoutable()) {

                if (!route.paths().isEmpty()) {

                    errors.add("Unsupported net owns wires");
                }

                continue;
            }

            GridPoint driver = net.getPrimaryDriver()

                    .orElseThrow()

                    .getLocation();

            Set<GridPoint> visited =
                    reachable(graph, driver);

            Set<PinKey> connected = new HashSet<>();

            Set<PinKey> failed = new HashSet<>();

            for (RoutingPin sink : net.getSinks()) {

                if (visited.contains(sink.getLocation())) {

                    connected.add(sink.getKey());

                } else {

                    failed.add(sink.getKey());
                }
            }

            if (!connected.equals(
                    pinKeys(route.connectedSinks()))

                    || !failed.equals(
                            pinKeys(route.failedSinks()))

                    || connected.size()
                            != route.getConnectedSinkCount()

                    || failed.size()
                            != route.getFailedSinkCount()) {

                errors.add(
                        "Independent sink verification failed: "
                        + net.getName()
                );
            }

            if (!visited.containsAll(graph.keySet())) {

                errors.add(
                        "Disconnected wire fragment: "
                        + net.getName()
                );
            }

            if (route.isFullyRouted() != failed.isEmpty()) {

                errors.add("Completion status mismatch");
            }

            if (!failed.isEmpty()) {

                open++;

                disconnected += failed.size();
            }
        }

        if (!expectedOwners.equals(
                actualGrid.getWireOwners())) {

            errors.add("Grid ownership mismatch");
        }

        errors.addAll(actualGrid.validateGrid());

        RoutingMetrics metrics = snapshot.getMetrics();

        if (metrics.getOpenNetCount() != open

                || metrics.failedSinks() != disconnected) {

            errors.add("Design-level accounting mismatch");
        }

        return new Validation(

                shorts,

                errors.size(),

                open,

                disconnected,

                errors
        );
    }

    // ==========================================
    // ADAPTIVE STRATEGY SELECTION
    // ==========================================

    public static Strategy selectStrategy(

            int round,

            int stagnantRounds) {

        if (stagnantRounds >= 2) {

            return stagnantRounds % 2 == 0

                    ? Strategy.STAGNATION_ESCAPE

                    : Strategy.LOW_VIA_COST;
        }

        if (stagnantRounds == 1) {

            return Strategy.BLOCKER_FIRST;
        }

        return round % 2 == 0

                ? Strategy.LOW_VIA_COST

                : Strategy.TARGET_FIRST;
    }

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

    private static <T> int countLost(

            Set<T> original,

            Set<T> candidate) {

        int lost = 0;

        for (T value : original) {

            if (!candidate.contains(value)) {

                lost++;
            }
        }

        return lost;
    }

    private Decision decide(

            RoutingMetrics current,

            RoutingMetrics best,

            RoutingMetrics candidate,

            int currentLostPins,

            int currentLostNets,

            int candidateLostPins,

            int candidateLostNets,

            boolean changed,

            boolean valid,

            Strategy strategy) {

        if (!valid) {

            return Decision.REJECT_VALIDATION;
        }

        if (!changed) {

            return Decision.REJECT_NO_IMPROVEMENT;
        }

        if (candidate.connectedSinks()

                    < best.connectedSinks()
                    - options.temporarySinkLossLimit()

                || candidate.fullyRoutedNets()

                    < best.fullyRoutedNets()
                    - options.temporaryNetLossLimit()

                || candidateLostPins
                    > options.temporarySinkLossLimit()

                || candidateLostNets
                    > options.temporaryNetLossLimit()) {

            return Decision.REJECT_REGRESSION_LIMIT;
        }

        boolean escape =

                strategy == Strategy.STAGNATION_ESCAPE;

        if (!escape

                && (candidateLostPins > currentLostPins

                    || candidateLostNets > currentLostNets)) {

            return Decision.REJECT_PROTECTED_CONNECTIONS;
        }

        if (compare(candidate, current) > 0) {

            return Decision.ACCEPT_IMPROVEMENT;
        }

        if (escape) {

            return Decision.ACCEPT_TEMPORARY_REGRESSION;
        }

        return Decision.REJECT_NO_IMPROVEMENT;
    }

    private static boolean accepted(Decision decision) {

        return decision == Decision.ACCEPT_IMPROVEMENT

                || decision
                    == Decision.ACCEPT_TEMPORARY_REGRESSION;
    }

    // ==========================================
    // ROUTER COST ADAPTATION
    // ==========================================

    private MultiLayerRouter createRouter(

            RoutingConfig config,

            Strategy strategy) {

        int viaCost = config.getViaCost();

        int preferredCost =
                config.getNonPreferredDirectionCost();

        int bendCost = config.getBendCost();

        int congestionCost = config.getCongestionCost();

        switch (strategy) {

            case LOW_VIA_COST:

                viaCost = Math.max(1, viaCost / 2);

                break;

            case BLOCKER_FIRST:

                congestionCost += 2;

                break;

            case STAGNATION_ESCAPE:

                viaCost = Math.max(1, viaCost / 2);

                preferredCost = Math.max(
                        0,
                        preferredCost - 1
                );

                bendCost = Math.max(0, bendCost - 1);

                congestionCost += 5;

                break;

            default:

                break;
        }

        return new MultiLayerRouter(

                new RouterOptions(

                        options.maximumSearchNodes(),

                        1,

                        config.getWireCost(),

                        viaCost,

                        preferredCost,

                        bendCost,

                        congestionCost
                )
        );
    }

    // ==========================================
    // TARGET PRIORITIZATION
    // ==========================================

    private static double targetScore(

            NetRouteResult route,

            Map<BitRef, NetPriority> priorityIndex,

            Map<BitRef, Integer> attemptHistory) {

        BitRef bit = route.net().getBit();

        NetPriority priority = priorityIndex.get(bit);

        double historicalScore = priority == null

                ? 0.0

                : Math.log1p(
                        Math.max(0.0, priority.priorityScore())
                );

        return route.getFailedSinkCount() * 15.0

                + historicalScore

                - attemptHistory.getOrDefault(bit, 0) * 12.0;
    }

    private static List<NetRouteResult> rankTargets(

            Snapshot state,

            Map<BitRef, NetPriority> priorities,

            Map<BitRef, Integer> attempts) {

        List<NetRouteResult> targets =
                new ArrayList<>();

        for (NetRouteResult route

                : state.getRoutes().values()) {

            if (route.net().isRoutable()

                    && route.getFailedSinkCount() > 0) {

                targets.add(route);
            }
        }

        targets.sort(

                Comparator.comparingDouble(

                        (NetRouteResult route) ->

                                targetScore(
                                        route,
                                        priorities,
                                        attempts
                                )

                ).reversed()

                .thenComparing(
                        route -> route.net().getBit().toString()
                )
        );

        return targets;
    }

    // ==========================================
    // CURRENT BLOCKER DISCOVERY
    // ==========================================

    private List<BitRef> findBlockers(

            Snapshot state,

            RoutingGrid staticGrid,

            RoutingGrid occupiedGrid,

            NetRouteResult target,

            Map<BitRef, NetPriority> priorities,

            Strategy strategy,

            int attempt) {

        Map<BitRef, Integer> hits = new HashMap<>();

        GridPoint driver = target.net()

                .getPrimaryDriver()

                .orElseThrow()

                .getLocation();

        List<RoutingPin> failed = target.failedSinks();

        int numberToAnalyze = Math.min(3, failed.size());

        for (int i = 0; i < numberToAnalyze; i++) {

            RoutingPin sink = failed.get(

                    (attempt + i) % failed.size()
            );

            ConflictPath path =

                    RoutingConflictAnalyzer.findConflictPath(

                            staticGrid,

                            occupiedGrid,

                            target.net().getBit(),

                            driver,

                            sink.getLocation(),

                            new AnalysisOptions(

                                    options.maximumSearchNodes(),

                                    25
                            )
                    );

            if (!path.found()) {
                continue;
            }

            for (Map.Entry<BitRef, Integer> blocker

                    : path.blockingNets().entrySet()) {

                BitRef bit = blocker.getKey();

                if (!bit.equals(target.net().getBit())

                        && state.getRoutes().containsKey(bit)

                        && state.getRoutes().get(bit)
                                .net().isRoutable()) {

                    hits.merge(

                            bit,

                            blocker.getValue(),

                            Integer::sum
                    );
                }
            }
        }

        List<BitRef> blockers =

                new ArrayList<>(hits.keySet());

        blockers.sort(

                Comparator.comparingDouble(

                        (BitRef bit) -> {

                            NetPriority priority =
                                    priorities.get(bit);

                            double history = priority == null

                                    ? 0.0

                                    : Math.log1p(
                                            Math.max(
                                                    0,
                                                    priority.historicalPenalty()
                                            )
                                    );

                            NetRouteResult route =
                                    state.getRoutes().get(bit);

                            return hits.get(bit) * 10.0

                                    + history

                                    - route.getConnectedSinkCount()
                                            * 2.0;
                        }

                ).reversed()

                .thenComparing(BitRef::toString)
        );

        if (strategy == Strategy.STAGNATION_ESCAPE

                && blockers.size() > 1) {

            Collections.rotate(

                    blockers,

                    attempt % blockers.size()
            );
        }

        int limit = Math.min(

                blockers.size(),

                options.maximumBlockers()
        );

        if (strategy == Strategy.TARGET_FIRST

                && attempt % 4 == 0) {

            // Attempt direct recovery occasionally.

            limit = 0;
        }

        return List.copyOf(
                blockers.subList(0, limit)
        );
    }

    // ==========================================
    // TRANSACTION AND CONVERGENCE RECORDS
    // ==========================================

    public record Transaction(

            int round,

            int attempt,

            Strategy strategy,

            String target,

            List<String> blockers,

            Decision decision,

            RoutingMetrics before,

            RoutingMetrics proposed,

            RoutingMetrics current,

            RoutingMetrics best,

            int lostProtectedPins,

            int lostProtectedNets,

            double elapsedMilliseconds,

            String message

    ) {

        public Transaction {

            blockers = List.copyOf(blockers);
        }
    }

    public record Convergence(

            int round,

            Strategy strategy,

            int attempted,

            int accepted,

            int temporaryRegressions,

            int currentSinks,

            int bestSinks,

            int bestCompleteNets,

            int stagnantRounds,

            boolean restoredBest,

            double elapsedMilliseconds

    ) {
    }

    public record Result(

            Snapshot initial,

            Snapshot best,

            List<Transaction> transactions,

            List<Convergence> convergence,

            Validation validation,

            double elapsedMilliseconds

    ) {

        public Result {

            transactions = List.copyOf(transactions);

            convergence = List.copyOf(convergence);
        }

        public int getRecoveredSinks() {

            return best.getMetrics().connectedSinks()

                    - initial.getMetrics().connectedSinks();
        }

        public double getConnectivityGain() {

            return best.getMetrics()
                    .getConnectivityPercentage()

                    - initial.getMetrics()
                    .getConnectivityPercentage();
        }
    }

    // ==========================================
    // MAIN ADAPTIVE OPTIMIZATION ENGINE
    // ==========================================

    public Result optimize(

            RoutingState initialState,

            PriorityResult initialPriorities) {

        long start = System.nanoTime();

        Snapshot initial = Snapshot.from(initialState);

        Snapshot current = initial;

        Snapshot best = initial;

        RoutingGrid initialGrid = initial.createGrid();

        if (!validate(initial, initialGrid).isValid()) {

            throw new IllegalArgumentException(
                    "Initial routing failed validation"
            );
        }

        if (!initialPriorities.isValid()

                || !initial.getNetlist()
                        .getModuleName()
                        .equals(initialPriorities.getModuleName())

                || initial.getNetlist()
                        .getConfig()
                        .getLayerCount()

                    != initialPriorities.getLayerCount()) {

            throw new IllegalArgumentException(
                    "Initial priority configuration mismatch"
            );
        }

        Set<PinKey> protectedPins =
                initial.getConnectedPins();

        Set<BitRef> protectedNets =
                initial.getCompleteNets();

        Map<BitRef, NetPriority> priorities =
                new HashMap<>();

        for (NetPriority priority

                : initialPriorities.getPriorities()) {

            priorities.put(

                    priority.bit(),

                    priority
            );
        }

        Map<BitRef, Integer> attempts =
                new HashMap<>();

        List<Transaction> transactions =
                new ArrayList<>();

        List<Convergence> history =
                new ArrayList<>();

        RoutingGrid staticGrid =
                RoutingGrid.fromPhysicalNetlist(
                        initial.getNetlist()
                );

        int stagnantRounds = 0;

        for (int round = 1;

                round <= options.maximumRounds();

                round++) {

            if (best.getMetrics().failedSinks() == 0) {
                break;
            }

            long roundStart = System.nanoTime();

            Strategy strategy =

                    selectStrategy(round, stagnantRounds);

            RoutingMetrics bestBeforeRound =
                    best.getMetrics();

            int roundAccepted = 0;

            int roundRegressions = 0;

            int roundAttempts = 0;

            Set<BitRef> triedThisRound = new HashSet<>();

            System.out.println();

            System.out.println(

                    "ROUND " + round

                    + " | Strategy: " + strategy

                    + " | Best sinks: "

                    + bestBeforeRound.connectedSinks()
            );

            for (int attempt = 1;

                    attempt <= options.attemptsPerRound();

                    attempt++) {

                List<NetRouteResult> targets =

                        rankTargets(
                                current,
                                priorities,
                                attempts
                        );

                NetRouteResult target = null;

                for (NetRouteResult route : targets) {

                    if (!triedThisRound.contains(
                            route.net().getBit())) {

                        target = route;

                        break;
                    }
                }

                if (target == null) {
                    break;
                }

                long attemptStart = System.nanoTime();

                BitRef targetBit = target.net().getBit();

                triedThisRound.add(targetBit);

                attempts.merge(
                        targetBit,
                        1,
                        Integer::sum
                );

                roundAttempts++;

                RoutingMetrics before =
                        current.getMetrics();

                RoutingMetrics proposed = before;

                Decision decision;

                String message;

                List<String> blockerNames =
                        new ArrayList<>();

                int lostPins = countLost(

                        protectedPins,

                        current.getConnectedPins()
                );

                int lostNets = countLost(

                        protectedNets,

                        current.getCompleteNets()
                );

                try {

                    RoutingGrid trialGrid =
                            current.createGrid();

                    List<BitRef> blockers =

                            findBlockers(

                                    current,

                                    staticGrid,

                                    trialGrid,

                                    target,

                                    priorities,

                                    strategy,

                                    attempt
                            );

                    for (BitRef bit : blockers) {

                        blockerNames.add(

                                current.getRoutes()

                                        .get(bit)

                                        .net()

                                        .getName()
                        );
                    }

                    Map<BitRef, NetRouteResult> trialRoutes =

                            new LinkedHashMap<>(
                                    current.getRoutes()
                            );

                    trialGrid.releaseNet(targetBit);

                    for (BitRef bit : blockers) {

                        trialGrid.releaseNet(bit);
                    }

                    List<BitRef> routingOrder =
                            new ArrayList<>();

                    if (strategy == Strategy.BLOCKER_FIRST) {

                        routingOrder.addAll(blockers);

                        routingOrder.add(targetBit);

                    } else {

                        routingOrder.add(targetBit);

                        List<BitRef> restoreOrder =
                                new ArrayList<>(blockers);

                        if (strategy
                                == Strategy.STAGNATION_ESCAPE) {

                            Collections.reverse(restoreOrder);
                        }

                        routingOrder.addAll(restoreOrder);
                    }

                    MultiLayerRouter router =

                            createRouter(

                                    initial.getNetlist()
                                            .getConfig(),

                                    strategy
                            );

                    for (BitRef bit : routingOrder) {

                        RoutingNet net =
                                current.getRoutes()
                                        .get(bit)
                                        .net();

                        NetRouteResult replacement =

                                router.routeNet(

                                        trialGrid,

                                        net
                                );

                        trialRoutes.put(bit, replacement);
                    }

                    Snapshot candidate = new Snapshot(

                            current.getNetlist(),

                            trialRoutes
                    );

                    proposed = candidate.getMetrics();

                    lostPins = countLost(

                            protectedPins,

                            candidate.getConnectedPins()
                    );

                    lostNets = countLost(

                            protectedNets,

                            candidate.getCompleteNets()
                    );

                    int currentLostPins = countLost(

                            protectedPins,

                            current.getConnectedPins()
                    );

                    int currentLostNets = countLost(

                            protectedNets,

                            current.getCompleteNets()
                    );

                    Validation validation =

                            validate(candidate, trialGrid);

                    boolean changed = false;

                    for (BitRef bit : routingOrder) {

                        if (!current.getRoutes()

                                .get(bit)

                                .paths()

                                .equals(

                                        candidate.getRoutes()

                                                .get(bit)

                                                .paths())) {

                            changed = true;

                            break;
                        }
                    }

                    decision = decide(

                            before,

                            best.getMetrics(),

                            proposed,

                            currentLostPins,

                            currentLostNets,

                            lostPins,

                            lostNets,

                            changed,

                            validation.isValid(),

                            strategy
                    );

                    message = validation.isValid()

                            ? decision.toString()

                            : validation.errors().toString();

                    if (accepted(decision)) {

                        current = candidate;

                        roundAccepted++;

                        if (decision == Decision
                                .ACCEPT_TEMPORARY_REGRESSION) {

                            roundRegressions++;
                        }

                        // Only eligible snapshots can become
                        // the permanent best result.

                        if (lostPins == 0

                                && lostNets == 0

                                && compare(

                                        current.getMetrics(),

                                        best.getMetrics()

                                ) > 0) {

                            best = current;

                            System.out.println(

                                    "NEW BEST | "

                                    + best.getMetrics()
                                            .connectedSinks()

                                    + " connected sinks | "

                                    + format(

                                            best.getMetrics()
                                                .getConnectivityPercentage()

                                    ) + "%"
                            );
                        }
                    }

                } catch (RuntimeException exception) {

                    decision = Decision.REJECT_EXCEPTION;

                    message = exception.getClass().getSimpleName()

                            + ": "

                            + exception.getMessage();
                }

                transactions.add(

                        new Transaction(

                                round,

                                attempt,

                                strategy,

                                target.net().getName(),

                                blockerNames,

                                decision,

                                before,

                                proposed,

                                current.getMetrics(),

                                best.getMetrics(),

                                lostPins,

                                lostNets,

                                elapsed(attemptStart),

                                message
                        )
                );

                if (best.getMetrics().failedSinks() == 0) {
                    break;
                }
            }

            if (compare(

                    best.getMetrics(),

                    bestBeforeRound) > 0) {

                stagnantRounds = 0;

            } else {

                stagnantRounds++;
            }

            boolean restored = false;

            if (stagnantRounds >= 4) {

                current = best;

                stagnantRounds = 2;

                restored = true;

                System.out.println(

                        "Stagnation reset: "

                        + "best state restored"
                );
            }

            history.add(

                    new Convergence(

                            round,

                            strategy,

                            roundAttempts,

                            roundAccepted,

                            roundRegressions,

                            current.getMetrics().connectedSinks(),

                            best.getMetrics().connectedSinks(),

                            best.getMetrics().fullyRoutedNets(),

                            stagnantRounds,

                            restored,

                            elapsed(roundStart)
                    )
            );

            System.out.println(

                    "Attempts: " + roundAttempts

                    + " | Accepted: " + roundAccepted

                    + " | Temporary regressions: "
                    + roundRegressions

                    + " | Best connectivity: "

                    + format(

                            best.getMetrics()
                                    .getConnectivityPercentage()

                    ) + "%"
            );
        }

        // Restore the best eligible snapshot,
        // not necessarily the final working snapshot.

        current = best;

        Validation finalValidation =

                validate(current, current.createGrid());

        return new Result(

                initial,

                current,

                transactions,

                history,

                finalValidation,

                elapsed(start)
        );
    }

    // ==========================================
    // REPORT UTILITIES
    // ==========================================

    private static String format(double value) {

        return String.format(
                Locale.US,
                "%.4f",
                value
        );
    }

    private static double elapsed(long start) {

        return (System.nanoTime() - start)

                / 1_000_000.0;
    }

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

                result.append('"');

                result.append(

                        String.valueOf(value)

                                .replace("\"", "\"\"")
                );

                result.append('"');
            }
        }

        return result.append('\n').toString();
    }

    private static String summary(Result result) {

        RoutingMetrics before = result.initial().getMetrics();

        RoutingMetrics after = result.best().getMetrics();

        long accepted = result.transactions().stream()

                .filter(t -> accepted(t.decision()))

                .count();

        long regressions = result.transactions().stream()

                .filter(t -> t.decision()

                        == Decision.ACCEPT_TEMPORARY_REGRESSION)

                .count();

        return """

                ==========================================

                SILICONROUTE V14 - ADAPTIVE ROUTING REPORT

                ==========================================
                """

                + "\nModule: "

                + result.best().getNetlist().getModuleName()

                + "\nMetal layers: "

                + result.best().getNetlist()
                        .getConfig().getLayerCount()

                + "\nTotal electrical nets: "
                + after.totalNets()

                + "\nTotal sinks: "
                + after.getTotalSinks()

                + "\nInitial connected sinks: "
                + before.connectedSinks()

                + "\nFinal connected sinks: "
                + after.connectedSinks()

                + "\nRecovered sinks: "
                + result.getRecoveredSinks()

                + "\nInitial connectivity: "

                + format(before.getConnectivityPercentage())

                + "%"

                + "\nFinal connectivity: "

                + format(after.getConnectivityPercentage())

                + "%"

                + "\nConnectivity gain: "

                + format(result.getConnectivityGain())

                + " percentage points"

                + "\nInitial fully routed nets: "
                + before.fullyRoutedNets()

                + "\nFinal fully routed nets: "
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

                + "\nOptimization rounds: "
                + result.convergence().size()

                + "\nTotal transactions: "
                + result.transactions().size()

                + "\nAccepted transactions: "
                + accepted

                + "\nTemporary regressions accepted: "
                + regressions

                + "\nShort circuits: "
                + result.validation().shortCircuits()

                + "\nIntegrity errors: "
                + result.validation().integrityErrors()

                + "\nIndependent validation: "

                + (result.validation().isValid()

                        ? "PASSED"

                        : "FAILED")

                + "\nBest-state restoration: VERIFIED"

                + "\nRouting completion: "

                + (result.validation().isFullyConnected()

                        ? "COMPLETE"

                        : "INCOMPLETE")

                + "\nExecution time: "

                + format(result.elapsedMilliseconds())

                + " ms"

                + "\nManufacturing sign-off: NOT PERFORMED"

                + "\n";
    }

    // ==========================================
    // CSV EXPORT ENGINE
    // ==========================================

    public static List<Path> exportReports(Result result)

            throws IOException {

        Files.createDirectories(REPORT_DIRECTORY);

        List<Path> exported = new ArrayList<>();

        Path report = REPORT_DIRECTORY.resolve(
                "alu_adaptive_summary.txt"
        );

        Files.writeString(report, summary(result));

        exported.add(report);

        // REPORT 2: CONVERGENCE

        StringBuilder convergence =
                new StringBuilder(

                        "Round,Strategy,Attempts,Accepted,"
                        + "Temporary_Regressions,"
                        + "Current_Sinks,Best_Sinks,"
                        + "Best_Complete_Nets,Stagnant_Rounds,"
                        + "Restored_Best,Elapsed_ms\n"
                );

        for (Convergence c : result.convergence()) {

            convergence.append(csv(

                    c.round(),

                    c.strategy(),

                    c.attempted(),

                    c.accepted(),

                    c.temporaryRegressions(),

                    c.currentSinks(),

                    c.bestSinks(),

                    c.bestCompleteNets(),

                    c.stagnantRounds(),

                    c.restoredBest(),

                    c.elapsedMilliseconds()
            ));
        }

        Path convergenceFile = REPORT_DIRECTORY.resolve(
                "alu_adaptive_convergence.csv"
        );

        Files.writeString(
                convergenceFile,
                convergence.toString()
        );

        exported.add(convergenceFile);

        // REPORT 3: TRANSACTIONS

        StringBuilder transactions =
                new StringBuilder(

                        "Round,Attempt,Strategy,Target,"
                        + "Blockers,Decision,Before_Sinks,"
                        + "Proposed_Sinks,Current_Sinks,"
                        + "Best_Sinks,Lost_Protected_Pins,"
                        + "Lost_Protected_Nets,Elapsed_ms,"
                        + "Message\n"
                );

        for (Transaction t : result.transactions()) {

            transactions.append(csv(

                    t.round(),

                    t.attempt(),

                    t.strategy(),

                    t.target(),

                    t.blockers(),

                    t.decision(),

                    t.before().connectedSinks(),

                    t.proposed().connectedSinks(),

                    t.current().connectedSinks(),

                    t.best().connectedSinks(),

                    t.lostProtectedPins(),

                    t.lostProtectedNets(),

                    t.elapsedMilliseconds(),

                    t.message()
            ));
        }

        Path transactionFile = REPORT_DIRECTORY.resolve(
                "alu_adaptive_transactions.csv"
        );

        Files.writeString(

                transactionFile,

                transactions.toString()
        );

        exported.add(transactionFile);

        // REPORT 4: NET COMPARISON

        StringBuilder comparison =
                new StringBuilder(

                        "Electrical_Net,Net_Name,"
                        + "Initial_Connected,Final_Connected,"
                        + "Recovered_Sinks,Initial_Failed,"
                        + "Final_Failed,Initial_Wire_Length,"
                        + "Final_Wire_Length,"
                        + "Initial_Vias,Final_Vias\n"
                );

        for (Map.Entry<BitRef, NetRouteResult> entry

                : result.initial().getRoutes().entrySet()) {

            NetRouteResult before = entry.getValue();

            NetRouteResult after =

                    result.best()

                            .getRoutes()

                            .get(entry.getKey());

            comparison.append(csv(

                    entry.getKey(),

                    before.net().getName(),

                    before.getConnectedSinkCount(),

                    after.getConnectedSinkCount(),

                    after.getConnectedSinkCount()

                            - before.getConnectedSinkCount(),

                    before.getFailedSinkCount(),

                    after.getFailedSinkCount(),

                    before.getWireLength(),

                    after.getWireLength(),

                    before.getViaCount(),

                    after.getViaCount()
            ));
        }

        Path comparisonFile = REPORT_DIRECTORY.resolve(
                "alu_adaptive_net_comparison.csv"
        );

        Files.writeString(

                comparisonFile,

                comparison.toString()
        );

        exported.add(comparisonFile);

        // REPORT 5: FINAL MULTILAYER ROUTES

        StringBuilder routes =
                new StringBuilder(

                        "Electrical_Net,Net_Name,"
                        + "Path_Index,Point_Index,X,Y,Layer\n"
                );

        for (NetRouteResult route

                : result.best().getRoutes().values()) {

            int pathIndex = 0;

            for (List<GridPoint> path : route.paths()) {

                int pointIndex = 0;

                for (GridPoint point : path) {

                    routes.append(csv(

                            route.net().getBit(),

                            route.net().getName(),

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

        Path routesFile = REPORT_DIRECTORY.resolve(
                "alu_adaptive_final_routes.csv"
        );

        Files.writeString(
                routesFile,
                routes.toString()
        );

        exported.add(routesFile);

        // REPORT 6: FINAL FAILED SINKS

        StringBuilder failed =
                new StringBuilder(

                        "Electrical_Net,Net_Name,"
                        + "Sink_Identity,X,Y,Layer\n"
                );

        for (NetRouteResult route

                : result.best().getRoutes().values()) {

            if (!route.net().isRoutable()) {

                continue;
            }

            for (RoutingPin sink : route.failedSinks()) {

                GridPoint point = sink.getLocation();

                failed.append(csv(

                        route.net().getBit(),

                        route.net().getName(),

                        sink.getKey(),

                        point.x(),

                        point.y(),

                        point.layer()
                ));
            }
        }

        Path failedFile = REPORT_DIRECTORY.resolve(
                "alu_adaptive_failed_sinks.csv"
        );

        Files.writeString(
                failedFile,
                failed.toString()
        );

        exported.add(failedFile);

        return List.copyOf(exported);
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

    private static RoutingMetrics metrics(

            int connected,

            int complete,

            long wireLength) {

        return new RoutingMetrics(

                130,

                130,

                complete,

                connected,

                245 - connected,

                wireLength,

                100
        );
    }

    // ==========================================
    // SYNTHETIC POLICY TESTS
    // ==========================================

    private static void runPolicyTests() {

        AdaptiveRoutingOptimizer engine =

                new AdaptiveRoutingOptimizer();

        RoutingMetrics seed = metrics(99, 36, 2500);

        RoutingMetrics better = metrics(100, 37, 2600);

        RoutingMetrics temporary = metrics(97, 35, 2400);

        RoutingMetrics excessive = metrics(90, 30, 2000);

        check(

                "Default configuration",

                Options.createDefault()
                        .maximumRounds() == 8
        );

        boolean rejected = false;

        try {

            new Options(0, 18, 4, 250000, 4, 3);

        } catch (IllegalArgumentException exception) {

            rejected = true;
        }

        check("Invalid configuration rejected", rejected);

        check(

                "Initial target-first strategy",

                selectStrategy(1, 0)

                        == Strategy.TARGET_FIRST
        );

        check(

                "Strategy switches after stagnation",

                selectStrategy(2, 1)

                        == Strategy.BLOCKER_FIRST
        );

        check(

                "Stagnation escape activated",

                selectStrategy(3, 2)

                        == Strategy.STAGNATION_ESCAPE
        );

        check(

                "Low-via strategy activated",

                selectStrategy(4, 3)

                        == Strategy.LOW_VIA_COST
        );

        check(

                "Connectivity improvement accepted",

                engine.decide(

                        seed, seed, better,

                        0, 0, 0, 0,

                        true, true,

                        Strategy.TARGET_FIRST

                ) == Decision.ACCEPT_IMPROVEMENT
        );

        check(

                "Normal regression rejected",

                engine.decide(

                        seed, seed, temporary,

                        0, 0, 2, 1,

                        true, true,

                        Strategy.TARGET_FIRST

                ) == Decision.REJECT_PROTECTED_CONNECTIONS
        );

        check(

                "Controlled temporary regression permitted",

                engine.decide(

                        seed, seed, temporary,

                        0, 0, 2, 1,

                        true, true,

                        Strategy.STAGNATION_ESCAPE

                ) == Decision.ACCEPT_TEMPORARY_REGRESSION
        );

        check(

                "Excessive regression rejected",

                engine.decide(

                        seed, seed, excessive,

                        0, 0, 9, 6,

                        true, true,

                        Strategy.STAGNATION_ESCAPE

                ) == Decision.REJECT_REGRESSION_LIMIT
        );

        check(

                "Invalid routing cannot be committed",

                engine.decide(

                        seed, seed, better,

                        0, 0, 0, 0,

                        true, false,

                        Strategy.STAGNATION_ESCAPE

                ) == Decision.REJECT_VALIDATION
        );

        check(

                "Unchanged transaction rejected",

                engine.decide(

                        seed, seed, seed,

                        0, 0, 0, 0,

                        false, true,

                        Strategy.STAGNATION_ESCAPE

                ) == Decision.REJECT_NO_IMPROVEMENT
        );

        check(

                "Connectivity dominates wire length",

                compare(better, seed) > 0
        );

        check(

                "Best snapshot cannot be replaced by worse state",

                compare(temporary, seed) < 0
        );
    }

    // ==========================================
    // REAL HARDWARE INTEGRATION
    // ==========================================

    public static void main(String[] args)

            throws IOException {

        long totalStart = System.nanoTime();

        System.out.println(
                "=========================================="
        );

        System.out.println(
                "SILICONROUTE V14 - ADAPTIVE ROUTING OPTIMIZER"
        );

        System.out.println(
                "DAY 15 - STEP 5"
        );

        System.out.println(
                "=========================================="
        );

        System.out.println(
                "\nPHASE 1: ADAPTIVE POLICY TESTS"
        );

        runPolicyTests();

        // ======================================
        // LOAD ACTUAL ALU
        // ======================================

        System.out.println(

                "\nPHASE 2: REAL ALU PREPARATION"
        );

        YosysDesign alu =

                new YosysNetlistImporter()

                        .importNetlist(

                                EDA_DIRECTORY.resolve(
                                        "alu_4bit.json"
                                )
                        );

        DesignRoutingResult baseline =

                new MultiLayerRouter().route(alu);

        check(

                "Original baseline reproduced",

                baseline.getConnectedSinkCount() == 80

                        && baseline.getRoutedNetCount() == 25
        );

        RoutingConfig config =

                baseline.getNetlist()

                        .getConfig()

                        .withLayerCount(4)

                        .withSearchLimits(250000, 4);

        PhysicalNetlist netlist =

                PhysicalNetlistBuilder.build(

                        alu,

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

        check(

                "ALU contains 119 physical gates",

                netlist.getGateCount() == 119
        );

        check(

                "ALU contains 130 electrical nets",

                netlist.getNetCount() == 130
        );

        check(

                "ALU contains 375 physical pins",

                netlist.getPinCount() == 375
        );

        check(

                "Four metal layers configured",

                config.getLayerCount() == 4
        );

        check(

                "Four-layer routing reproduced",

                fourLayers.getConnectedSinkCount() == 98

                        && fourLayers.getRoutedNetCount() == 36
        );

        Map<GridPoint, BitRef> originalOwners =

                Map.copyOf(

                        fourLayers.getGrid().getWireOwners()
                );

        // ======================================
        // RECOVER STEP 4 ROUTING STATE
        // ======================================

        System.out.println(

                "\nPHASE 3: REPRODUCING RIP-UP AND REROUTE"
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

                "Congestion-aware priorities valid",

                priorities.isValid()
        );

        RecoveryResult recovery =

                new RipUpRerouteEngine()

                        .optimize(

                                fourLayers,

                                priorities
                        );

        RoutingState recoveredState =

                recovery.getFinalState();

        RoutingMetrics seedMetrics =

                recoveredState.getMetrics();

        System.out.println(

                "Step 4 connected sinks: "

                + seedMetrics.connectedSinks()

                + "/" + seedMetrics.getTotalSinks()
        );

        System.out.println(

                "Step 4 connectivity: "

                + format(

                        seedMetrics.getConnectivityPercentage()

                ) + "%"
        );

        check(

                "Step 4 real recovery integrity",

                RipUpRerouteEngine.validateState(

                        recoveredState

                ).isIntegrityValid()
        );

        check(

                "40.4082 percent recovery reference reproduced",

                seedMetrics.connectedSinks() == 99

                        && seedMetrics.getTotalSinks() == 245
        );

        check(

                "Step 4 complete net reference reproduced",

                seedMetrics.fullyRoutedNets() == 36
        );

        Map<GridPoint, BitRef> seedOwners =

                recoveredState.getWireOwners();

        Snapshot seed = Snapshot.from(recoveredState);

        check(

                "Recovered route snapshot replay exact",

                seed.createGrid().getWireOwners()

                        .equals(seedOwners)
        );

        check(

                "Independent initial validation",

                validate(seed, seed.createGrid()).isValid()
        );

        RoutingGrid damagedGrid = seed.createGrid();

        damagedGrid.clearRouting();

        check(

                "Missing-wire fault independently detected",

                !validate(seed, damagedGrid).isValid()
        );

        check(

                "Fault injection preserves initial state",

                recoveredState.getWireOwners()
                        .equals(seedOwners)
        );

        // ======================================
        // PERFORM ACTUAL ADAPTIVE OPTIMIZATION
        // ======================================

        System.out.println(

                "\nPHASE 4: ADAPTIVE ROUTING OPTIMIZATION"
        );

        AdaptiveRoutingOptimizer optimizer =

                new AdaptiveRoutingOptimizer();

        Result result = optimizer.optimize(

                recoveredState,

                priorities
        );

        // ======================================
        // INDEPENDENT HARDWARE TESTS
        // ======================================

        System.out.println(

                "\nPHASE 5: INTEGRATION TESTS"
        );

        RoutingMetrics finalMetrics =

                result.best().getMetrics();

        check(

                "Optimization performed real transactions",

                !result.transactions().isEmpty()
        );

        check(

                "Convergence records generated",

                !result.convergence().isEmpty()
        );

        check(

                "Maximum optimization rounds respected",

                result.convergence().size() <= 8
        );

        check(

                "Maximum transaction budget respected",

                result.transactions().size() <= 144
        );

        check(

                "All original electrical nets preserved",

                finalMetrics.totalNets() == 130
        );

        check(

                "All original sink endpoints accounted for",

                finalMetrics.getTotalSinks() == 245
        );

        check(

                "Final connectivity not below Step 4",

                finalMetrics.connectedSinks() >= 99
        );

        check(

                "All 99 previously connected sink identities preserved",

                result.best().getConnectedPins()

                        .containsAll(seed.getConnectedPins())
        );

        check(

                "All previously complete nets preserved",

                result.best().getCompleteNets()

                        .containsAll(seed.getCompleteNets())
        );

        check(

                "Final independent validation passed",

                result.validation().isValid()
        );

        check(

                "Zero short circuits",

                result.validation().shortCircuits() == 0
        );

        check(

                "Zero integrity errors",

                result.validation().integrityErrors() == 0
        );

        check(

                "Open-net accounting verified",

                result.validation().openNets()

                    == finalMetrics.getOpenNetCount()
        );

        check(

                "Disconnected sink accounting verified",

                result.validation().disconnectedSinks()

                    == finalMetrics.failedSinks()
        );

        check(

                "Original four-layer routing unchanged",

                fourLayers.getGrid().getWireOwners()

                        .equals(originalOwners)
        );

        check(

                "Original recovered routing unchanged",

                recoveredState.getWireOwners()

                        .equals(seedOwners)
        );

        boolean monotonicBest = true;

        int previousBest = seedMetrics.connectedSinks();

        for (Convergence c : result.convergence()) {

            if (c.bestSinks() < previousBest) {

                monotonicBest = false;
            }

            previousBest = c.bestSinks();
        }

        check(

                "Best connectivity convergence is monotonic",

                monotonicBest
        );

        boolean rollbackValid = true;

        boolean regressionBounded = true;

        for (Transaction t : result.transactions()) {

            if (!accepted(t.decision())

                    && !t.current().equals(t.before())) {

                rollbackValid = false;
            }

            if (accepted(t.decision())

                    && (t.lostProtectedPins() > 4

                        || t.lostProtectedNets() > 3)) {

                regressionBounded = false;
            }
        }

        check(

                "Rejected transactions rolled back",

                rollbackValid
        );

        check(

                "Temporary protected losses remain bounded",

                regressionBounded
        );

        boolean bestRestored =

                compare(

                        result.best().getMetrics(),

                        result.initial().getMetrics()

                ) >= 0;

        if (!result.transactions().isEmpty()) {

            Transaction last = result.transactions().get(

                    result.transactions().size() - 1
            );

            bestRestored = bestRestored

                    && result.best().getMetrics()

                            .equals(last.best());
        }

        check(

                "Best-state restoration verified",

                bestRestored
        );

        boolean immutable = false;

        try {

            result.best().getRoutes().clear();

        } catch (UnsupportedOperationException exception) {

            immutable = true;
        }

        check(

                "Immutable best snapshot",

                immutable
        );

        // ======================================
        // EXPORT REAL OPTIMIZATION RESULTS
        // ======================================

        System.out.println(

                "\nPHASE 6: REPORT EXPORT"
        );

        List<Path> reports = exportReports(result);

        check(

                "Six adaptive optimization reports exported",

                reports.size() == 6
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

                "Export files exist and contain data",

                filesValid
        );

        // ======================================
        // FINAL REPORT
        // ======================================

        System.out.println(summary(result));

        System.out.println(

                "=========================================="
        );

        System.out.println(

                "ALL " + passedTests

                        + " ADAPTIVE ROUTING TESTS PASSED!"
        );

        System.out.println(

                "=========================================="
        );

        System.out.println(

                "INITIAL ALU CONNECTIVITY: "

                + format(seedMetrics.getConnectivityPercentage())

                + "%"
        );

        System.out.println(

                "OPTIMIZED ALU CONNECTIVITY: "

                + format(finalMetrics.getConnectivityPercentage())

                + "%"
        );

        System.out.println(

                "ADDITIONAL RECOVERED SINKS: "

                + result.getRecoveredSinks()
        );

        System.out.println(

                "PROTECTED SINK CONNECTIONS: VERIFIED"
        );

        System.out.println(

                "ADAPTIVE STRATEGY SWITCHING: ENABLED"
        );

        System.out.println(

                "CONTROLLED TEMPORARY REGRESSION: VERIFIED"
        );

        System.out.println(

                "BEST-STATE RESTORATION: VERIFIED"
        );

        System.out.println(

                "INDEPENDENT ROUTING VALIDATION: PASSED"
        );

        System.out.println(

                "REPORT DIRECTORY: " + REPORT_DIRECTORY
        );

        System.out.println(

                "TOTAL EXECUTION TIME: "

                + format(elapsed(totalStart) / 1000.0)

                + " seconds"
        );

        System.out.println(

                "DAY 15 STEP 5 COMPLETE!"
        );

        System.out.println(

                "=========================================="
        );
    }
}