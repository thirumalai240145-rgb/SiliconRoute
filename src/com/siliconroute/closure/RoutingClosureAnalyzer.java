package com.siliconroute.closure;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

import com.siliconroute.eda.YosysCell.BitRef;

import com.siliconroute.realrouting.RoutingNet;
import com.siliconroute.realrouting.RoutingPin;
import com.siliconroute.realrouting.RoutingPin.GridPoint;
import com.siliconroute.realrouting.RoutingPin.PinKey;

import com.siliconroute.pinaccess.PinAccessVisualizer;

import com.siliconroute.pinaccess.AccessAwareNetlistBuilder;
import com.siliconroute.pinaccess.AccessAwareNetlistBuilder.AccessNetlist;
import com.siliconroute.pinaccess.AccessAwareNetlistBuilder.Audit;
import com.siliconroute.pinaccess.AccessAwareNetlistBuilder.Policy;

public final class RoutingClosureAnalyzer {

    private static final Path EDA = Path.of(
            System.getProperty("user.home"),
            "Documents",
            "SiliconRoute_EDA"
    );

    private static final Path OUTPUT =
            EDA.resolve("closure_analysis_reports");

    private static int passedTests;

    // ==========================================
    // FAILURE CLASSIFICATION
    // ==========================================

    public enum FailureType {

        STATIC_TOPOLOGY_DISCONNECTED,

        BOTH_ENDPOINTS_ISOLATED,

        SOURCE_TREE_ISOLATED,

        SINK_ISOLATED,

        GLOBAL_OCCUPANCY_CONFLICT,

        AVAILABLE_BUT_UNROUTED
    }

    public enum SearchMode {

        MINIMUM_FOREIGN_HITS,

        BALANCED,

        SHORT_PATH
    }

    public enum SearchStatus {

        FOUND,

        NO_PATH,

        SEARCH_LIMIT
    }

    // ==========================================
    // ANALYSIS OPTIONS
    // ==========================================

    public record Options(

            int maximumSearchNodes,

            int planarCost,

            int viaCost,

            int balancedConflictPenalty,

            int shortPathConflictPenalty
    ) {

        public Options {

            if (maximumSearchNodes < 1
                    || planarCost < 1
                    || viaCost < 1
                    || balancedConflictPenalty < 0
                    || shortPathConflictPenalty < 0) {

                throw new IllegalArgumentException(
                        "Invalid closure analysis options");
            }
        }

        public static Options defaults() {

            return new Options(

                    12000,

                    10,

                    30,

                    65,

                    20
            );
        }
    }

    // ==========================================
    // DIAGNOSTIC ROUTE
    // ==========================================

    public record DiagnosticPath(

            SearchMode mode,

            SearchStatus status,

            List<GridPoint> path,

            Set<BitRef> blockers,

            int foreignNodeHits,

            int vias,

            long cost,

            int expandedNodes
    ) {

        public DiagnosticPath {

            path = List.copyOf(path);

            blockers = Set.copyOf(blockers);
        }

        public boolean found() {

            return status == SearchStatus.FOUND;
        }

        public int moves() {

            return Math.max(0, path.size() - 1);
        }

        public int planarMoves() {

            return moves() - vias;
        }

        public int blockerCount() {

            return blockers.size();
        }

        public boolean occupancyFree() {

            return found() && blockers.isEmpty();
        }
    }

    // ==========================================
    // REMAINING SINK PROBLEM
    // ==========================================

    public record Problem(

            BitRef bit,

            String netName,

            PinKey driver,

            PinKey sink,

            GridPoint sinkLocation,

            int sourceTreeNodes,

            int sourceStaticExits,

            int sourceAvailableExits,

            int sinkStaticExits,

            int sinkAvailableExits,

            boolean staticReachable,

            boolean occupiedReachable,

            FailureType type,

            List<DiagnosticPath> alternatives
    ) {

        public Problem {

            alternatives =
                    List.copyOf(alternatives);
        }

        public Optional<DiagnosticPath> preferred() {

            return alternatives.stream()

                    .filter(DiagnosticPath::found)

                    .min(PATH_ORDER);
        }

        public Set<BitRef> preferredBlockers() {

            return preferred()

                    .map(DiagnosticPath::blockers)

                    .orElse(Set.of());
        }
    }

    // ==========================================
    // BLOCKER RANKING
    // ==========================================

    public record Blocker(

            BitRef bit,

            String netName,

            int affectedSinks,

            int affectedNets,

            int foreignNodeHits,

            int existingConnectedSinks
    ) {
    }

    private static final class BlockerAccumulator {

        private final BitRef bit;

        private final Set<PinKey> sinks =
                new HashSet<>();

        private final Set<BitRef> affectedBits =
                new HashSet<>();

        private int hits;

        private BlockerAccumulator(BitRef bit) {

            this.bit = bit;
        }
    }

    // ==========================================
    // LAYER CONFLICT ANALYSIS
    // ==========================================

    public record LayerAnalysis(

            int layer,

            long availableNodes,

            long occupiedNodes,

            long unownedNodes,

            long overCellNodesUsed,

            long diagnosticForeignHits
    ) {

        public double utilization() {

            return availableNodes == 0

                    ? 0.0

                    : 100.0 * occupiedNodes
                    / availableNodes;
        }
    }

    // ==========================================
    // NET RECOVERY PRIORITY
    // ==========================================

    public record NetPriority(

            BitRef bit,

            String netName,

            int failedSinks,

            int availableFailures,

            int uniqueBlockers,

            int foreignNodeHits
    ) {
    }

