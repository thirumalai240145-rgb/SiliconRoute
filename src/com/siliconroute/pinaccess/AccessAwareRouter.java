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
import com.siliconroute.pinaccess.PinEscapePlanner.PlanningResult;

import com.siliconroute.pinaccess.AccessAwareNetlistBuilder.AccessNetlist;
import com.siliconroute.pinaccess.AccessAwareNetlistBuilder.Audit;
import com.siliconroute.pinaccess.AccessAwareNetlistBuilder.Policy;

public final class AccessAwareRouter {

    private static final Path EDA = Path.of(

            System.getProperty("user.home"),

            "Documents",

            "SiliconRoute_EDA"
    );

    private static final Path JOINT =

            EDA.resolve("joint_optimization_reports");

    private static final Path OUTPUT =

            EDA.resolve("access_routing_reports");

    private static int passedTests;

    // ==========================================
    // ROUTING OPTIONS
    // ==========================================

    public record Options(

            int maximumExpandedNodes,

            int planarCost,

            int viaCost,

            int overCellPenalty,

            int hintDiscount
    ) {

        public Options {

            if (maximumExpandedNodes < 1

                    || planarCost < 1

                    || viaCost < 1

                    || overCellPenalty < 0

                    || hintDiscount < 0) {

                throw new IllegalArgumentException(

                        "Invalid access routing options"
                );
            }
        }

        public static Options defaults() {

            return new Options(

                    25000,

                    10,

                    30,

                    2,

                    2
            );
        }
    }

    // ==========================================
    // ROUTING PRIORITY STRATEGIES
    // ==========================================

    public enum Strategy {

        SHORTEST_FIRST,

        LONGEST_FIRST,

        HIGH_FANOUT_FIRST,

        ESCAPE_AWARE_FIRST
    }

    public enum SearchStatus {

        FOUND,

        NO_PATH,

        SEARCH_LIMIT
    }

    public enum AttemptStatus {

        ADDED,

        ALREADY_CONNECTED,

        NO_PATH,

        SEARCH_LIMIT,

        REJECTED
    }

    // ==========================================
    // GRID POINT ORDERING
    // ==========================================

    private static final Comparator<GridPoint> POINT_ORDER =

            Comparator.comparingInt(GridPoint::layer)

                    .thenComparingInt(GridPoint::y)

                    .thenComparingInt(GridPoint::x);

    // ==========================================
    // SHORTEST PATH SEARCH NODE
    // ==========================================

    private record SearchNode(

            GridPoint point,

            long cost
    ) {
    }

    // ==========================================
    // PATH SEARCH RESULT
    // ==========================================

    public record SearchResult(

            SearchStatus status,

            List<GridPoint> path,

            long cost,

            int expandedNodes
    ) {

        public SearchResult {

            path = List.copyOf(path);
        }

        public boolean found() {

            return status == SearchStatus.FOUND;
        }
    }

    // ==========================================
    // ROUTING TARGET
    // ==========================================

    private record Target(

            RoutingNet net,

            RoutingPin sink,

            long estimatedDistance,

            long availableHints,

            int totalHints
    ) {
    }

    // ==========================================
    // ROUTING TRANSACTION RECORD
    // ==========================================

    public record Attempt(

            BitRef bit,

            String netName,

            PinKey sink,

            AttemptStatus status,

            int pathMoves,

            int pathVias,

            int expandedNodes,

            long pathCost,

            int connectedBefore,

            int connectedAfter,

            String reason
    ) {

        public int gainedSinks() {

            return connectedAfter - connectedBefore;
        }
    }

    // ==========================================
    // IMMUTABLE ROUTING RUN
    // ==========================================

    public record Run(

            AccessNetlist access,

            Strategy strategy,

            Options options,

            Audit initialAudit,

            Audit finalAudit,

            Map<BitRef, List<List<GridPoint>>> paths,

            Set<PinKey> initiallyReachableFailures,

            List<Attempt> attempts,

            double elapsedMilliseconds
    ) {

        public Run {

            paths =

                    AccessAwareNetlistBuilder.copyPaths(

                            paths
                    );

            initiallyReachableFailures =

                    Set.copyOf(initiallyReachableFailures);

            attempts = List.copyOf(attempts);
        }

        public Policy policy() {

            return access.getPolicy();
        }

        public int recoveredSinks() {

            return finalAudit.connectedSinks()

                    - initialAudit.connectedSinks();
        }

        public double connectivityGain() {

            return finalAudit.connectivity()

                    - initialAudit.connectivity();
        }

        public long expandedNodes() {

            return attempts.stream()

                    .mapToLong(Attempt::expandedNodes)

                    .sum();
        }

        public long count(

                AttemptStatus status
        ) {

            return attempts.stream()

                    .filter(attempt ->

                            attempt.status() == status)

                    .count();
        }

        public int initialReachabilityUpperBound() {

            return initialAudit.connectedSinks()

                    + initiallyReachableFailures.size();
        }

        public int initiallyUnreachableFailures() {

            return initialAudit.disconnectedSinks()

                    - initiallyReachableFailures.size();
        }
    }

    // ==========================================
    // COMPLETE HARDWARE FIXTURE
    // ==========================================

    public record Fixture(

            PhysicalNetlist netlist,

            RoutingGrid referenceGrid,

            PinAccessAnalyzer.Result analysis,

            PlanningResult escapes,

            RoutingResourcePlanner.Result resources,

            List<AccessNetlist> models
    ) {

        public Fixture {

            models = List.copyOf(models);
        }
    }

    // ==========================================
    // BENCHMARK RESULT
    // ==========================================

    public record Benchmark(

            List<Run> runs,

            List<Run> bestPerPolicy,

            Run best
    ) {

        public Benchmark {

            runs = List.copyOf(runs);

            bestPerPolicy =

                    List.copyOf(bestPerPolicy);
        }
    }

