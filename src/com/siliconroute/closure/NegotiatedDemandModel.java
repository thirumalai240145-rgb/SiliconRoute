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

import com.siliconroute.closure.RoutingClosureAnalyzer.Problem;
import com.siliconroute.closure.RoutingClosureAnalyzer.FailureType;

public final class NegotiatedDemandModel {

    private static final Path EDA = Path.of(
            System.getProperty("user.home"),
            "Documents",
            "SiliconRoute_EDA"
    );

    private static final Path OUTPUT =
            EDA.resolve("negotiated_demand_reports");

    private static int passedTests;

    // ==========================================
    // NEGOTIATION OPTIONS
    // ==========================================

    public record Options(

            int initialPresentCost,

            int presentCostIncrement,

            int maximumPresentCost,

            int historyIncrement,

            int maximumHistoryCost,

            int planarCost,

            int viaCost,

            int reuseDiscount

    ) {

        public Options {

            if (initialPresentCost < 1

                    || presentCostIncrement < 1

                    || maximumPresentCost < initialPresentCost

                    || historyIncrement < 1

                    || maximumHistoryCost < historyIncrement

                    || planarCost < 1

                    || viaCost < 1

                    || reuseDiscount < 0) {

                throw new IllegalArgumentException(

                        "Invalid negotiation options");
            }
        }

        public static Options defaults() {

            return new Options(

                    18,

                    12,

                    300,

                    8,

                    500,

                    10,

                    30,

                    4
            );
        }
    }

    // ==========================================
    // RESOURCE DEMAND METRICS
    // ==========================================

    public record Metrics(

            int availableNodes,

            int occupiedNodes,

            long totalDemand,

            int overusedNodes,

            long excessDemand,

            int maximumDemand,

            int conflictingNets,

            int connectedSinks
    ) {

        public int unownedNodes() {

            return availableNodes - occupiedNodes;
        }

        public boolean capacityLegal() {

            return overusedNodes == 0

                    && excessDemand == 0;
        }

        public double occupiedUtilization() {

            return availableNodes == 0

                    ? 0

                    : 100.0 * occupiedNodes

                    / availableNodes;
        }
    }

    // ==========================================
    // LAYER DEMAND STATISTICS
    // ==========================================

    public record LayerDemand(

            int layer,

            long availableNodes,

            long occupiedNodes,

            long totalDemand,

            long overusedNodes,

            long excessDemand,

            int maximumDemand,

            long historicalCost
    ) {

        public double utilization() {

            return availableNodes == 0

                    ? 0

                    : 100.0 * occupiedNodes

                    / availableNodes;
        }
    }

    // ==========================================
    // HISTORICAL UPDATE RESULT
    // ==========================================

    public record RoundUpdate(

            int round,

            int presentCost,

            int updatedNodes,

            long totalHistory,

            int maximumHistory
    ) {
    }

    // ==========================================
    // IMMUTABLE TRANSACTION SNAPSHOT
    // ==========================================

    public record Snapshot(

            Map<BitRef, List<List<GridPoint>>> paths,

            Map<GridPoint, Integer> history,

            int round
    ) {

        public Snapshot {

            paths = AccessAwareNetlistBuilder.copyPaths(

                    paths
            );

            history = Map.copyOf(history);

            if (round < 0) {

                throw new IllegalArgumentException(

                        "Invalid negotiation round");
            }
        }
    }

    // ==========================================
    // NET CONFLICT STATISTICS
    // ==========================================

    public record NetDemand(

            BitRef bit,

            String netName,

            int ownedNodes,

            int conflictedNodes,

            long foreignDemand,

            int connectedSinks
    ) {
    }

    // ==========================================
    // INTERNAL MUTABLE DEMAND STATE
    // ==========================================

    private final AccessNetlist access;

    private final Options options;

    private final Map<BitRef, List<List<GridPoint>>> paths =

            new LinkedHashMap<>();

    private final Map<BitRef, Set<GridPoint>> netPoints =

            new LinkedHashMap<>();

    private final Map<GridPoint, Set<BitRef>> users =

            new LinkedHashMap<>();

    private final Map<GridPoint, Integer> history =

            new LinkedHashMap<>();

    private int round;

    private static final Comparator<GridPoint> POINT_ORDER =

            Comparator.comparingInt(GridPoint::layer)

                    .thenComparingInt(GridPoint::y)

                    .thenComparingInt(GridPoint::x);

    public NegotiatedDemandModel(

            AccessNetlist access,

            Options options
    ) {

        this.access = Objects.requireNonNull(access);

        this.options = Objects.requireNonNull(options);
    }

    // ==========================================
    // MODEL CONSTRUCTION
    // ==========================================

    public static NegotiatedDemandModel fromSeed(

            AccessNetlist access,

            Map<BitRef, List<List<GridPoint>>> seed,

            Options options
    ) {

        NegotiatedDemandModel model =

                new NegotiatedDemandModel(

                        access,

                        options
                );

        for (var entry : seed.entrySet()) {

            model.replaceNet(

                    entry.getKey(),

                    entry.getValue()
            );
        }

        return model;
    }

    // ==========================================
    // PUBLIC ACCESSORS
    // ==========================================

    public AccessNetlist getAccess() {

        return access;
    }