    // ==========================================
    // COMPLETE CLOSURE ANALYSIS
    // ==========================================

    public record Result(

            String module,

            Audit seed,

            List<Problem> problems,

            List<Blocker> blockers,

            List<LayerAnalysis> layers,

            List<NetPriority> priorities,

            Options options,

            double elapsedMilliseconds
    ) {

        public Result {

            problems = List.copyOf(problems);

            blockers = List.copyOf(blockers);

            layers = List.copyOf(layers);

            priorities = List.copyOf(priorities);
        }

        public long count(FailureType type) {

            return problems.stream()

                    .filter(problem ->
                            problem.type() == type)

                    .count();
        }

        public long failedNets() {

            return problems.stream()

                    .map(Problem::bit)

                    .distinct()

                    .count();
        }

        public long diagnosticPaths() {

            return problems.stream()

                    .flatMap(problem ->
                            problem.alternatives().stream())

                    .filter(DiagnosticPath::found)

                    .count();
        }

        public long totalPreferredForeignHits() {

            return problems.stream()

                    .map(Problem::preferred)

                    .flatMap(Optional::stream)

                    .mapToLong(
                            DiagnosticPath::foreignNodeHits)

                    .sum();
        }

        public Map<PinKey, Problem> problemIndex() {

            Map<PinKey, Problem> index =
                    new LinkedHashMap<>();

            for (Problem problem : problems) {

                index.put(
                        problem.sink(),
                        problem);
            }

            return Collections.unmodifiableMap(index);
        }
    }

    // ==========================================
    // DETERMINISTIC SEARCH ORDER
    // ==========================================

    private static final Comparator<GridPoint> POINT_ORDER =

            Comparator.comparingInt(GridPoint::layer)

                    .thenComparingInt(GridPoint::y)

                    .thenComparingInt(GridPoint::x);

    private static final Comparator<DiagnosticPath> PATH_ORDER =

            Comparator.comparingInt(

                    DiagnosticPath::blockerCount)

            .thenComparingInt(

                    DiagnosticPath::foreignNodeHits)

            .thenComparingInt(

                    DiagnosticPath::moves)

            .thenComparingInt(

                    DiagnosticPath::vias)

            .thenComparingInt(path ->

                    path.mode().ordinal());

    private record QueueNode(

            GridPoint point,

            long cost
    ) {
    }

    // ==========================================
    // SOURCE ROUTE TREE
    // ==========================================

    public static Set<GridPoint> sourceTree(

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

        return Collections.unmodifiableSet(tree);
    }

    // ==========================================
    // OUTWARD ROUTING RESOURCES
    // ==========================================

    private static int outwardExits(

            AccessNetlist access,

            BitRef bit,

            Set<GridPoint> tree,

            Map<GridPoint, BitRef> owners
    ) {

        Set<GridPoint> exits =
                new HashSet<>();

        for (GridPoint point : tree) {

            for (GridPoint next :

                    access.getNeighbors(

                            point,

                            bit,

                            owners)) {

                if (!tree.contains(next)) {

                    exits.add(next);
                }
            }
        }

        return exits.size();
    }

    // ==========================================
    // FAILURE CLASSIFICATION
    // ==========================================

    public static FailureType classify(

            boolean staticReachable,

            boolean occupiedReachable,

            int sourceAvailable,

            int sinkAvailable
    ) {

        if (!staticReachable) {

            return FailureType
                    .STATIC_TOPOLOGY_DISCONNECTED;
        }

        if (occupiedReachable) {

            return FailureType
                    .AVAILABLE_BUT_UNROUTED;
        }

        if (sourceAvailable == 0

                && sinkAvailable == 0) {

            return FailureType
                    .BOTH_ENDPOINTS_ISOLATED;
        }

        if (sourceAvailable == 0) {

            return FailureType
                    .SOURCE_TREE_ISOLATED;
        }

        if (sinkAvailable == 0) {

            return FailureType.SINK_ISOLATED;
        }

        return FailureType
                .GLOBAL_OCCUPANCY_CONFLICT;
    }

    // ==========================================
    // SEARCH COST
    // ==========================================

    private static long conflictPenalty(

            AccessNetlist access,

            SearchMode mode,

            Options options
    ) {

        return switch (mode) {

            case MINIMUM_FOREIGN_HITS ->

                    (access.nodeCount() + 1L)

                    * Math.max(

                            options.planarCost(),

                            options.viaCost()
                    ) + 1;

            case BALANCED ->

                    options.balancedConflictPenalty();

            case SHORT_PATH ->

                    options.shortPathConflictPenalty();
        };
    }

    // ==========================================
    // SOFT OCCUPANCY DIAGNOSTIC SEARCH
    // ==========================================