    // ==========================================
    // GRAPH UTILITIES
    // ==========================================

    private static long distance(

            GridPoint a,

            GridPoint b
    ) {

        return Math.abs((long) a.x() - b.x())

                + Math.abs((long) a.y() - b.y())

                + Math.abs((long) a.layer() - b.layer());
    }

    private static int countVias(

            List<GridPoint> path
    ) {

        int vias = 0;

        for (int i = 1;

                i < path.size();

                i++) {

            if (path.get(i).layer()

                    != path.get(i - 1).layer()) {

                vias++;
            }
        }

        return vias;
    }

    private static Set<GridPoint> routeTree(

            RoutingNet net,

            Map<BitRef, List<List<GridPoint>>> paths
    ) {

        Set<GridPoint> tree =

                new LinkedHashSet<>();

        tree.add(

                net.getPrimaryDriver()

                .orElseThrow()

                .getLocation()
        );

        for (List<GridPoint> path :

                paths.getOrDefault(

                        net.getBit(),

                        List.of()
                )) {

            tree.addAll(path);
        }

        return tree;
    }

    // ==========================================
    // ADAPTIVE MOVEMENT COST
    // ==========================================

    private static long moveCost(

            AccessNetlist access,

            GridPoint from,

            GridPoint to,

            Set<GridPoint> hints,

            Options options
    ) {

        long cost =

                from.layer() == to.layer()

                ? options.planarCost()

                : options.viaCost();

        if (access.getRelaxedNodes()

                .contains(to)) {

            cost += options.overCellPenalty();
        }

        if (hints.contains(to)) {

            cost -= options.hintDiscount();
        }

        return Math.max(1L, cost);
    }

    // ==========================================
    // DIJKSTRA SEARCH
    // ==========================================

    public static SearchResult searchPath(

            AccessNetlist access,

            BitRef bit,

            GridPoint sink,

            Set<GridPoint> tree,

            Map<GridPoint, BitRef> owners,

            Set<GridPoint> hints,

            Options options
    ) {

        if (tree.isEmpty()

                || !access.canTraverse(

                        sink,

                        bit,

                        owners)) {

            return new SearchResult(

                    SearchStatus.NO_PATH,

                    List.of(),

                    0,

                    0
            );
        }

        Comparator<SearchNode> order =

                Comparator.comparingLong(SearchNode::cost)

                .thenComparing(

                        SearchNode::point,

                        POINT_ORDER
                );

        PriorityQueue<SearchNode> queue =

                new PriorityQueue<>(order);

        Map<GridPoint, Long> distances =

                new HashMap<>();

        Map<GridPoint, GridPoint> parents =

                new HashMap<>();

        distances.put(sink, 0L);

        queue.add(new SearchNode(sink, 0L));

        int expanded = 0;

        while (!queue.isEmpty()) {

            SearchNode current = queue.poll();

            GridPoint point = current.point();

            long bestKnown =

                    distances.getOrDefault(

                            point,

                            Long.MAX_VALUE
                    );

            if (current.cost() != bestKnown) {

                continue;
            }

            if (expanded >=

                    options.maximumExpandedNodes()) {

                return new SearchResult(

                        SearchStatus.SEARCH_LIMIT,

                        List.of(),

                        0,

                        expanded
                );
            }

            expanded++;

            // Search starts at the sink and stops
            // at any existing source-tree node.

            if (tree.contains(point)) {

                List<GridPoint> path =

                        new ArrayList<>();

                GridPoint cursor = point;

                while (cursor != null) {

                    path.add(cursor);

                    cursor = parents.get(cursor);
                }

                return new SearchResult(

                        SearchStatus.FOUND,

                        path,

                        current.cost(),

                        expanded
                );
            }

            for (GridPoint target :

                    access.getNeighbors(

                            point,

                            bit,

                            owners)) {

                long newCost =

                        current.cost()

                        + moveCost(

                                access,

                                point,

                                target,

                                hints,

                                options
                        );

                long previousCost =

                        distances.getOrDefault(

                                target,

                                Long.MAX_VALUE
                        );

                if (newCost < previousCost) {

                    distances.put(

                            target,

                            newCost
                    );

                    parents.put(

                            target,

                            point
                    );

                    queue.add(

                            new SearchNode(

                                    target,

                                    newCost
                            )
                    );
                }
            }
        }

        return new SearchResult(

                SearchStatus.NO_PATH,

                List.of(),

                0,

                expanded
        );
    }

    // ==========================================
    // ESCAPE HINT INTEGRATION
    // ==========================================

    private static Set<GridPoint> collectHints(

            AccessNetlist access,

            RoutingNet net,

            RoutingPin sink,

            Strategy strategy
    ) {

        if (strategy !=

                Strategy.ESCAPE_AWARE_FIRST) {

            return Set.of();
        }

        Set<GridPoint> hints =

                new LinkedHashSet<>();

        PinKey driver =

                net.getPrimaryDriver()

                .orElseThrow()

                .getKey();

        for (PinKey key :

                List.of(driver, sink.getKey())) {

            EscapeCandidate strict =

                    access.getStrictHints().get(key);

            if (strict != null) {

                hints.addAll(strict.path());
            }

            EscapeCandidate conditional =

                    access.getConditionalHints().get(key);

            if (conditional != null) {

                hints.addAll(conditional.path());
            }

            for (EscapeCandidate candidate :

                    access.getEscapeHints(key)) {

                if (candidate.immediatelyAvailable()) {

                    hints.addAll(candidate.path());
                }
            }
        }

        return hints;
    }

    // ==========================================
    // INITIAL TARGET REACHABILITY
    // ==========================================