    public Options getOptions() {

        return options;
    }

    public int getRound() {

        return round;
    }

    public int getPresentCost() {

        long value =

                options.initialPresentCost()

                + (long) round

                * options.presentCostIncrement();

        return (int) Math.min(

                options.maximumPresentCost(),

                value
        );
    }

    public Map<BitRef, List<List<GridPoint>>> getPaths() {

        return AccessAwareNetlistBuilder.copyPaths(

                paths
        );
    }

    public List<List<GridPoint>> getPaths(BitRef bit) {

        return paths.getOrDefault(

                bit,

                List.of()
        );
    }

    public Set<GridPoint> getNetPoints(BitRef bit) {

        return netPoints.getOrDefault(

                bit,

                Set.of()
        );
    }

    public Set<BitRef> getUsers(GridPoint point) {

        return Set.copyOf(

                users.getOrDefault(

                        point,

                        Set.of())
        );
    }

    public int demand(GridPoint point) {

        return users.getOrDefault(

                point,

                Set.of()

        ).size();
    }

    public boolean owns(GridPoint point, BitRef bit) {

        return users.getOrDefault(

                point,

                Set.of()

        ).contains(bit);
    }

    public int foreignDemand(

            GridPoint point,

            BitRef bit
    ) {

        return demand(point)

                - (owns(point, bit) ? 1 : 0);
    }

    public int overflow(GridPoint point) {

        return Math.max(

                0,

                demand(point) - 1
        );
    }

    public int projectedOverflow(

            GridPoint point,

            BitRef bit
    ) {

        int projected = demand(point)

                + (owns(point, bit) ? 0 : 1);

        return Math.max(0, projected - 1);
    }

    public int historicalCost(GridPoint point) {

        return history.getOrDefault(

                point,

                0
        );
    }

    public Map<GridPoint, Integer> getHistory() {

        return Map.copyOf(history);
    }

    public Set<GridPoint> getOverusedNodes() {

        Set<GridPoint> result =
                new LinkedHashSet<>();

        for (var entry : users.entrySet()) {

            if (entry.getValue().size() > 1) {

                result.add(entry.getKey());
            }
        }

        return Collections.unmodifiableSet(result);
    }

    public Set<BitRef> getConflictingNets() {

        Set<BitRef> result =
                new LinkedHashSet<>();

        for (GridPoint point : getOverusedNodes()) {

            result.addAll(users.get(point));
        }

        return Collections.unmodifiableSet(result);
    }

    // ==========================================
    // INDEPENDENT SINGLE-NET VALIDATION
    // ==========================================

    private Set<GridPoint> validateNetPaths(

            BitRef bit,

            List<List<GridPoint>> candidate
    ) {

        RoutingNet net =

                access.getNetlist()

                .getNetIndex()

                .get(bit);

        if (net == null) {

            throw new IllegalArgumentException(

                    "Unknown electrical net: " + bit);
        }

        if (candidate.isEmpty()) {

            return Set.of();
        }

        if (!net.isRoutable()) {

            throw new IllegalArgumentException(

                    "Unsupported net owns routing paths");
        }

        Map<GridPoint, Set<GridPoint>> adjacency =

                new HashMap<>();

        for (List<GridPoint> path : candidate) {

            if (path.isEmpty()) {

                throw new IllegalArgumentException(

                        "Empty routing path");
            }

            for (int i = 0; i < path.size(); i++) {

                GridPoint point = path.get(i);

                if (!access.canTraverse(point, bit)) {

                    throw new IllegalArgumentException(

                            "Illegal node or foreign pin: "

                            + point
                    );
                }

                adjacency.computeIfAbsent(

                        point,

                        key -> new HashSet<>()
                );

                if (i > 0) {

                    GridPoint previous =

                            path.get(i - 1);

                    if (!access.isLegalStep(

                            previous,

                            point)) {

                        throw new IllegalArgumentException(

                                "Illegal routing movement"
                        );
                    }

                    adjacency.get(previous).add(point);

                    adjacency.get(point).add(previous);
                }
            }
        }

        GridPoint source =

                net.getPrimaryDriver()

                .orElseThrow()

                .getLocation();

        Set<GridPoint> visited =
                new HashSet<>();

        Deque<GridPoint> queue =
                new ArrayDeque<>();

        visited.add(source);

        queue.add(source);

        while (!queue.isEmpty()) {

            GridPoint current =
                    queue.removeFirst();

            for (GridPoint neighbor :

                    adjacency.getOrDefault(

                            current,

                            Collections.emptySet()
                    )) {

                if (visited.add(neighbor)) {

                    queue.addLast(neighbor);
                }
            }
        }

        if (!visited.containsAll(

                adjacency.keySet())) {

            throw new IllegalArgumentException(

                    "Disconnected same-net routing fragment"
            );
        }

        return Set.copyOf(adjacency.keySet());
    }

    // ==========================================
    // ATOMIC NET REPLACEMENT
    // ==========================================