    public static DiagnosticPath search(

            AccessNetlist access,

            BitRef bit,

            GridPoint sink,

            Set<GridPoint> tree,

            Map<GridPoint, BitRef> owners,

            SearchMode mode,

            Options options
    ) {

        if (tree.isEmpty()

                || !access.canTraverse(sink, bit)) {

            return new DiagnosticPath(

                    mode,

                    SearchStatus.NO_PATH,

                    List.of(),

                    Set.of(),

                    0, 0, 0, 0
            );
        }

        PriorityQueue<QueueNode> queue =

                new PriorityQueue<>(

                        Comparator

                        .comparingLong(QueueNode::cost)

                        .thenComparing(

                                QueueNode::point,

                                POINT_ORDER
                        )
                );

        Map<GridPoint, Long> costs =
                new HashMap<>();

        Map<GridPoint, GridPoint> parents =
                new HashMap<>();

        long penalty =
                conflictPenalty(
                        access, mode, options);

        queue.add(new QueueNode(sink, 0));

        costs.put(sink, 0L);

        int expanded = 0;

        while (!queue.isEmpty()) {

            QueueNode current = queue.poll();

            GridPoint point = current.point();

            if (current.cost()

                    != costs.getOrDefault(

                            point,

                            Long.MAX_VALUE)) {

                continue;
            }

            if (expanded >=
                    options.maximumSearchNodes()) {

                return new DiagnosticPath(

                        mode,

                        SearchStatus.SEARCH_LIMIT,

                        List.of(),

                        Set.of(),

                        0, 0, 0,

                        expanded
                );
            }

            expanded++;

            if (tree.contains(point)) {

                List<GridPoint> path =
                        new ArrayList<>();

                GridPoint cursor = point;

                while (cursor != null) {

                    path.add(cursor);

                    cursor = parents.get(cursor);
                }

                Set<BitRef> blockers =
                        new LinkedHashSet<>();

                int hits = 0;

                int vias = 0;

                for (int i = 0;

                        i < path.size();

                        i++) {

                    GridPoint location =
                            path.get(i);

                    BitRef owner =
                            owners.get(location);

                    if (owner != null

                            && !owner.equals(bit)) {

                        blockers.add(owner);

                        hits++;
                    }

                    if (i > 0

                            && location.layer()

                            != path.get(i - 1).layer()) {

                        vias++;
                    }
                }

                return new DiagnosticPath(

                        mode,

                        SearchStatus.FOUND,

                        path,

                        blockers,

                        hits,

                        vias,

                        current.cost(),

                        expanded
                );
            }

            // Ignore foreign wires for diagnosis only.
            // Static geometry and foreign pins remain protected.

            for (GridPoint next :

                    access.getNeighbors(point, bit)) {

                long movement =

                        point.layer() == next.layer()

                        ? options.planarCost()

                        : options.viaCost();

                BitRef owner = owners.get(next);

                boolean foreign = owner != null

                        && !owner.equals(bit);

                long candidate = current.cost()

                        + movement

                        + (foreign ? penalty : 0);

                if (candidate <

                        costs.getOrDefault(

                                next,

                                Long.MAX_VALUE)) {

                    costs.put(next, candidate);

                    parents.put(next, point);

                    queue.add(

                            new QueueNode(

                                    next,

                                    candidate
                            )
                    );
                }
            }
        }

        return new DiagnosticPath(

                mode,

                SearchStatus.NO_PATH,

                List.of(),

                Set.of(),

                0, 0, 0,

                expanded
        );
    }

    // ==========================================
    // INDEPENDENT DIAGNOSTIC PATH VALIDATION
    // ==========================================

    public static boolean verifyPath(

            AccessNetlist access,

            Problem problem,

            DiagnosticPath diagnostic,

            Map<BitRef, List<List<GridPoint>>> routes,

            Map<GridPoint, BitRef> owners
    ) {

        if (!diagnostic.found()) {

            return diagnostic.path().isEmpty();
        }

        RoutingNet net = access.getNetlist()

                .getNetIndex()

                .get(problem.bit());

        if (net == null) {

            return false;
        }

        Set<GridPoint> tree =
                sourceTree(net, routes);

        List<GridPoint> path =
                diagnostic.path();

        if (path.isEmpty()

                || !tree.contains(path.get(0))

                || !path.get(path.size() - 1)
                .equals(problem.sinkLocation())

                || new HashSet<>(path).size()
                != path.size()) {

            return false;
        }

        Set<BitRef> blockers =
                new HashSet<>();

        int hits = 0;

        int vias = 0;

        for (int i = 0;

                i < path.size();

                i++) {

            GridPoint point = path.get(i);

            if (!access.canTraverse(

                    point,

                    problem.bit())) {

                return false;
            }

            BitRef owner =
                    owners.get(point);

            if (owner != null

                    && !owner.equals(problem.bit())) {

                blockers.add(owner);

                hits++;
            }

            if (i > 0) {

                GridPoint previous =
                        path.get(i - 1);

                if (!access.isLegalStep(

                        previous,

                        point)) {

                    return false;
                }

                if (previous.layer()
                        != point.layer()) {

                    vias++;
                }
            }
        }

        return blockers.equals(
                        diagnostic.blockers())

                && hits ==
                        diagnostic.foreignNodeHits()

                && vias == diagnostic.vias();
    }

    // ==========================================
    // BLOCKER IMPACT RANKING
    // ==========================================