    private static List<Target> collectTargets(

            AccessNetlist access,

            Audit initial,

            Map<BitRef, List<List<GridPoint>>> paths,

            Strategy strategy
    ) {

        List<Target> targets =

                new ArrayList<>();

        for (RoutingNet net :

                access.getNetlist().getNets()) {

            if (!net.isRoutable()) {

                continue;
            }

            boolean hasFailedSink =

                    net.getSinks()

                    .stream()

                    .anyMatch(sink ->

                            !initial.connectedPins()

                            .contains(sink.getKey())
                    );

            if (!hasFailedSink) {

                continue;
            }

            GridPoint driver =

                    net.getPrimaryDriver()

                    .orElseThrow()

                    .getLocation();

            Set<GridPoint> reachable =

                    AccessAwareNetlistBuilder.searchReachable(

                            access,

                            driver,

                            net.getBit(),

                            initial.owners()
                    );

            Set<GridPoint> tree =

                    routeTree(net, paths);

            for (RoutingPin sink :

                    net.getSinks()) {

                if (initial.connectedPins()

                        .contains(sink.getKey())

                        || !reachable.contains(

                                sink.getLocation())) {

                    continue;
                }

                long estimatedDistance =

                        Long.MAX_VALUE;

                for (GridPoint point : tree) {

                    estimatedDistance = Math.min(

                            estimatedDistance,

                            distance(

                                    point,

                                    sink.getLocation()
                            )
                    );
                }

                List<EscapeCandidate> hints =

                        access.getEscapeHints(

                                sink.getKey()
                        );

                long availableHints =

                        hints.stream()

                        .filter(

                                EscapeCandidate::immediatelyAvailable
                        )

                        .count();

                targets.add(

                        new Target(

                                net,

                                sink,

                                estimatedDistance,

                                availableHints,

                                hints.size()
                        )
                );
            }
        }

        Comparator<Target> comparator =

                switch (strategy) {

                    case SHORTEST_FIRST ->

                            Comparator.comparingLong(

                                    Target::estimatedDistance
                            );

                    case LONGEST_FIRST ->

                            Comparator.comparingLong(

                                    Target::estimatedDistance

                            ).reversed();

                    case HIGH_FANOUT_FIRST ->

                            Comparator.comparingInt(

                                    (Target target) ->

                                    target.net()

                                    .getSinks()

                                    .size()

                            ).reversed()

                            .thenComparingLong(

                                    Target::estimatedDistance
                            );

                    case ESCAPE_AWARE_FIRST ->

                            Comparator.comparingLong(

                                    Target::availableHints

                            ).reversed()

                            .thenComparingInt(

                                    Target::totalHints
                            )

                            .thenComparingLong(

                                    Target::estimatedDistance
                            );
                };

        targets.sort(

                comparator

                .thenComparing(target ->

                        target.net().getName()
                )

                .thenComparing(target ->

                        target.sink()

                        .getKey()

                        .toString()
                )
        );

        return targets;
    }

    // ==========================================
    // ROUTE STATE PRESERVATION
    // ==========================================

    public static boolean preservesPaths(

            Map<BitRef, List<List<GridPoint>>> previous,

            Map<BitRef, List<List<GridPoint>>> current
    ) {

        for (var entry :

                previous.entrySet()) {

            List<List<GridPoint>> before =

                    entry.getValue();

            List<List<GridPoint>> after =

                    current.get(entry.getKey());

            if (after == null

                    || after.size() < before.size()) {

                return false;
            }

            for (int i = 0;

                    i < before.size();

                    i++) {

                if (!before.get(i)

                        .equals(after.get(i))) {

                    return false;
                }
            }
        }

        return true;
    }

    // ==========================================
    // PUBLIC ROUTER API
    // ==========================================

    public Run route(

            AccessNetlist access,

            Strategy strategy,

            Options options
    ) {

        return routeFrom(

                access,

                access.getSeedPaths(),

                strategy,

                options
        );
    }