    public void replaceNet(

            BitRef bit,

            List<List<GridPoint>> candidate
    ) {

        List<List<GridPoint>> copied =

                candidate.stream()

                .map(List::copyOf)

                .toList();

        // Validate before modifying any resource demand.

        Set<GridPoint> nextPoints =

                validateNetPaths(

                        bit,

                        copied
                );

        Set<GridPoint> previousPoints =

                netPoints.getOrDefault(

                        bit,

                        Set.of()
                );

        for (GridPoint point :

                previousPoints) {

            Set<BitRef> pointUsers =
                    users.get(point);

            if (pointUsers != null) {

                pointUsers.remove(bit);

                if (pointUsers.isEmpty()) {

                    users.remove(point);
                }
            }
        }

        if (copied.isEmpty()) {

            paths.remove(bit);

            netPoints.remove(bit);

            return;
        }

        for (GridPoint point : nextPoints) {

            users.computeIfAbsent(

                    point,

                    key -> new LinkedHashSet<>()

            ).add(bit);
        }

        paths.put(

                bit,

                List.copyOf(copied)
        );

        netPoints.put(

                bit,

                Set.copyOf(nextPoints)
        );
    }

    // ==========================================
    // APPEND LOCAL PATH
    // ==========================================

    public void appendPath(

            BitRef bit,

            List<GridPoint> path
    ) {

        List<List<GridPoint>> updated =

                new ArrayList<>(

                        getPaths(bit)
                );

        updated.add(List.copyOf(path));

        replaceNet(

                bit,

                updated
        );
    }

    // ==========================================
    // NET RIP-UP
    // ==========================================

    public List<List<GridPoint>> removeNet(

            BitRef bit
    ) {

        List<List<GridPoint>> previous =
                getPaths(bit);

        replaceNet(bit, List.of());

        return previous;
    }

    // ==========================================
    // NEGOTIATED RESOURCE COST
    // ==========================================

    public long resourcePenalty(

            GridPoint point,

            BitRef bit
    ) {

        if (owns(point, bit)) {

            // Sharing an existing same-net resource
            // does not add another resource owner.

            return 0;
        }

        return (long) getPresentCost()

                * foreignDemand(point, bit)

                + historicalCost(point);
    }

    public long moveCost(

            GridPoint from,

            GridPoint to,

            BitRef bit
    ) {

        if (!access.isLegalStep(from, to)

                || !access.canTraverse(from, bit)

                || !access.canTraverse(to, bit)) {

            throw new IllegalArgumentException(

                    "Illegal negotiated movement"
            );
        }

        long base =

                from.layer() == to.layer()

                ? options.planarCost()

                : options.viaCost();

        if (owns(to, bit)) {

            base -= options.reuseDiscount();
        }

        return Math.max(1L, base)

                + resourcePenalty(to, bit);
    }

    // ==========================================
    // ADVANCE CONGESTION NEGOTIATION
    // ==========================================

    public RoundUpdate advanceRound() {

        int updated = 0;

        for (GridPoint point :

                getOverusedNodes()) {

            long next =

                    historicalCost(point)

                    + (long) options.historyIncrement()

                    * overflow(point);

            history.put(

                    point,

                    (int) Math.min(

                            options.maximumHistoryCost(),

                            next
                    )
            );

            updated++;
        }

        round = Math.incrementExact(round);

        long total =
                history.values()

                .stream()

                .mapToLong(Integer::longValue)

                .sum();

        int maximum =
                history.values()

                .stream()

                .mapToInt(Integer::intValue)

                .max()

                .orElse(0);

        return new RoundUpdate(

                round,

                getPresentCost(),

                updated,

                total,

                maximum
        );
    }

    // ==========================================
    // SNAPSHOT / ROLLBACK
    // ==========================================

    public Snapshot snapshot() {

        return new Snapshot(

                paths,

                history,

                round
        );
    }

    public void restore(Snapshot snapshot) {

        // Reconstruct and validate in a separate model
        // before replacing the current state.

        NegotiatedDemandModel rebuilt =

                fromSeed(

                        access,

                        snapshot.paths(),

                        options
                );

        for (var entry :

                snapshot.history().entrySet()) {

            if (!access.isNodeAvailable(

                    entry.getKey())

                    || entry.getValue() < 1

                    || entry.getValue()

                    > options.maximumHistoryCost()) {

                throw new IllegalArgumentException(

                        "Invalid historical resource cost"
                );
            }
        }

        paths.clear();

        paths.putAll(rebuilt.paths);

        netPoints.clear();

        netPoints.putAll(rebuilt.netPoints);

        users.clear();

        users.putAll(rebuilt.users);

        history.clear();

        history.putAll(snapshot.history());

        round = snapshot.round();
    }

    public NegotiatedDemandModel fork() {

        NegotiatedDemandModel copy =

                new NegotiatedDemandModel(

                        access,

                        options
                );

        copy.restore(snapshot());

        return copy;
    }

    // ==========================================
    // PROVISIONAL ELECTRICAL CONNECTIVITY
    // ==========================================

    public Set<PinKey> getConnectedPins() {

        Set<PinKey> connected =
                new LinkedHashSet<>();

        for (RoutingNet net :

                access.getNetlist().getNets()) {

            if (!net.isRoutable()) {

                continue;
            }

            GridPoint driver =

                    net.getPrimaryDriver()

                    .orElseThrow()

                    .getLocation();

            Set<GridPoint> points =

                    getNetPoints(net.getBit());

            for (RoutingPin sink : net.getSinks()) {

                if (points.contains(

                        sink.getLocation())

                        || driver.equals(

                                sink.getLocation())) {

                    connected.add(sink.getKey());
                }
            }
        }

        return Collections.unmodifiableSet(connected);
    }