    private static List<Blocker> rankBlockers(

            AccessNetlist access,

            Audit audit,

            List<Problem> problems
    ) {

        Map<BitRef, BlockerAccumulator> ranking =
                new LinkedHashMap<>();

        for (Problem problem : problems) {

            Optional<DiagnosticPath> preferred =
                    problem.preferred();

            if (preferred.isEmpty()) {

                continue;
            }

            for (GridPoint point :
                    preferred.get().path()) {

                BitRef owner =
                        audit.owners().get(point);

                if (owner == null

                        || owner.equals(problem.bit())) {

                    continue;
                }

                BlockerAccumulator item =
                        ranking.computeIfAbsent(

                                owner,

                                BlockerAccumulator::new
                        );

                item.sinks.add(problem.sink());

                item.affectedBits.add(problem.bit());

                item.hits++;
            }
        }

        List<Blocker> result =
                new ArrayList<>();

        for (BlockerAccumulator item :

                ranking.values()) {

            RoutingNet net = access.getNetlist()

                    .getNetIndex()

                    .get(item.bit);

            int connected = (int) net.getSinks()

                    .stream()

                    .filter(pin ->

                            audit.connectedPins()

                            .contains(pin.getKey()))

                    .count();

            result.add(new Blocker(

                    item.bit,

                    net.getName(),

                    item.sinks.size(),

                    item.affectedBits.size(),

                    item.hits,

                    connected
            ));
        }

        result.sort(

                Comparator.comparingInt(

                        Blocker::affectedSinks)

                .reversed()

                .thenComparing(

                        Comparator.comparingInt(

                                Blocker::foreignNodeHits)

                        .reversed()
                )

                .thenComparingInt(

                        Blocker::existingConnectedSinks)

                .thenComparing(

                        blocker -> blocker.bit().toString())
        );

        return List.copyOf(result);
    }

    // ==========================================
    // LAYER CONFLICT DISTRIBUTION
    // ==========================================

    private static List<LayerAnalysis> analyzeLayers(

            AccessNetlist access,

            Audit audit,

            List<Problem> problems
    ) {

        int count =
                access.getConfig().getLayerCount();

        long[] hits = new long[count];

        for (Problem problem : problems) {

            if (problem.preferred().isEmpty()) {

                continue;
            }

            for (GridPoint point :

                    problem.preferred().get().path()) {

                BitRef owner =
                        audit.owners().get(point);

                if (owner != null

                        && !owner.equals(problem.bit())) {

                    hits[point.layer()]++;
                }
            }
        }

        List<LayerAnalysis> result =
                new ArrayList<>();

        for (int layer = 0;

                layer < count;

                layer++) {

            final int currentLayer = layer;

            long available =
                    access.nodeCount(layer);

            long occupied = audit.owners()

                    .keySet()

                    .stream()

                    .filter(point ->

                            point.layer() == currentLayer)

                    .count();

            long overCell = audit.owners()

                    .keySet()

                    .stream()

                    .filter(point ->

                            point.layer() == currentLayer

                            && access.getRelaxedNodes()

                            .contains(point))

                    .count();

            result.add(new LayerAnalysis(

                    layer,

                    available,

                    occupied,

                    available - occupied,

                    overCell,

                    hits[layer]
            ));
        }

        return List.copyOf(result);
    }

    // ==========================================
    // FAILED NET RECOVERY RANKING
    // ==========================================

    private static List<NetPriority> rankNets(

            List<Problem> problems
    ) {

        Map<BitRef, List<Problem>> grouped =
                new LinkedHashMap<>();

        for (Problem problem : problems) {

            grouped.computeIfAbsent(

                    problem.bit(),

                    key -> new ArrayList<>()

            ).add(problem);
        }

        List<NetPriority> result =
                new ArrayList<>();

        for (var entry : grouped.entrySet()) {

            List<Problem> group =
                    entry.getValue();

            Set<BitRef> blockers =
                    new HashSet<>();

            int hits = 0;

            int available = 0;

            for (Problem problem : group) {

                blockers.addAll(
                        problem.preferredBlockers());

                hits += problem.preferred()

                        .map(DiagnosticPath::foreignNodeHits)

                        .orElse(0);

                if (problem.occupiedReachable()) {

                    available++;
                }
            }

            result.add(new NetPriority(

                    entry.getKey(),

                    group.get(0).netName(),

                    group.size(),

                    available,

                    blockers.size(),

                    hits
            ));
        }

        result.sort(

                Comparator.comparingInt(

                        NetPriority::availableFailures)

                .reversed()

                .thenComparing(

                        Comparator.comparingInt(

                                NetPriority::failedSinks)

                        .reversed()
                )

                .thenComparingInt(

                        NetPriority::uniqueBlockers)

                .thenComparing(

                        NetPriority::netName)
        );

        return List.copyOf(result);
    }

    // ==========================================
    // PUBLIC ANALYSIS ENGINE
    // ==========================================