    public Run routeFrom(

            AccessNetlist access,

            Map<BitRef, List<List<GridPoint>>> seedPaths,

            Strategy strategy,

            Options options
    ) {

        long start = System.nanoTime();

        Audit initial =

                AccessAwareNetlistBuilder.audit(

                        access,

                        seedPaths
                );

        if (!initial.isValid()) {

            throw new IllegalArgumentException(

                    "Invalid initial routing state: "

                    + initial.errors()
            );
        }

        Map<BitRef, List<List<GridPoint>>> paths =

                new LinkedHashMap<>(

                        AccessAwareNetlistBuilder.copyPaths(

                                seedPaths
                        )
                );

        Audit current = initial;

        List<Target> targets =

                collectTargets(

                        access,

                        initial,

                        paths,

                        strategy
                );

        Set<PinKey> reachableFailures =

                new LinkedHashSet<>();

        for (Target target : targets) {

            reachableFailures.add(

                    target.sink().getKey()
            );
        }

        List<Attempt> attempts =

                new ArrayList<>();

        for (Target target : targets) {

            RoutingNet net = target.net();

            RoutingPin sink = target.sink();

            int before =
                    current.connectedSinks();

            if (current.connectedPins()

                    .contains(sink.getKey())) {

                attempts.add(

                        new Attempt(

                                net.getBit(),

                                net.getName(),

                                sink.getKey(),

                                AttemptStatus.ALREADY_CONNECTED,

                                0,

                                0,

                                0,

                                0,

                                before,

                                before,

                                "Connected by an earlier route"
                        )
                );

                continue;
            }

            Set<GridPoint> tree =

                    routeTree(net, paths);

            Set<GridPoint> hints =

                    collectHints(

                            access,

                            net,

                            sink,

                            strategy
                    );

            SearchResult search =

                    searchPath(

                            access,

                            net.getBit(),

                            sink.getLocation(),

                            tree,

                            current.owners(),

                            hints,

                            options
                    );

            if (!search.found()) {

                AttemptStatus status =

                        search.status() ==

                                SearchStatus.SEARCH_LIMIT

                        ? AttemptStatus.SEARCH_LIMIT

                        : AttemptStatus.NO_PATH;

                attempts.add(

                        new Attempt(

                                net.getBit(),

                                net.getName(),

                                sink.getKey(),

                                status,

                                0,

                                0,

                                search.expandedNodes(),

                                0,

                                before,

                                before,

                                "No accepted path"
                        )
                );

                continue;
            }

            // ==================================
            // TRANSACTIONAL ROUTE INSERTION
            // ==================================

            List<List<GridPoint>> previous =

                    paths.get(net.getBit());

            List<List<GridPoint>> proposal =

                    new ArrayList<>(

                            previous == null

                            ? List.of()

                            : previous
                    );

            proposal.add(search.path());

            paths.put(

                    net.getBit(),

                    List.copyOf(proposal)
            );

            Audit tentative =

                    AccessAwareNetlistBuilder.audit(

                            access,

                            paths
                    );

            boolean accepted =

                    tentative.isValid()

                    && tentative.connectedPins()

                    .containsAll(current.connectedPins())

                    && tentative.connectedPins()

                    .contains(sink.getKey())

                    && tentative.connectedSinks() > before

                    && tentative.owners()

                    .entrySet()

                    .containsAll(

                            current.owners().entrySet()
                    );

            if (accepted) {

                current = tentative;

                attempts.add(

                        new Attempt(

                                net.getBit(),

                                net.getName(),

                                sink.getKey(),

                                AttemptStatus.ADDED,

                                search.path().size() - 1,

                                countVias(search.path()),

                                search.expandedNodes(),

                                search.cost(),

                                before,

                                current.connectedSinks(),

                                "Independent validation passed"
                        )
                );

            } else {

                // Restore the exact previous net paths.

                if (previous == null) {

                    paths.remove(net.getBit());

                } else {

                    paths.put(

                            net.getBit(),

                            previous
                    );
                }

                attempts.add(

                        new Attempt(

                                net.getBit(),

                                net.getName(),

                                sink.getKey(),

                                AttemptStatus.REJECTED,

                                search.path().size() - 1,

                                countVias(search.path()),

                                search.expandedNodes(),

                                search.cost(),

                                before,

                                before,

                                "Validation rejected; state restored"
                        )
                );
            }
        }

        Audit finalAudit =

                AccessAwareNetlistBuilder.audit(

                        access,

                        paths
                );

        if (!finalAudit.isValid()

                || !finalAudit.equals(current)

                || !preservesPaths(seedPaths, paths)) {

            throw new IllegalStateException(

                    "Final access-aware routing validation failed"
            );
        }

        double elapsed =

                (System.nanoTime() - start)

                / 1_000_000.0;

        return new Run(

                access,

                strategy,

                options,

                initial,

                finalAudit,

                paths,

                reachableFailures,

                attempts,

                elapsed
        );
    }

    // ==========================================
    // SCENARIO RANKING
    // ==========================================

    public static final Comparator<Run> RUN_ORDER =

            Comparator.comparingInt(

                    (Run run) ->

                    run.finalAudit().connectedSinks()

            ).reversed()

            .thenComparing(

                    Comparator.comparingInt(

                            (Run run) ->

                            run.finalAudit().fullyRoutedNets()

                    ).reversed()
            )

            .thenComparingLong(run ->

                    run.finalAudit().wireLength()
            )

            .thenComparingLong(run ->

                    run.finalAudit().vias()
            )

            .thenComparingInt(run ->

                    run.policy().ordinal()
            )

            .thenComparingInt(run ->

                    run.strategy().ordinal()
            );

    // ==========================================
    // REUSABLE FIXTURE CONSTRUCTION
    // ==========================================

    public static Fixture loadFixture()

            throws Exception {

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

        List<AccessNetlist> models =

                new ArrayList<>();

        for (Policy policy : Policy.values()) {

            models.add(

                    builder.build(

                            selected,

                            grid,

                            escapes,

                            resources,

                            policy
                    )
            );
        }

        return new Fixture(

                selected,

                grid,

                analysis,

                escapes,

                resources,

                models
        );
    }

    // ==========================================
    // COMPLETE ROUTING BENCHMARK
    // ==========================================