    // ==========================================
    // GLOBAL RESOURCE STATISTICS
    // ==========================================

    public Metrics metrics() {

        long total = 0;

        long excess = 0;

        int overused = 0;

        int peak = 0;

        Set<BitRef> conflicting =
                new HashSet<>();

        for (Set<BitRef> pointUsers :

                users.values()) {

            int count = pointUsers.size();

            total += count;

            peak = Math.max(peak, count);

            if (count > 1) {

                overused++;

                excess += count - 1;

                conflicting.addAll(pointUsers);
            }
        }

        return new Metrics(

                access.nodeCount(),

                users.size(),

                total,

                overused,

                excess,

                peak,

                conflicting.size(),

                getConnectedPins().size()
        );
    }

    // ==========================================
    // LAYER DEMAND STATISTICS
    // ==========================================

    public List<LayerDemand> layerDemand() {

        List<LayerDemand> result =
                new ArrayList<>();

        for (int layer = 0;

                layer < access.getConfig()

                .getLayerCount();

                layer++) {

            long occupied = 0;

            long total = 0;

            long overused = 0;

            long excess = 0;

            long historyTotal = 0;

            int peak = 0;

            for (var entry : users.entrySet()) {

                if (entry.getKey().layer()

                        != layer) {

                    continue;
                }

                int count = entry.getValue().size();

                occupied++;

                total += count;

                peak = Math.max(peak, count);

                if (count > 1) {

                    overused++;

                    excess += count - 1;
                }
            }

            for (var entry : history.entrySet()) {

                if (entry.getKey().layer() == layer) {

                    historyTotal += entry.getValue();
                }
            }

            result.add(new LayerDemand(

                    layer,

                    access.nodeCount(layer),

                    occupied,

                    total,

                    overused,

                    excess,

                    peak,

                    historyTotal
            ));
        }

        return List.copyOf(result);
    }

    // ==========================================
    // NET CONFLICT RANKING
    // ==========================================

    public List<NetDemand> netDemandRanking() {

        Set<PinKey> connected =
                getConnectedPins();

        List<NetDemand> result =
                new ArrayList<>();

        for (RoutingNet net :

                access.getNetlist().getNets()) {

            if (!net.isRoutable()) {

                continue;
            }

            BitRef bit = net.getBit();

            Set<GridPoint> points =
                    getNetPoints(bit);

            int conflicted = 0;

            long foreign = 0;

            for (GridPoint point : points) {

                int demand =
                        foreignDemand(point, bit);

                if (demand > 0) {

                    conflicted++;

                    foreign += demand;
                }
            }

            int sinks = (int) net.getSinks()

                    .stream()

                    .filter(pin ->

                            connected.contains(

                                    pin.getKey()))

                    .count();

            result.add(new NetDemand(

                    bit,

                    net.getName(),

                    points.size(),

                    conflicted,

                    foreign,

                    sinks
            ));
        }

        result.sort(

                Comparator.comparingInt(

                        NetDemand::conflictedNodes)

                .reversed()

                .thenComparing(

                        Comparator.comparingLong(

                                NetDemand::foreignDemand)

                        .reversed()
                )

                .thenComparing(NetDemand::netName)
        );

        return List.copyOf(result);
    }

    // ==========================================
    // INDEPENDENT INDEX VALIDATION
    // ==========================================

    public boolean verifyConsistency() {

        Map<GridPoint, Set<BitRef>> expectedUsers =

                new HashMap<>();

        Map<BitRef, Set<GridPoint>> expectedPoints =

                new HashMap<>();

        for (var entry : paths.entrySet()) {

            Set<GridPoint> points =

                    validateNetPaths(

                            entry.getKey(),

                            entry.getValue()
                    );

            expectedPoints.put(

                    entry.getKey(),

                    points
            );

            for (GridPoint point : points) {

                expectedUsers.computeIfAbsent(

                        point,

                        key -> new HashSet<>()

                ).add(entry.getKey());
            }
        }

        return expectedUsers.equals(users)

                && expectedPoints.equals(netPoints);
    }

    // ==========================================
    // BUILD PROVISIONAL DEMAND
    // ==========================================

    public static NegotiatedDemandModel buildProvisional(

            AccessNetlist access,

            Map<BitRef, List<List<GridPoint>>> seed,

            RoutingClosureAnalyzer.Result analysis,

            Options options
    ) {

        NegotiatedDemandModel model =

                fromSeed(access, seed, options);

        for (Problem problem : analysis.problems()) {

            problem.preferred()

                    .ifPresent(path ->

                            model.appendPath(

                                    problem.bit(),

                                    path.path()
                            )
                    );
        }

        return model;
    }

    // ==========================================
    // OUTPUT UTILITIES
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

    private static String bitList(Set<BitRef> bits) {

        return String.join(

                ";",

                bits.stream()

                .map(Object::toString)

                .sorted()

                .toList()
        );
    }

    // ==========================================
    // SUMMARY REPORT
    // ==========================================