    public Result analyze(

            AccessNetlist access,

            Map<BitRef, List<List<GridPoint>>> routes,

            Options options
    ) {

        long start = System.nanoTime();

        Audit audit =
                AccessAwareNetlistBuilder.audit(

                        access,

                        routes
                );

        if (!audit.isValid()) {

            throw new IllegalArgumentException(

                    "Invalid routing closure seed"
            );
        }

        List<Problem> problems =
                new ArrayList<>();

        for (RoutingNet net :

                access.getNetlist().getNets()) {

            if (!net.isRoutable()) {

                continue;
            }

            boolean failed = net.getSinks()

                    .stream()

                    .anyMatch(pin ->

                            !audit.connectedPins()

                            .contains(pin.getKey()));

            if (!failed) {

                continue;
            }

            RoutingPin driver =
                    net.getPrimaryDriver()
                    .orElseThrow();

            BitRef bit = net.getBit();

            Set<GridPoint> tree =
                    sourceTree(net, routes);

            Set<GridPoint> staticReach =

                    AccessAwareNetlistBuilder.searchReachable(

                            access,

                            driver.getLocation(),

                            bit,

                            Collections.emptyMap()
                    );

            Set<GridPoint> occupiedReach =

                    AccessAwareNetlistBuilder.searchReachable(

                            access,

                            driver.getLocation(),

                            bit,

                            audit.owners()
                    );

            int sourceStatic = outwardExits(

                    access,

                    bit,

                    tree,

                    Collections.emptyMap()
            );

            int sourceAvailable = outwardExits(

                    access,

                    bit,

                    tree,

                    audit.owners()
            );

            for (RoutingPin sink : net.getSinks()) {

                if (audit.connectedPins()

                        .contains(sink.getKey())) {

                    continue;
                }

                GridPoint location =
                        sink.getLocation();

                int sinkStatic =
                        access.getNeighbors(

                                location,

                                bit

                        ).size();

                int sinkAvailable =
                        access.getNeighbors(

                                location,

                                bit,

                                audit.owners()

                        ).size();

                boolean staticReachable =

                        staticReach.contains(location);

                boolean occupiedReachable =

                        occupiedReach.contains(location);

                List<DiagnosticPath> alternatives =
                        new ArrayList<>();

                for (SearchMode mode :

                        SearchMode.values()) {

                    alternatives.add(

                            search(

                                    access,

                                    bit,

                                    location,

                                    tree,

                                    audit.owners(),

                                    mode,

                                    options
                            )
                    );
                }

                problems.add(new Problem(

                        bit,

                        net.getName(),

                        driver.getKey(),

                        sink.getKey(),

                        location,

                        tree.size(),

                        sourceStatic,

                        sourceAvailable,

                        sinkStatic,

                        sinkAvailable,

                        staticReachable,

                        occupiedReachable,

                        classify(

                                staticReachable,

                                occupiedReachable,

                                sourceAvailable,

                                sinkAvailable
                        ),

                        alternatives
                ));
            }
        }

        problems.sort(

                Comparator.comparing(

                        Problem::netName)

                .thenComparing(problem ->

                        problem.sink().toString())
        );

        return new Result(

                access.getNetlist().getModuleName(),

                audit,

                problems,

                rankBlockers(access, audit, problems),

                analyzeLayers(access, audit, problems),

                rankNets(problems),

                options,

                (System.nanoTime() - start)

                / 1_000_000.0
        );
    }

    // ==========================================
    // FORMATTING UTILITIES
    // ==========================================

    private static String csv(Object... values) {

        StringJoiner row =
                new StringJoiner(",");

        for (Object value : values) {

            row.add(

                    "\""

                    + String.valueOf(value)

                    .replace("\"", "\"\"")

                    + "\""
            );
        }

        return row.toString();
    }

    private static String blockerList(

            Set<BitRef> blockers
    ) {

        return String.join(

                ";",

                blockers.stream()

                .map(Object::toString)

                .sorted()

                .toList()
        );
    }

    // ==========================================
    // SUMMARY REPORT
    // ==========================================

    public static String createSummary(Result result) {

        StringBuilder report =
                new StringBuilder();

        report.append(

                "==========================================\n"

                + "SILICONROUTE V17 - ROUTING CLOSURE ANALYSIS\n"

                + "==========================================\n\n"
        );

        report.append("Module: ")
                .append(result.module())
                .append('\n');

        report.append("Connected sinks: ")
                .append(result.seed().connectedSinks())
                .append('\n');

        report.append("Remaining failed sinks: ")
                .append(result.problems().size())
                .append('\n');

        report.append("Open electrical nets: ")
                .append(result.failedNets())
                .append('\n');

        report.append(String.format(

                Locale.US,

                "Actual connectivity: %.4f%%%n%n",

                result.seed().connectivity()
        ));

        report.append(

                "FAILURE CLASSIFICATION\n"

                + "------------------------------------------\n"
        );

        for (FailureType type :

                FailureType.values()) {

            report.append(type)

                    .append(": ")

                    .append(result.count(type))

                    .append('\n');
        }

        report.append(

                "\nDIAGNOSTIC SEARCH RESULTS\n"

                + "------------------------------------------\n"
        );

        report.append("Diagnostic paths found: ")

                .append(result.diagnosticPaths())

                .append('\n');

        report.append("Unique blocking nets: ")

                .append(result.blockers().size())

                .append('\n');

        report.append("Preferred-path foreign node hits: ")

                .append(result.totalPreferredForeignHits())

                .append('\n');

        report.append(

                "\nTOP BLOCKING NETS\n"

                + "------------------------------------------\n"
        );

        for (int i = 0;

                i < Math.min(10, result.blockers().size());

                i++) {

            Blocker blocker =
                    result.blockers().get(i);

            report.append(String.format(

                    "%d. %s | Failed sinks=%d"

                    + " | Affected nets=%d | Hits=%d"

                    + " | Existing connected sinks=%d%n",

                    i + 1,

                    blocker.netName(),

                    blocker.affectedSinks(),

                    blocker.affectedNets(),

                    blocker.foreignNodeHits(),

                    blocker.existingConnectedSinks()
            ));
        }

        report.append(

                "\nLAYER OCCUPANCY AND CONFLICTS\n"

                + "------------------------------------------\n"
        );

        for (LayerAnalysis layer :

                result.layers()) {

            report.append(String.format(

                    Locale.US,

                    "M%d | Capacity=%d | Occupied=%d"

                    + " | Utilization=%.2f%%"

                    + " | Conflict hits=%d%n",

                    layer.layer() + 1,

                    layer.availableNodes(),

                    layer.occupiedNodes(),

                    layer.utilization(),

                    layer.diagnosticForeignHits()
            ));
        }

        report.append(

                "\nTOP FAILED NET RECOVERY PRIORITIES\n"

                + "------------------------------------------\n"
        );

        for (int i = 0;

                i < Math.min(10, result.priorities().size());

                i++) {

            NetPriority priority =
                    result.priorities().get(i);

            report.append(String.format(

                    "%d. %s | Failed sinks=%d"

                    + " | Unique blockers=%d"

                    + " | Foreign hits=%d%n",

                    i + 1,

                    priority.netName(),

                    priority.failedSinks(),

                    priority.uniqueBlockers(),

                    priority.foreignNodeHits()
            ));
        }

        report.append(

                "\nFINAL ANALYSIS STATUS\n"

                + "------------------------------------------\n"

                + "Diagnostic paths are hypothetical.\n"

                + "Existing routes: PRESERVED\n"

                + "Foreign wire removal: NOT PERFORMED\n"

                + "New routing: NOT PERFORMED\n"

                + "Global routing optimality: NOT ESTABLISHED\n"

                + "Manufacturing sign-off: NOT PERFORMED\n"
        );

        report.append(String.format(

                Locale.US,

                "Analysis time: %.4f ms%n",

                result.elapsedMilliseconds()
        ));

        return report.toString();
    }