    public static Benchmark runBenchmark(

            Fixture fixture,

            Options options
    ) {

        AccessAwareRouter router =

                new AccessAwareRouter();

        List<Run> runs =

                new ArrayList<>();

        List<Run> bestPerPolicy =

                new ArrayList<>();

        for (AccessNetlist access :

                fixture.models()) {

            List<Run> policyRuns =

                    new ArrayList<>();

            for (Strategy strategy :

                    Strategy.values()) {

                Run run =

                        router.route(

                                access,

                                strategy,

                                options
                        );

                runs.add(run);

                policyRuns.add(run);

                System.out.printf(

                        Locale.US,

                        "%-22s | %-20s | Sinks=%3d"

                        + " | Gain=%2d | %.4f%%"

                        + " | %.3f ms%n",

                        run.policy(),

                        run.strategy(),

                        run.finalAudit()

                        .connectedSinks(),

                        run.recoveredSinks(),

                        run.finalAudit()

                        .connectivity(),

                        run.elapsedMilliseconds()
                );
            }

            bestPerPolicy.add(

                    policyRuns.stream()

                    .min(RUN_ORDER)

                    .orElseThrow()
            );
        }

        Run best =

                runs.stream()

                .min(RUN_ORDER)

                .orElseThrow();

        return new Benchmark(

                runs,

                bestPerPolicy,

                best
        );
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

    private static String benchmarkRow(Run run) {

        return csv(

                run.policy(),

                run.strategy(),

                run.access().nodeCount(),

                run.initialAudit().connectedSinks(),

                run.initiallyReachableFailures().size(),

                run.initialReachabilityUpperBound(),

                run.finalAudit().connectedSinks(),

                run.finalAudit().disconnectedSinks(),

                run.recoveredSinks(),

                run.finalAudit().connectivity(),

                run.finalAudit().fullyRoutedNets(),

                run.finalAudit().openNets(),

                run.finalAudit().wireLength(),

                run.finalAudit().vias(),

                run.finalAudit().overCellWireNodes(),

                run.finalAudit().shortCircuits(),

                run.finalAudit().errors().size(),

                run.expandedNodes(),

                run.elapsedMilliseconds()
        );
    }

    private static final String BENCHMARK_HEADER =

            "Policy,Strategy,Available_Nodes,Initial_Connected,"

            + "Initially_Reachable_Failures,Reachability_Upper_Bound,"

            + "Final_Connected,Final_Disconnected,Recovered_Sinks,"

            + "Connectivity,Complete_Nets,Open_Nets,Wire_Length,"

            + "Vias,Overcell_Wire_Nodes,Shorts,Integrity_Errors,"

            + "Expanded_Nodes,Elapsed_ms";

    // ==========================================
    // SUMMARY REPORT
    // ==========================================

    public static String createSummary(

            Benchmark benchmark
    ) {

        Run best = benchmark.best();

        Audit initial = best.initialAudit();

        Audit result = best.finalAudit();

        StringBuilder report =

                new StringBuilder();

        report.append(

                "==========================================\n"

                + "SILICONROUTE V16 - ACCESS-AWARE ROUTER\n"

                + "==========================================\n\n"
        );

        report.append("Module: ")

                .append(

                        best.access()

                        .getNetlist()

                        .getModuleName()
                )

                .append('\n');

        report.append("Routing scenarios evaluated: ")

                .append(benchmark.runs().size())

                .append('\n');

        report.append("Selected geometry policy: ")

                .append(best.policy())

                .append('\n');

        report.append("Selected priority strategy: ")

                .append(best.strategy())

                .append("\n\n");

        report.append("BEST RESULT PER GEOMETRY POLICY\n");

        report.append(

                "------------------------------------------\n"
        );

        for (Run run : benchmark.bestPerPolicy()) {

            report.append(

                    String.format(

                            Locale.US,

                            "%-24s | Sinks=%d | Gain=%d"

                            + " | %.4f%%%n",

                            run.policy(),

                            run.finalAudit()

                            .connectedSinks(),

                            run.recoveredSinks(),

                            run.finalAudit()

                            .connectivity()
                    )
            );
        }

        report.append("\nACTUAL ROUTING IMPROVEMENT\n");

        report.append(

                "------------------------------------------\n"
        );

        report.append("Total sink endpoints: ")

                .append(result.totalSinks())

                .append('\n');

        report.append("Initial connected sinks: ")

                .append(initial.connectedSinks())

                .append('\n');

        report.append("Final connected sinks: ")

                .append(result.connectedSinks())

                .append('\n');

        report.append("Recovered sinks: ")

                .append(best.recoveredSinks())

                .append('\n');

        report.append("Remaining failed sinks: ")

                .append(result.disconnectedSinks())

                .append('\n');

        report.append("Initial connectivity: ")

                .append(format(initial.connectivity()))

                .append("%\n");

        report.append("Final connectivity: ")

                .append(format(result.connectivity()))

                .append("%\n");

        report.append("Connectivity gain: ")

                .append(format(best.connectivityGain()))

                .append(" percentage points\n");

        report.append("Initial complete nets: ")

                .append(initial.fullyRoutedNets())

                .append('\n');

        report.append("Final complete nets: ")

                .append(result.fullyRoutedNets())

                .append('\n');

        report.append("Remaining open nets: ")

                .append(result.openNets())

                .append('\n');

        report.append("Initial reachability upper bound: ")

                .append(best.initialReachabilityUpperBound())

                .append('\n');

        report.append("Initial wire length: ")

                .append(initial.wireLength())

                .append('\n');

        report.append("Final wire length: ")

                .append(result.wireLength())

                .append('\n');

        report.append("Initial vias: ")

                .append(initial.vias())

                .append('\n');

        report.append("Final vias: ")

                .append(result.vias())

                .append('\n');

        report.append("Used over-cell routing nodes: ")

                .append(result.overCellWireNodes())

                .append("\n\n");

        report.append("TRANSACTION STATISTICS\n");

        report.append(

                "------------------------------------------\n"
        );

        for (AttemptStatus status :

                AttemptStatus.values()) {

            report.append(status)

                    .append(": ")

                    .append(best.count(status))

                    .append('\n');
        }

        report.append("Expanded search nodes: ")

                .append(best.expandedNodes())

                .append('\n');

        report.append("Elapsed milliseconds: ")

                .append(format(

                        best.elapsedMilliseconds()
                ))

                .append("\n\n");

        report.append("FINAL VALIDATION\n");

        report.append(

                "------------------------------------------\n"
        );

        report.append("Short circuits: ")

                .append(result.shortCircuits())

                .append('\n');

        report.append("Integrity errors: ")

                .append(result.errors().size())

                .append('\n');

        report.append("Independent validation: ")

                .append(

                        result.isValid()

                        ? "PASSED"

                        : "FAILED"
                )

                .append('\n');

        report.append("Original sink identities preserved: ")

                .append(

                        result.connectedPins()

                        .containsAll(initial.connectedPins())

                        ? "YES"

                        : "NO"
                )

                .append('\n');

        report.append("Routing completion: ")

                .append(

                        result.isComplete()

                        ? "COMPLETE"

                        : "INCOMPLETE"
                )

                .append('\n');

        report.append(

                "Actual experimental routing: PERFORMED\n"

                + "Original V15 routes modified: NO\n"

                + "Foreign-wire rip-up: NOT PERFORMED\n"

                + "Timing values: SINGLE RUN PER SCENARIO\n"

                + "Technology legality: NOT ESTABLISHED\n"

                + "Manufacturing sign-off: NOT PERFORMED\n"
        );

        return report.toString();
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

    public static List<Path> export(

            Benchmark benchmark

    ) throws IOException {

        Files.createDirectories(OUTPUT);

        List<Path> files =

                new ArrayList<>();

        Run best = benchmark.best();

        Path summary =

                OUTPUT.resolve(

                        "alu_access_routing_summary.txt"
                );

        Files.writeString(

                summary,

                createSummary(benchmark),

                StandardCharsets.UTF_8
        );

        files.add(summary);

        List<String> scenarios =

                new ArrayList<>();

        scenarios.add(BENCHMARK_HEADER);

        for (Run run : benchmark.runs()) {

            scenarios.add(benchmarkRow(run));
        }

        write(

                files,

                "alu_access_routing_benchmark.csv",

                scenarios
        );

        List<String> policies =

                new ArrayList<>();

        policies.add(BENCHMARK_HEADER);

        for (Run run : benchmark.bestPerPolicy()) {

            policies.add(benchmarkRow(run));
        }

        write(

                files,

                "alu_access_best_policy_comparison.csv",

                policies
        );

        List<String> attempts =

                new ArrayList<>();

        attempts.add(

                "Policy,Strategy,Bit,Net,Sink_Pin,Status,"

                + "Path_Moves,Path_Vias,Expanded_Nodes,"

                + "Path_Cost,Connected_Before,Connected_After,"

                + "Gained_Sinks,Reason"
        );

        for (Run run : benchmark.runs()) {

            for (Attempt attempt : run.attempts()) {

                attempts.add(

                        csv(

                                run.policy(),

                                run.strategy(),

                                attempt.bit(),

                                attempt.netName(),

                                attempt.sink(),

                                attempt.status(),

                                attempt.pathMoves(),

                                attempt.pathVias(),

                                attempt.expandedNodes(),

                                attempt.pathCost(),

                                attempt.connectedBefore(),

                                attempt.connectedAfter(),

                                attempt.gainedSinks(),

                                attempt.reason()
                        )
                );
            }
        }

        write(

                files,

                "alu_access_routing_attempts.csv",

                attempts
        );

        List<String> points =

                new ArrayList<>();

        points.add(

                "Policy,Bit,Path_Index,Point_Index,"

                + "X,Y,Layer,Overcell_Node,New_Path"
        );

        for (var entry : best.paths().entrySet()) {

            int seedCount =

                    best.access()

                    .getSeedPaths()

                    .getOrDefault(

                            entry.getKey(),

                            List.of()

                    ).size();

            for (int i = 0;

                    i < entry.getValue().size();

                    i++) {

                List<GridPoint> path =

                        entry.getValue().get(i);

                for (int j = 0;

                        j < path.size();

                        j++) {

                    GridPoint point = path.get(j);

                    points.add(

                            csv(

                                    best.policy(),

                                    entry.getKey(),

                                    i,

                                    j,

                                    point.x(),

                                    point.y(),

                                    point.layer(),

                                    best.access()

                                    .getRelaxedNodes()

                                    .contains(point),

                                    i >= seedCount
                            )
                    );
                }
            }
        }

        write(

                files,

                "alu_access_best_routes.csv",

                points
        );

        List<String> sinks =

                new ArrayList<>();

        sinks.add(

                "Net,Bit,Sink_Pin,Initial_Connected,"

                + "Final_Connected,Change"
        );

        for (RoutingNet net :

                best.access().getNetlist().getNets()) {

            if (!net.isRoutable()) {

                continue;
            }

            for (RoutingPin sink :

                    net.getSinks()) {

                boolean before =

                        best.initialAudit()

                        .connectedPins()

                        .contains(sink.getKey());

                boolean after =

                        best.finalAudit()

                        .connectedPins()

                        .contains(sink.getKey());

                String change =

                        before == after

                        ? "UNCHANGED"

                        : after

                        ? "RECOVERED"

                        : "LOST";

                sinks.add(

                        csv(

                                net.getName(),

                                net.getBit(),

                                sink.getKey(),

                                before,

                                after,

                                change
                        )
                );
            }
        }

        write(

                files,

                "alu_access_sink_comparison.csv",

                sinks
        );

        List<String> layers =

                new ArrayList<>();

        layers.add(

                "Layer,Available_Nodes,Initial_Wire_Nodes,"

                + "Final_Wire_Nodes,Added_Wire_Nodes,"

                + "Used_Overcell_Nodes"
        );

        for (int layer = 0;

                layer < best.access()

                .getConfig().getLayerCount();

                layer++) {

            final int currentLayer = layer;

            long initialNodes =

                    best.initialAudit()

                    .owners()

                    .keySet()

                    .stream()

                    .filter(point ->

                            point.layer() == currentLayer)

                    .count();

            long finalNodes =

                    best.finalAudit()

                    .owners()

                    .keySet()

                    .stream()

                    .filter(point ->

                            point.layer() == currentLayer)

                    .count();

            long overCell =

                    best.finalAudit()

                    .owners()

                    .keySet()

                    .stream()

                    .filter(point ->

                            point.layer() == currentLayer

                            && best.access()

                            .getRelaxedNodes()

                            .contains(point)
                    )

                    .count();

            layers.add(

                    csv(

                            layer,

                            best.access()

                            .nodeCount(layer),

                            initialNodes,

                            finalNodes,

                            finalNodes - initialNodes,

                            overCell
                    )
            );
        }

        write(

                files,

                "alu_access_routing_layer_usage.csv",

                layers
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

    private static boolean eligibleCount(

            Benchmark benchmark,

            Policy policy,

            int expected
    ) {

        return benchmark.runs()

                .stream()

                .filter(run ->

                        run.policy() == policy)

                .allMatch(run ->

                        run.initiallyReachableFailures()

                        .size() == expected);
    }

    private static boolean gainedOnlyEligible(

            Run run
    ) {

        Set<PinKey> gained =

                new HashSet<>(

                        run.finalAudit().connectedPins()
                );

        gained.removeAll(

                run.initialAudit().connectedPins()
        );

        return run.initiallyReachableFailures()

                .containsAll(gained);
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

                "SILICONROUTE V16 - ACCESS-AWARE ROUTER"
        );

        System.out.println(

                "DAY 17 - STEP 5"
        );

        System.out.println(

                "=========================================="
        );

        Path previousReport =

                EDA.resolve("access_netlist_reports")

                .resolve("alu_access_netlist_summary.txt");

        Path previousV15 =

                JOINT.resolve(

                        "alu_joint_optimization_summary.txt"
                );

        byte[] previousBytes =

                Files.readAllBytes(previousReport);

        byte[] previousV15Bytes =

                Files.readAllBytes(previousV15);

        Fixture fixture = loadFixture();

        Map<GridPoint, BitRef> originalOwners =

                Map.copyOf(

                        fixture.referenceGrid()

                        .getWireOwners()
                );

        Set<GridPoint> originalObstacles =

                Set.copyOf(

                        fixture.referenceGrid()

                        .getObstacles()
                );

        Map<BitRef, List<List<GridPoint>>> originalPaths =

                AccessAwareNetlistBuilder.snapshotPaths(

                        fixture.referenceGrid()
                );

        Options options = Options.defaults();

        System.out.println(

                "\nRUNNING 16 ACCESS-AWARE ROUTING SCENARIOS\n"
        );

        Benchmark benchmark =

                runBenchmark(

                        fixture,

                        options
                );

        Run best = benchmark.best();

        List<Run> runs = benchmark.runs();

        System.out.println(

                "\nRUNNING ROUTING INTEGRATION TESTS\n"
        );

        // TEST 01

        check(

                fixture.netlist().getGateCount() == 119

                && fixture.netlist().getNetCount() == 130

                && fixture.netlist().getPinCount() == 375,

                "Actual ALU inventory preserved"
        );

        // TEST 02

        check(

                runs.stream()

                .allMatch(run ->

                        run.initialAudit()

                        .connectedSinks() == 137

                        && run.initialAudit()

                        .disconnectedSinks() == 108

                        && run.initialAudit()

                        .fullyRoutedNets() == 48

                        && run.initialAudit()

                        .wireLength() == 3309

                        && run.initialAudit()

                        .vias() == 394),

                "Actual V15 routing reference reproduced"
        );

        // TEST 03

        check(

                fixture.resources()

                .strictPlan()

                .assignedConnections() == 14

                && fixture.resources()

                .conditionalPlan()

                .assignedConnections() == 74

                && fixture.escapes()

                .totalCandidates() == 281,

                "Previous pin and resource planning reference"
        );

        // TEST 04

        check(

                fixture.models().size() == 4

                && runs.size() == 16

                && benchmark.bestPerPolicy()

                .size() == 4,

                "Four geometry policies and four strategies"
        );

        // TEST 05

        check(

                eligibleCount(

                        benchmark,

                        Policy.BASELINE,

                        0
                ),

                "Actual baseline reachability reproduced"
        );

        // TEST 06

        check(

                eligibleCount(

                        benchmark,

                        Policy.M4_OVERCELL,

                        7
                ),

                "Actual M4 reachability reproduced"
        );

        // TEST 07

        check(

                eligibleCount(

                        benchmark,

                        Policy.M3_M4_PLANAR_ONLY,

                        10

                )

                && eligibleCount(

                        benchmark,

                        Policy.M3_M4_UPPER_VIAS,

                        10
                ),

                "Actual expanded-graph reachability reproduced"
        );

        // TEST 08

        check(

                runs.stream()

                .allMatch(run ->

                        run.finalAudit().isValid()),

                "All routing results independently valid"
        );

        // TEST 09

        check(

                runs.stream()

                .allMatch(run ->

                        AccessAwareNetlistBuilder.audit(

                                run.access(),

                                run.paths()

                        ).equals(run.finalAudit())),

                "Independent final route audit reproduced"
        );

        // TEST 10

        check(

                runs.stream()

                .allMatch(run ->

                        run.finalAudit()

                        .connectedPins()

                        .containsAll(

                                run.initialAudit()

                                .connectedPins()
                        )),

                "Original 137 connected sink identities preserved"
        );

        // TEST 11

        check(

                runs.stream()

                .allMatch(run ->

                        run.finalAudit()

                        .owners()

                        .entrySet()

                        .containsAll(

                                originalOwners.entrySet()
                        )),

                "Original wire ownership preserved"
        );

        // TEST 12

        check(

                runs.stream()

                .allMatch(run ->

                        preservesPaths(

                                originalPaths,

                                run.paths()
                        )),

                "Original route paths preserved exactly"
        );

        // TEST 13

        check(

                runs.stream()

                .allMatch(run ->

                        run.finalAudit().connectedSinks()

                        <= run.initialReachabilityUpperBound()),

                "Fixed-seed reachability bounds respected"
        );

        // TEST 14

        check(

                runs.stream()

                .allMatch(

                        AccessAwareRouter::gainedOnlyEligible
                ),

                "Recovered sinks belong to reachable target set"
        );

        // TEST 15

        check(

                runs.stream()

                .filter(run ->

                        run.policy() == Policy.BASELINE)

                .allMatch(run ->

                        run.recoveredSinks() == 0

                        && run.finalAudit()

                        .equals(run.initialAudit())),

                "Baseline routing regression control"
        );

        // TEST 16

        check(

                best.recoveredSinks() > 0,

                "Actual connectivity improvement achieved"
        );

        // TEST 17

        check(

                benchmark.bestPerPolicy()

                .stream()

                .filter(run ->

                        run.policy() != Policy.BASELINE)

                .allMatch(run ->

                        run.recoveredSinks() > 0),

                "All expanded geometry policies recover sinks"
        );

        // TEST 18

        check(

                best.finalAudit()

                .overCellWireNodes() > 0,

                "New upper-layer resources actually used"
        );

        // TEST 19

        check(

                runs.stream()

                .allMatch(run ->

                        run.attempts().size()

                        == run.initiallyReachableFailures()

                        .size()),

                "All eligible targets accounted for"
        );

        // TEST 20

        check(

                runs.stream()

                .allMatch(run ->

                        run.attempts()

                        .stream()

                        .mapToInt(Attempt::gainedSinks)

                        .sum()

                        == run.recoveredSinks()),

                "Transaction connectivity accounting"
        );

        // TEST 21

        check(

                runs.stream()

                .noneMatch(run ->

                        run.count(

                                AttemptStatus.REJECTED)

                        > 0),

                "All attempted route insertions pass validation"
        );

        // TEST 22

        check(

                runs.stream()

                .flatMap(run ->

                        run.attempts().stream())

                .allMatch(attempt ->

                        attempt.expandedNodes()

                        <= options.maximumExpandedNodes()),

                "Routing search expansion limits"
        );

        // TEST 23

        Run repeated =

                new AccessAwareRouter()

                .route(

                        best.access(),

                        best.strategy(),

                        best.options()
                );

        check(

                repeated.paths()

                .equals(best.paths())

                && repeated.attempts()

                .equals(best.attempts())

                && repeated.finalAudit()

                .equals(best.finalAudit()),

                "Deterministic best routing result"
        );

        // TEST 24

        check(

                runs.stream()

                .allMatch(run ->

                        RUN_ORDER.compare(best, run)

                        <= 0),

                "Best tested scenario selection verified"
        );

        // TEST 25

        check(

                originalOwners.equals(

                        fixture.referenceGrid()

                        .getWireOwners())

                && originalObstacles.equals(

                        fixture.referenceGrid()

                        .getObstacles())

                && originalPaths.equals(

                        AccessAwareNetlistBuilder.snapshotPaths(

                                fixture.referenceGrid()))

                && fixture.referenceGrid()

                .validateGrid().isEmpty(),

                "Original V15 routing grid unchanged"
        );

        List<Path> reports =

                export(benchmark);

        // TEST 26

        check(

                reports.size() == 7

                && reports.stream()

                .allMatch(Files::isRegularFile),

                "Seven access-aware routing reports exported"
        );

        // TEST 27

        check(

                Arrays.equals(

                        previousBytes,

                        Files.readAllBytes(previousReport))

                && Arrays.equals(

                        previousV15Bytes,

                        Files.readAllBytes(previousV15)),

                "Previous development reports preserved"
        );

        // TEST 28

        check(

                Files.readAllLines(

                        OUTPUT.resolve(

                                "alu_access_routing_benchmark.csv"

                        )

                ).size() == 17

                && Files.readAllLines(

                        OUTPUT.resolve(

                                "alu_access_best_policy_comparison.csv"

                        )

                ).size() == 5

                && Files.readAllLines(

                        OUTPUT.resolve(

                                "alu_access_sink_comparison.csv"

                        )

                ).size() == 246,

                "Complete routing benchmark CSV accounting"
        );

        System.out.println();

        System.out.println(

                createSummary(benchmark)
        );

        System.out.println(

                "=========================================="
        );

        System.out.println(

                "FINAL ACCESS-AWARE ROUTING VERIFICATION"
        );

        System.out.println(

                "=========================================="
        );

        System.out.println(

                "ALL " + passedTests

                + " ACCESS-AWARE ROUTING TESTS PASSED!"
        );

        System.out.println(

                "16 ROUTING SCENARIOS: VERIFIED"
        );

        System.out.println(

                "DIJKSTRA MULTILAYER ROUTING: VERIFIED"
        );

        System.out.println(

                "ORIGINAL 137 CONNECTED SINKS: PRESERVED"
        );

        System.out.println(

                "ADDITIONAL CONNECTED SINKS: "

                + best.recoveredSinks()
        );

        System.out.println(

                "FINAL CONNECTED SINKS: "

                + best.finalAudit().connectedSinks()
        );

        System.out.println(

                "FINAL CONNECTIVITY: "

                + format(

                        best.finalAudit().connectivity()
                )

                + "%"
        );

        System.out.println(

                "SHORT CIRCUITS: "

                + best.finalAudit().shortCircuits()
        );

        System.out.println(

                "INTEGRITY ERRORS: "

                + best.finalAudit().errors().size()
        );

        System.out.println(

                "ACTUAL EXPERIMENTAL ROUTING: PERFORMED"
        );

        System.out.println(

                "REPORTS EXPORTED: " + reports.size()
        );

        for (Path file : reports) {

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

                "ACCESS-AWARE ROUTING ENGINE READY!"
        );

        System.out.println(

                "DAY 17 STEP 5 COMPLETE!"
        );

        System.out.println(

                "NEXT: RoutingResourceOptimizer.java"
        );

        System.out.println(

                "=========================================="
        );
    }
}