    public static String createSummary(

            NegotiatedDemandModel seed,

            NegotiatedDemandModel provisional,

            List<RoundUpdate> updates
    ) {

        Metrics before = seed.metrics();

        Metrics after = provisional.metrics();

        StringBuilder report =
                new StringBuilder();

        report.append(

                "==========================================\n"

                + "SILICONROUTE V17 - NEGOTIATED DEMAND MODEL\n"

                + "==========================================\n\n"

                + "Module: "

                + seed.access.getNetlist().getModuleName()

                + "\n"

                + "Actual V16 reference connectivity: 74.2857%\n"

                + "Node capacity: 1 distinct electrical net\n\n"
        );

        report.append(

                "RESOURCE DEMAND COMPARISON\n"

                + "------------------------------------------\n"
        );

        appendMetric(

                report,

                "Available nodes",

                before.availableNodes(),

                after.availableNodes()
        );

        appendMetric(

                report,

                "Occupied nodes",

                before.occupiedNodes(),

                after.occupiedNodes()
        );

        appendMetric(

                report,

                "Total resource demand",

                before.totalDemand(),

                after.totalDemand()
        );

        appendMetric(

                report,

                "Overused nodes",

                before.overusedNodes(),

                after.overusedNodes()
        );

        appendMetric(

                report,

                "Excess demand",

                before.excessDemand(),

                after.excessDemand()
        );

        appendMetric(

                report,

                "Maximum node demand",

                before.maximumDemand(),

                after.maximumDemand()
        );

        appendMetric(

                report,

                "Conflicting nets",

                before.conflictingNets(),

                after.conflictingNets()
        );

        appendMetric(

                report,

                "Connected sinks",

                before.connectedSinks(),

                after.connectedSinks()
        );

        report.append(

                "\nPROVISIONAL LAYER CONGESTION\n"

                + "------------------------------------------\n"
        );

        for (LayerDemand layer :

                provisional.layerDemand()) {

            report.append(String.format(

                    Locale.US,

                    "M%d | Capacity=%d | Occupied=%d"

                    + " | Demand=%d | Overused=%d"

                    + " | Excess=%d | History=%d%n",

                    layer.layer() + 1,

                    layer.availableNodes(),

                    layer.occupiedNodes(),

                    layer.totalDemand(),

                    layer.overusedNodes(),

                    layer.excessDemand(),

                    layer.historicalCost()
            ));
        }

        report.append(

                "\nHISTORICAL PENALTY UPDATES\n"

                + "------------------------------------------\n"
        );

        for (RoundUpdate update : updates) {

            report.append(String.format(

                    "Round=%d | Present=%d | Updated nodes=%d"

                    + " | Total history=%d | Maximum history=%d%n",

                    update.round(),

                    update.presentCost(),

                    update.updatedNodes(),

                    update.totalHistory(),

                    update.maximumHistory()
            ));
        }

        report.append(

                "\nTOP CONFLICTING ELECTRICAL NETS\n"

                + "------------------------------------------\n"
        );

        List<NetDemand> ranking =

                provisional.netDemandRanking();

        for (int i = 0;

                i < Math.min(10, ranking.size());

                i++) {

            NetDemand net = ranking.get(i);

            report.append(String.format(

                    "%d. %s | Conflicted nodes=%d"

                    + " | Foreign demand=%d%n",

                    i + 1,

                    net.netName(),

                    net.conflictedNodes(),

                    net.foreignDemand()
            ));
        }

        report.append(

                "\nFINAL DEMAND STATUS\n"

                + "------------------------------------------\n"
        );

        report.append("Actual legal seed connected sinks: ")

                .append(before.connectedSinks())

                .append('\n');

        report.append("Provisional connected sinks: ")

                .append(after.connectedSinks())

                .append('\n');

        report.append("Provisional capacity legality: ")

                .append(

                        after.capacityLegal()

                        ? "LEGAL"

                        : "OVERUSED"
                )

                .append('\n');

        report.append(

                "Provisional connectivity is not legal routing.\n"

                + "Historical updates alone do not remove conflicts.\n"

                + "Original V16 routes: PRESERVED\n"

                + "Legalization: NOT PERFORMED\n"

                + "Manufacturing sign-off: NOT PERFORMED\n"
        );

        return report.toString();
    }

    private static void appendMetric(

            StringBuilder report,

            String name,

            long before,

            long after
    ) {

        report.append(String.format(

                "%-28s | Seed=%6d | Provisional=%6d%n",

                name,

                before,

                after
        ));
    }

    // ==========================================
    // REPORT EXPORT
    // ==========================================

    private static void write(

            List<Path> files,

            String filename,

            List<String> rows

    ) throws IOException {

        Path file = OUTPUT.resolve(filename);

        Files.write(

                file,

                rows,

                StandardCharsets.UTF_8
        );

        files.add(file);
    }