    // ==========================================
    // EXPORT UTILITIES
    // ==========================================

    private static void write(

            List<Path> exported,

            String filename,

            List<String> rows

    ) throws IOException {

        Path file = OUTPUT.resolve(filename);

        Files.write(

                file,

                rows,

                StandardCharsets.UTF_8
        );

        exported.add(file);
    }

    public static List<Path> export(Result result)
            throws IOException {

        Files.createDirectories(OUTPUT);

        List<Path> files =
                new ArrayList<>();

        Path summary =
                OUTPUT.resolve(

                        "alu_closure_analysis_summary.txt"
                );

        Files.writeString(

                summary,

                createSummary(result),

                StandardCharsets.UTF_8
        );

        files.add(summary);

        List<String> failures =
                new ArrayList<>();

        failures.add(

                "Net,Bit,Driver,Sink,Failure_Type,Tree_Nodes,"

                + "Source_Static_Exits,Source_Available_Exits,"

                + "Sink_Static_Exits,Sink_Available_Exits,"

                + "Static_Reachable,Occupied_Reachable,"

                + "Preferred_Blockers"
        );

        List<String> candidates =
                new ArrayList<>();

        candidates.add(

                "Net,Bit,Sink,Mode,Status,Preferred,"

                + "Moves,Vias,Blocker_Count,Blocking_Bits,"

                + "Foreign_Hits,Cost,Expanded_Nodes"
        );

        List<String> points =
                new ArrayList<>();

        points.add(

                "Bit,Sink,Mode,Point_Index,X,Y,Layer"
        );

        for (Problem problem :

                result.problems()) {

            failures.add(csv(

                    problem.netName(),

                    problem.bit(),

                    problem.driver(),

                    problem.sink(),

                    problem.type(),

                    problem.sourceTreeNodes(),

                    problem.sourceStaticExits(),

                    problem.sourceAvailableExits(),

                    problem.sinkStaticExits(),

                    problem.sinkAvailableExits(),

                    problem.staticReachable(),

                    problem.occupiedReachable(),

                    blockerList(
                            problem.preferredBlockers())
            ));

            for (DiagnosticPath path :

                    problem.alternatives()) {

                candidates.add(csv(

                        problem.netName(),

                        problem.bit(),

                        problem.sink(),

                        path.mode(),

                        path.status(),

                        problem.preferred()
                        .map(path::equals)
                        .orElse(false),

                        path.moves(),

                        path.vias(),

                        path.blockerCount(),

                        blockerList(path.blockers()),

                        path.foreignNodeHits(),

                        path.cost(),

                        path.expandedNodes()
                ));

                for (int i = 0;

                        i < path.path().size();

                        i++) {

                    GridPoint point =
                            path.path().get(i);

                    points.add(csv(

                            problem.bit(),

                            problem.sink(),

                            path.mode(),

                            i,

                            point.x(),

                            point.y(),

                            point.layer()
                    ));
                }
            }
        }

        write(

                files,

                "alu_closure_failed_sinks.csv",

                failures
        );

        write(

                files,

                "alu_closure_diagnostic_paths.csv",

                candidates
        );

        write(

                files,

                "alu_closure_path_points.csv",

                points
        );

        List<String> blockers =
                new ArrayList<>();

        blockers.add(

                "Rank,Bit,Net,Affected_Sinks,Affected_Nets,"

                + "Foreign_Node_Hits,Existing_Connected_Sinks"
        );

        for (int i = 0;

                i < result.blockers().size();

                i++) {

            Blocker blocker =
                    result.blockers().get(i);

            blockers.add(csv(

                    i + 1,

                    blocker.bit(),

                    blocker.netName(),

                    blocker.affectedSinks(),

                    blocker.affectedNets(),

                    blocker.foreignNodeHits(),

                    blocker.existingConnectedSinks()
            ));
        }

        write(

                files,

                "alu_closure_blocker_ranking.csv",

                blockers
        );

        List<String> layers =
                new ArrayList<>();

        layers.add(

                "Layer,Available_Nodes,Occupied_Nodes,"

                + "Unowned_Nodes,Utilization,"

                + "Overcell_Nodes_Used,Diagnostic_Foreign_Hits"
        );

        for (LayerAnalysis layer :

                result.layers()) {

            layers.add(csv(

                    layer.layer(),

                    layer.availableNodes(),

                    layer.occupiedNodes(),

                    layer.unownedNodes(),

                    layer.utilization(),

                    layer.overCellNodesUsed(),

                    layer.diagnosticForeignHits()
            ));
        }

        write(

                files,

                "alu_closure_layer_conflicts.csv",

                layers
        );

        List<String> priorities =
                new ArrayList<>();

        priorities.add(

                "Rank,Bit,Net,Failed_Sinks,Available_Failures,"

                + "Unique_Blockers,Foreign_Node_Hits"
        );

        for (int i = 0;

                i < result.priorities().size();

                i++) {

            NetPriority priority =
                    result.priorities().get(i);

            priorities.add(csv(

                    i + 1,

                    priority.bit(),

                    priority.netName(),

                    priority.failedSinks(),

                    priority.availableFailures(),

                    priority.uniqueBlockers(),

                    priority.foreignNodeHits()
            ));
        }

        write(

                files,

                "alu_closure_net_priorities.csv",

                priorities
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

            throw new AssertionError(

                    "TEST " + (passedTests + 1)

                    + " FAILED | " + description
            );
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

    public static void main(String[] args)
            throws Exception {

        passedTests = 0;

        System.out.println(

                "==========================================");

        System.out.println(

                "SILICONROUTE V17 - ROUTING CLOSURE ANALYZER");

        System.out.println(

                "DAY 18 - STEP 1");

        System.out.println(

                "==========================================");

        Path previous = EDA.resolve(

                "resource_optimization_reports/"

                + "alu_resource_optimization_summary.txt"
        );

        byte[] previousBytes =
                Files.readAllBytes(previous);

        PinAccessVisualizer.Data data =

                PinAccessVisualizer.loadData();

        AccessNetlist access = data.access();

        Map<BitRef, List<List<GridPoint>>> routes =

                AccessAwareNetlistBuilder.copyPaths(

                        data.afterPaths()
                );

        Map<BitRef, List<List<GridPoint>>> snapshot =

                AccessAwareNetlistBuilder.copyPaths(routes);

        Options options = Options.defaults();

        Result result =

                new RoutingClosureAnalyzer()

                .analyze(

                        access,

                        routes,

                        options
                );

        System.out.println(

                "\nRUNNING CLOSURE ANALYSIS TESTS\n"
        );

        // TEST 01

        check(

                access.getNetlist().getGateCount() == 119

                && access.getNetlist().getNetCount() == 130

                && access.getNetlist().getPinCount() == 375,

                "Actual ALU hardware inventory");

        // TEST 02

        check(

                access.getPolicy()
                == Policy.M3_M4_UPPER_VIAS

                && access.nodeCount() == 9843

                && access.relaxedNodeCount() == 2034,

                "Actual expanded routing geometry");

        // TEST 03

        check(

                result.seed().isValid()

                && result.seed().connectedSinks() == 182

                && result.seed().disconnectedSinks() == 63

                && result.seed().fullyRoutedNets() == 86

                && result.seed().wireLength() == 4333

                && result.seed().vias() == 638,

                "Actual V16 74.2857% seed verified");

        // TEST 04

        check(

                result.problems().size() == 63

                && result.problemIndex().size() == 63,

                "All 63 remaining failed sinks analyzed");

        // TEST 05

        check(

                result.failedNets() == 44,

                "All 44 open electrical nets analyzed");

        // TEST 06

        Set<PinKey> failedSinks =
                new HashSet<>();

        for (RoutingNet net :

                access.getNetlist().getNets()) {

            if (!net.isRoutable()) {

                continue;
            }

            for (RoutingPin sink : net.getSinks()) {

                if (!result.seed().connectedPins()

                        .contains(sink.getKey())) {

                    failedSinks.add(sink.getKey());
                }
            }
        }

        check(

                failedSinks.equals(

                        result.problemIndex().keySet()),

                "Precise failed sink identities verified");

        // TEST 07

        check(

                result.problems().stream()

                .allMatch(Problem::staticReachable),

                "All remaining sinks statically reachable");

        // TEST 08

        check(

                result.diagnosticPaths() == 189,

                "189 diagnostic routing alternatives found");

        // TEST 09

        boolean pathIntegrity = true;

        for (Problem problem : result.problems()) {

            for (DiagnosticPath path :

                    problem.alternatives()) {

                if (!verifyPath(

                        access,

                        problem,

                        path,

                        routes,

                        result.seed().owners())) {

                    pathIntegrity = false;
                }
            }
        }

        check(

                pathIntegrity,

                "Independent diagnostic path validation");

        // TEST 10

        boolean minimumHits = true;

        for (Problem problem : result.problems()) {

            int minimum = problem.alternatives()

                    .stream()

                    .filter(path ->

                            path.mode()

                            == SearchMode.MINIMUM_FOREIGN_HITS)

                    .findFirst()

                    .orElseThrow()

                    .foreignNodeHits();

            for (DiagnosticPath path :

                    problem.alternatives()) {

                if (minimum > path.foreignNodeHits()) {

                    minimumHits = false;
                }
            }
        }

        check(

                minimumHits,

                "Minimum foreign-node hit search verified");

        // TEST 11

        check(

                result.problems().stream()

                .allMatch(problem ->

                        problem.occupiedReachable()

                        == problem.alternatives().stream()

                        .anyMatch(

                                DiagnosticPath::occupancyFree)),

                "Occupancy reachability independently matched");

        // TEST 12

        long classified = 0;

        for (FailureType type :

                FailureType.values()) {

            classified += result.count(type);
        }

        check(

                classified == 63,

                "Complete failure classification accounting");

        // TEST 13

        check(

                classify(true, false, 0, 0)

                == FailureType.BOTH_ENDPOINTS_ISOLATED

                && classify(true, false, 0, 1)

                == FailureType.SOURCE_TREE_ISOLATED

                && classify(true, false, 1, 0)

                == FailureType.SINK_ISOLATED

                && classify(true, false, 1, 1)

                == FailureType.GLOBAL_OCCUPANCY_CONFLICT,

                "Synthetic endpoint isolation classification");

        // TEST 14

        check(

                result.problems().stream()

                .allMatch(problem ->

                        problem.occupiedReachable()

                        || !problem.preferredBlockers()

                        .isEmpty()),

                "Actual occupancy blockers diagnosed");

        // TEST 15

        check(

                result.problems().stream()

                .flatMap(problem ->

                        problem.alternatives().stream()

                        .map(path ->

                                !path.blockers()

                                .contains(problem.bit())))

                .allMatch(Boolean::booleanValue),

                "Same-net wires never classified as blockers");

        // TEST 16

        check(

                result.blockers().stream()

                .mapToLong(Blocker::foreignNodeHits)

                .sum()

                == result.totalPreferredForeignHits(),

                "Blocker impact accounting");

        // TEST 17

        check(

                result.layers().size() == 4

                && result.layers().stream()

                .mapToLong(LayerAnalysis::availableNodes)

                .sum() == 9843

                && result.layers().stream()

                .mapToLong(LayerAnalysis::overCellNodesUsed)

                .sum() == 623,

                "Actual layer capacity accounting");

        // TEST 18

        check(

                result.layers().stream()

                .mapToLong(

                        LayerAnalysis::diagnosticForeignHits)

                .sum()

                == result.totalPreferredForeignHits(),

                "Layer conflict hit accounting");

        // TEST 19

        check(

                result.priorities().size() == 44

                && result.priorities().stream()

                .mapToInt(NetPriority::failedSinks)

                .sum() == 63,

                "Failed net recovery priority accounting");

        // TEST 20

        check(

                result.problems().stream()

                .flatMap(problem ->

                        problem.alternatives().stream())

                .allMatch(path ->

                        path.expandedNodes()

                        <= options.maximumSearchNodes()),

                "Bounded diagnostic search");

        // TEST 21

        Problem sample = result.problems().get(0);

        RoutingNet sampleNet =

                access.getNetlist()

                .getNetIndex()

                .get(sample.bit());

        DiagnosticPath repeated =

                search(

                        access,

                        sample.bit(),

                        sample.sinkLocation(),

                        sourceTree(sampleNet, routes),

                        result.seed().owners(),

                        SearchMode.MINIMUM_FOREIGN_HITS,

                        options
                );

        check(

                repeated.equals(

                        sample.alternatives().get(0)),

                "Deterministic conflict search");

        // TEST 22

        check(

                snapshot.equals(routes)

                && data.afterPaths().equals(routes)

                && AccessAwareNetlistBuilder.audit(

                        access,

                        routes

                ).equals(data.after()),

                "Original optimized V16 routing unchanged");

        List<Path> exported =
                export(result);

        // TEST 23

        check(

                exported.size() == 7

                && exported.stream()

                .allMatch(Files::isRegularFile),

                "Seven closure reports exported");

        // TEST 24

        check(

                Arrays.equals(

                        previousBytes,

                        Files.readAllBytes(previous))

                && Files.readAllLines(

                        OUTPUT.resolve(

                                "alu_closure_failed_sinks.csv"

                        )

                ).size() == 64

                && Files.readAllLines(

                        OUTPUT.resolve(

                                "alu_closure_diagnostic_paths.csv"

                        )

                ).size() == 190,

                "Previous report preservation and CSV accounting");

        System.out.println();

        System.out.println(createSummary(result));

        System.out.println(

                "==========================================");

        System.out.println(

                "FINAL ROUTING CLOSURE ANALYSIS REPORT");

        System.out.println(

                "==========================================");

        System.out.println(

                "ALL " + passedTests

                + " CLOSURE ANALYSIS TESTS PASSED!");

        System.out.println(

                "ACTUAL 74.2857% ALU REFERENCE: VERIFIED");

        System.out.println(

                "63 FAILED SINKS: ANALYZED");

        System.out.println(

                "44 OPEN ELECTRICAL NETS: ANALYZED");

        System.out.println(

                "189 DIAGNOSTIC ROUTE ALTERNATIVES: VERIFIED");

        System.out.println(

                "BLOCKING NET RANKING: VERIFIED");

        System.out.println(

                "LAYER CONFLICT ANALYSIS: VERIFIED");

        System.out.println(

                "ORIGINAL V16 ROUTING: PRESERVED");

        System.out.println(

                "ACTUAL ROUTING MODIFICATION: NOT PERFORMED");

        System.out.println(

                "REPORTS EXPORTED: " + exported.size());

        for (Path path : exported) {

            System.out.println(

                    "EXPORTED: " + path.getFileName());
        }

        System.out.println(

                "==========================================");

        System.out.println(

                "ROUTING CLOSURE ANALYSIS ENGINE READY!");

        System.out.println(

                "DAY 18 STEP 1 COMPLETE!");

        System.out.println(

                "NEXT: NegotiatedDemandModel.java");

        System.out.println(

                "==========================================");
    }
}