    public static List<Path> export(

            NegotiatedDemandModel seed,

            NegotiatedDemandModel provisional,

            List<RoundUpdate> updates

    ) throws IOException {

        Files.createDirectories(OUTPUT);

        List<Path> files =
                new ArrayList<>();

        Path summary = OUTPUT.resolve(

                "alu_negotiated_demand_summary.txt"
        );

        Files.writeString(

                summary,

                createSummary(seed, provisional, updates),

                StandardCharsets.UTF_8
        );

        files.add(summary);

        List<String> layers =
                new ArrayList<>();

        layers.add(

                "Scenario,Layer,Capacity,Occupied_Nodes,"

                + "Demand,Overused_Nodes,Excess_Demand,"

                + "Maximum_Demand,Historical_Cost"
        );

        for (NegotiatedDemandModel model :

                List.of(seed, provisional)) {

            String scenario = model == seed

                    ? "SEED"

                    : "PROVISIONAL";

            for (LayerDemand layer :

                    model.layerDemand()) {

                layers.add(csv(

                        scenario,

                        layer.layer(),

                        layer.availableNodes(),

                        layer.occupiedNodes(),

                        layer.totalDemand(),

                        layer.overusedNodes(),

                        layer.excessDemand(),

                        layer.maximumDemand(),

                        layer.historicalCost()
                ));
            }
        }

        write(

                files,

                "alu_demand_layer_comparison.csv",

                layers
        );

        List<String> overuse =
                new ArrayList<>();

        overuse.add(

                "X,Y,Layer,Demand,Excess,"

                + "Users,Historical_Cost"
        );

        List<GridPoint> overused =

                new ArrayList<>(

                        provisional.getOverusedNodes()
                );

        overused.sort(

                Comparator.comparingInt(

                        provisional::demand)

                .reversed()

                .thenComparing(POINT_ORDER)
        );

        for (GridPoint point : overused) {

            overuse.add(csv(

                    point.x(),

                    point.y(),

                    point.layer(),

                    provisional.demand(point),

                    provisional.overflow(point),

                    bitList(

                            provisional.getUsers(point)),

                    provisional.historicalCost(point)
            ));
        }

        write(

                files,

                "alu_overused_resources.csv",

                overuse
        );

        List<String> historyRows =
                new ArrayList<>();

        historyRows.add(

                "X,Y,Layer,Historical_Cost,Current_Demand"
        );

        List<GridPoint> historyPoints =

                new ArrayList<>(

                        provisional.history.keySet()
                );

        historyPoints.sort(POINT_ORDER);

        for (GridPoint point : historyPoints) {

            historyRows.add(csv(

                    point.x(),

                    point.y(),

                    point.layer(),

                    provisional.historicalCost(point),

                    provisional.demand(point)
            ));
        }

        write(

                files,

                "alu_negotiated_resource_history.csv",

                historyRows
        );

        List<String> ranking =
                new ArrayList<>();

        ranking.add(

                "Rank,Bit,Net,Owned_Nodes,"

                + "Conflicted_Nodes,Foreign_Demand,Connected_Sinks"
        );

        List<NetDemand> nets =
                provisional.netDemandRanking();

        for (int i = 0; i < nets.size(); i++) {

            NetDemand net = nets.get(i);

            ranking.add(csv(

                    i + 1,

                    net.bit(),

                    net.netName(),

                    net.ownedNodes(),

                    net.conflictedNodes(),

                    net.foreignDemand(),

                    net.connectedSinks()
            ));
        }

        write(

                files,

                "alu_net_demand_ranking.csv",

                ranking
        );

        List<String> rounds =
                new ArrayList<>();

        rounds.add(

                "Round,Present_Cost,Updated_Nodes,"

                + "Total_History,Maximum_History"
        );

        for (RoundUpdate update : updates) {

            rounds.add(csv(

                    update.round(),

                    update.presentCost(),

                    update.updatedNodes(),

                    update.totalHistory(),

                    update.maximumHistory()
            ));
        }

        write(

                files,

                "alu_demand_penalty_updates.csv",

                rounds
        );

        List<String> resourceRows =
                new ArrayList<>();

        resourceRows.add(

                "X,Y,Layer,Demand,Users,Overused"
        );

        List<GridPoint> points =

                new ArrayList<>(

                        provisional.users.keySet()
                );

        points.sort(POINT_ORDER);

        for (GridPoint point : points) {

            resourceRows.add(csv(

                    point.x(),

                    point.y(),

                    point.layer(),

                    provisional.demand(point),

                    bitList(

                            provisional.getUsers(point)),

                    provisional.overflow(point) > 0
            ));
        }

        write(

                files,

                "alu_provisional_resource_demand.csv",

                resourceRows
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

                "SILICONROUTE V17 - NEGOTIATED DEMAND MODEL");

        System.out.println(

                "DAY 18 - STEP 2");

        System.out.println(

                "==========================================");

        Path previous = EDA.resolve(

                "closure_analysis_reports/"

                + "alu_closure_analysis_summary.txt"
        );

        byte[] previousBytes =
                Files.readAllBytes(previous);

        PinAccessVisualizer.Data data =

                PinAccessVisualizer.loadData();

        AccessNetlist access = data.access();

        Options options = Options.defaults();

        RoutingClosureAnalyzer.Result analysis =

                new RoutingClosureAnalyzer()

                .analyze(

                        access,

                        data.afterPaths(),

                        RoutingClosureAnalyzer.Options.defaults()
                );

        NegotiatedDemandModel seed =

                fromSeed(

                        access,

                        data.afterPaths(),

                        options
                );

        Snapshot seedSnapshot =
                seed.snapshot();

        Metrics original = seed.metrics();

        NegotiatedDemandModel provisional =

                buildProvisional(

                        access,

                        data.afterPaths(),

                        analysis,

                        options
                );

        Metrics soft = provisional.metrics();

        System.out.println(

                "\nRUNNING NEGOTIATED DEMAND TESTS\n"
        );

        // TEST 01

        check(

                access.getNetlist().getGateCount() == 119

                && access.getNetlist().getNetCount() == 130

                && access.getNetlist().getPinCount() == 375,

                "Actual ALU inventory preserved");

        // TEST 02

        check(

                analysis.seed().isValid()

                && analysis.seed().connectedSinks() == 182

                && analysis.seed().fullyRoutedNets() == 86,

                "Actual 74.2857% V16 seed");

        // TEST 03

        check(

                analysis.count(

                        FailureType.BOTH_ENDPOINTS_ISOLATED)

                == 18

                && analysis.count(

                        FailureType.SOURCE_TREE_ISOLATED)

                == 28

                && analysis.count(

                        FailureType.SINK_ISOLATED)

                == 9

                && analysis.count(

                        FailureType.GLOBAL_OCCUPANCY_CONFLICT)

                == 8,

                "Actual closure failure classification");

        // TEST 04

        check(

                analysis.diagnosticPaths() == 189

                && analysis.blockers().size() == 56

                && analysis.totalPreferredForeignHits() == 238,

                "Actual closure conflict reference");

        // TEST 05

        check(

                original.availableNodes() == 9843

                && original.occupiedNodes() == 5061

                && original.totalDemand() == 5061,

                "Original routing resource inventory");

        // TEST 06

        check(

                original.capacityLegal()

                && original.overusedNodes() == 0

                && original.excessDemand() == 0,

                "Original seed satisfies node capacity");

        // TEST 07

        boolean ownershipMatches = true;

        for (var entry :

                analysis.seed().owners().entrySet()) {

            if (!seed.getUsers(entry.getKey())

                    .equals(Set.of(entry.getValue()))) {

                ownershipMatches = false;
            }
        }

        check(

                ownershipMatches

                && seed.verifyConsistency(),

                "Original resource ownership independently verified");

        // TEST 08

        check(

                original.connectedSinks() == 182

                && seed.getConnectedPins()

                .equals(analysis.seed().connectedPins()),

                "Original electrical sink identity accounting");

        // TEST 09

        long originalPathCount =

                seed.getPaths().values()

                .stream()

                .mapToLong(List::size)

                .sum();

        long provisionalPathCount =

                provisional.getPaths().values()

                .stream()

                .mapToLong(List::size)

                .sum();

        check(

                provisionalPathCount

                - originalPathCount == 63,

                "All 63 preferred diagnostic paths integrated");

        // TEST 10

        check(

                soft.connectedSinks() == 245

                && provisional.verifyConsistency(),

                "Provisional connectivity covers all 245 sinks");

        // TEST 11

        check(

                soft.overusedNodes() > 0

                && soft.excessDemand() > 0

                && !soft.capacityLegal(),

                "Temporary resource overuse detected");

        // TEST 12

        Audit softAudit =

                AccessAwareNetlistBuilder.audit(

                        access,

                        provisional.getPaths()
                );

        check(

                !softAudit.isValid()

                && softAudit.shortCircuits() > 0,

                "Overlapping provisional routes rejected by legal audit");

        // TEST 13

        check(

                soft.totalDemand()

                - soft.occupiedNodes()

                == soft.excessDemand(),

                "Unit-capacity demand accounting");

        // TEST 14

        NegotiatedDemandModel duplicateTest =

                provisional.fork();

        var sampleEntry =

                duplicateTest.getPaths()

                .entrySet()

                .stream()

                .filter(entry ->

                        !entry.getValue().isEmpty())

                .findFirst()

                .orElseThrow();

        Metrics duplicateBefore =

                duplicateTest.metrics();

        duplicateTest.appendPath(

                sampleEntry.getKey(),

                sampleEntry.getValue().get(0)
        );

        check(

                duplicateBefore.equals(

                        duplicateTest.metrics()),

                "Same-net path reuse does not increase demand");

        // TEST 15

        NegotiatedDemandModel removalTest =

                provisional.fork();

        Snapshot removalSnapshot =

                removalTest.snapshot();

        BitRef removalBit = sampleEntry.getKey();

        int removedNodes =

                removalTest.getNetPoints(removalBit)

                .size();

        long demandBefore =

                removalTest.metrics().totalDemand();

        removalTest.removeNet(removalBit);

        check(

                removalTest.metrics().totalDemand()

                == demandBefore - removedNodes

                && removalTest.verifyConsistency(),

                "Exact net rip-up demand accounting");

        // TEST 16

        removalTest.restore(removalSnapshot);

        check(

                removalTest.snapshot()

                .equals(removalSnapshot)

                && removalTest.metrics().equals(soft),

                "Transactional snapshot restoration");

        // TEST 17

        RoutingPin foreignPin =

                access.getNetlist().getPins().get(0);

        BitRef otherBit =

                access.getNetlist().getNets()

                .stream()

                .filter(RoutingNet::isRoutable)

                .map(RoutingNet::getBit)

                .filter(bit ->

                        !bit.equals(foreignPin.getBit()))

                .findFirst()

                .orElseThrow();

        Snapshot invalidBefore =

                removalTest.snapshot();

        boolean rejected = false;

        try {

            removalTest.replaceNet(

                    otherBit,

                    List.of(

                            List.of(

                                    foreignPin.getLocation()
                            )
                    )
            );

        } catch (IllegalArgumentException exception) {

            rejected = true;
        }

        check(

                rejected

                && removalTest.snapshot()

                .equals(invalidBefore),

                "Invalid foreign-pin transaction rejected atomically");

        // TEST 18

        GridPoint conflicted =

                provisional.getOverusedNodes()

                .stream()

                .min(POINT_ORDER)

                .orElseThrow();

        BitRef ownBit =

                provisional.getUsers(conflicted)

                .iterator().next();

        check(

                provisional.foreignDemand(

                        conflicted,

                        ownBit)

                == provisional.demand(conflicted) - 1

                && provisional.resourcePenalty(

                        conflicted,

                        ownBit) == 0,

                "Same-net reuse cost and foreign demand");

        // TEST 19

        int previousOverflow =

                provisional.overflow(conflicted);

        List<RoundUpdate> updates =

                new ArrayList<>();

        updates.add(provisional.advanceRound());

        check(

                provisional.historicalCost(conflicted)

                == Math.min(

                        options.maximumHistoryCost(),

                        options.historyIncrement()

                        * previousOverflow),

                "Historical congestion penalty update");

        // TEST 20

        updates.add(provisional.advanceRound());

        updates.add(provisional.advanceRound());

        check(

                provisional.getRound() == 3

                && provisional.getPresentCost() == 54

                && provisional.metrics().equals(soft),

                "Adaptive present penalties without false route recovery");

        // TEST 21

        NegotiatedDemandModel historyTest =

                provisional.fork();

        int retainedHistory =

                historyTest.historicalCost(conflicted);

        for (BitRef bit :

                historyTest.getUsers(conflicted)) {

            historyTest.removeNet(bit);
        }

        check(

                historyTest.demand(conflicted) == 0

                && historyTest.historicalCost(conflicted)

                == retainedHistory,

                "Historical congestion persists after rip-up");

        // TEST 22

        check(

                provisional.layerDemand().stream()

                .mapToLong(LayerDemand::totalDemand)

                .sum() == soft.totalDemand()

                && provisional.layerDemand().stream()

                .mapToLong(LayerDemand::excessDemand)

                .sum() == soft.excessDemand()

                && provisional.layerDemand().stream()

                .mapToLong(LayerDemand::overusedNodes)

                .sum() == soft.overusedNodes(),

                "Layer demand and excess accounting");

        // TEST 23

        check(

                seed.snapshot().equals(seedSnapshot)

                && seed.getPaths().equals(data.afterPaths())

                && AccessAwareNetlistBuilder.audit(

                        access,

                        seed.getPaths()

                ).equals(data.after()),

                "Original V16 legal layout preserved");

        List<Path> exported =

                export(seed, provisional, updates);

        // TEST 24

        check(

                exported.size() == 7

                && exported.stream()

                .allMatch(Files::isRegularFile),

                "Seven negotiated demand reports exported");

        // TEST 25

        check(

                Arrays.equals(

                        previousBytes,

                        Files.readAllBytes(previous))

                && Files.readAllLines(

                        OUTPUT.resolve(

                                "alu_overused_resources.csv"

                        )

                ).size() == soft.overusedNodes() + 1,

                "Previous closure reports and resource CSV preserved");

        System.out.println();

        System.out.println(

                createSummary(seed, provisional, updates)
        );

        System.out.println(

                "==========================================");

        System.out.println(

                "FINAL NEGOTIATED DEMAND VERIFICATION");

        System.out.println(

                "==========================================");

        System.out.println(

                "ALL " + passedTests

                + " NEGOTIATED DEMAND TESTS PASSED!");

        System.out.println(

                "ACTUAL 74.2857% ALU REFERENCE: VERIFIED");

        System.out.println(

                "LEGAL SEED CONNECTED SINKS: 182");

        System.out.println(

                "PROVISIONAL CONNECTED SINKS: 245");

        System.out.println(

                "RESOURCE OVERUSE: "

                + provisional.metrics().overusedNodes());

        System.out.println(

                "EXCESS DEMAND: "

                + provisional.metrics().excessDemand());

        System.out.println(

                "SAME-NET RESOURCE SHARING: VERIFIED");

        System.out.println(

                "HISTORICAL CONGESTION TRACKING: VERIFIED");

        System.out.println(

                "TRANSACTIONAL RIP-UP AND RESTORATION: VERIFIED");

        System.out.println(

                "PROVISIONAL ROUTE LEGALIZATION: NOT PERFORMED");

        System.out.println(

                "ORIGINAL V16 ROUTING: PRESERVED");

        System.out.println(

                "REPORTS EXPORTED: " + exported.size());

        for (Path file : exported) {

            System.out.println(

                    "EXPORTED: " + file.getFileName());
        }

        System.out.println(

                "==========================================");

        System.out.println(

                "NEGOTIATED DEMAND ENGINE READY!");

        System.out.println(

                "DAY 18 STEP 2 COMPLETE!");

        System.out.println(

                "NEXT: ClosureNegotiatedRouter.java");

        System.out.println(

                "==========================================");
    }
}