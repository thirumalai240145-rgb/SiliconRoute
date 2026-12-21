package com.siliconroute.realrouting;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.PriorityQueue;
import java.util.Set;

import com.siliconroute.eda.YosysCell.BitRef;
import com.siliconroute.eda.YosysDesign;
import com.siliconroute.eda.YosysNetlistImporter;

import com.siliconroute.realrouting.RoutingPin.GridPoint;
import com.siliconroute.realrouting.PhysicalNetlistBuilder.PhysicalNetlist;

public final class MultiLayerRouter {

    public static final int DEFAULT_SEARCH_LIMIT = 250000;

    public static final int DEFAULT_ROUTING_PASSES = 3;

    public static final int DEFAULT_WIRE_COST = 1;

    public static final int DEFAULT_VIA_COST = 8;

    public static final int DEFAULT_NON_PREFERRED_COST = 3;

    public static final int DEFAULT_BEND_COST = 2;

    public static final int DEFAULT_CONGESTION_COST = 5;

    // =========================================
    // ROUTING STATUS
    // =========================================

    public enum RouteStatus {

        ROUTED,
        PARTIALLY_ROUTED,
        UNROUTABLE,
        SEARCH_LIMIT_REACHED,
        SKIPPED
    }

    // =========================================
    // ROUTER OPTIONS
    // =========================================

    public record RouterOptions(

            int searchLimit,
            int routingPasses,
            int wireCost,
            int viaCost,
            int nonPreferredCost,
            int bendCost,
            int congestionCost

    ) {

        public RouterOptions {

            if (searchLimit <= 0
                    || routingPasses <= 0
                    || wireCost <= 0
                    || viaCost <= 0
                    || nonPreferredCost < 0
                    || bendCost < 0
                    || congestionCost < 0) {

                throw new IllegalArgumentException(
                        "Invalid router options"
                );
            }
        }

        public static RouterOptions createDefault() {

            return new RouterOptions(

                    DEFAULT_SEARCH_LIMIT,
                    DEFAULT_ROUTING_PASSES,
                    DEFAULT_WIRE_COST,
                    DEFAULT_VIA_COST,
                    DEFAULT_NON_PREFERRED_COST,
                    DEFAULT_BEND_COST,
                    DEFAULT_CONGESTION_COST
            );
        }
    }

    // =========================================
    // SEARCH DIRECTION
    // =========================================

    private enum Direction {

        NONE,
        HORIZONTAL,
        VERTICAL,
        VIA
    }

    // =========================================
    // A* SEARCH STATE
    // =========================================

    private record SearchState(

            GridPoint point,
            Direction direction

    ) {
    }

    private record SearchEntry(

            SearchState state,
            long g,
            long h,
            long sequence

    ) {

        public long f() {

            return g + h;
        }
    }

    // =========================================
    // SEARCH RESULT
    // =========================================

    public record PathSearchResult(

            boolean found,
            boolean searchLimitReached,
            List<GridPoint> path,
            long cost,
            int expandedNodes

    ) {

        public PathSearchResult {

            path = List.copyOf(path);
        }

        public long getWireLength() {

            return RoutingGrid.calculatePathWireLength(
                    path
            );
        }

        public int getViaCount() {

            return RoutingGrid.calculatePathViaCount(
                    path
            );
        }
    }

    // =========================================
    // ROUTING EDGE
    // =========================================

    public record RoutingEdge(

            GridPoint first,
            GridPoint second

    ) {

        public RoutingEdge {

            Objects.requireNonNull(first);
            Objects.requireNonNull(second);

            if (!RoutingGrid.areAdjacent(first, second)) {

                throw new IllegalArgumentException(
                        "Invalid routing edge"
                );
            }

            if (comparePoints(first, second) > 0) {

                GridPoint temporary = first;

                first = second;

                second = temporary;
            }
        }

        public boolean isVia() {

            return RoutingGrid.isViaMove(
                    first,
                    second
            );
        }
    }

    // =========================================
    // INDIVIDUAL NET ROUTING RESULT
    // =========================================

    public record NetRouteResult(

            RoutingNet net,
            RouteStatus status,
            List<List<GridPoint>> paths,
            List<RoutingPin> connectedSinks,
            List<RoutingPin> failedSinks,
            long routingCost,
            long expandedNodes

    ) {

        public NetRouteResult {

            Objects.requireNonNull(net);
            Objects.requireNonNull(status);

            paths = paths.stream()
                    .map(List::copyOf)
                    .toList();

            connectedSinks =
                    List.copyOf(connectedSinks);

            failedSinks =
                    List.copyOf(failedSinks);
        }

        public boolean isFullyRouted() {

            return status == RouteStatus.ROUTED;
        }

        public int getConnectedSinkCount() {

            return connectedSinks.size();
        }

        public int getFailedSinkCount() {

            return failedSinks.size();
        }

        public int getPathCount() {

            return paths.size();
        }

        public Set<GridPoint> getUniquePoints() {

            Set<GridPoint> points =
                    new LinkedHashSet<>();

            for (List<GridPoint> path : paths) {

                points.addAll(path);
            }

            return Set.copyOf(points);
        }

        public Set<RoutingEdge> getUniqueEdges() {

            Set<RoutingEdge> edges =
                    new LinkedHashSet<>();

            for (List<GridPoint> path : paths) {

                for (int i = 1; i < path.size(); i++) {

                    edges.add(

                            new RoutingEdge(

                                    path.get(i - 1),
                                    path.get(i)
                            )
                    );
                }
            }

            return Set.copyOf(edges);
        }

        public long getWireLength() {

            return getUniqueEdges()
                    .stream()
                    .filter(edge -> !edge.isVia())
                    .count();
        }

        public int getViaCount() {

            return (int) getUniqueEdges()
                    .stream()
                    .filter(RoutingEdge::isVia)
                    .count();
        }

        public int getOccupiedNodeCount() {

            return getUniquePoints().size();
        }
    }

    // =========================================
    // COMPLETE DESIGN ROUTING RESULT
    // =========================================

    public static final class DesignRoutingResult {

        private final PhysicalNetlist netlist;

        private final RoutingGrid grid;

        private final List<NetRouteResult> results;

        private final int completedPasses;

        private final long elapsedNanoseconds;

        private DesignRoutingResult(

                PhysicalNetlist netlist,
                RoutingGrid grid,
                List<NetRouteResult> results,
                int completedPasses,
                long elapsedNanoseconds

        ) {

            this.netlist = netlist;

            this.grid = grid;

            this.results = List.copyOf(results);

            this.completedPasses = completedPasses;

            this.elapsedNanoseconds =
                    elapsedNanoseconds;
        }

        public String getModuleName() {

            return netlist.getModuleName();
        }

        public PhysicalNetlist getNetlist() {

            return netlist;
        }

        public RoutingGrid getGrid() {

            return grid;
        }

        public List<NetRouteResult> getResults() {

            return results;
        }

        public int getCompletedPasses() {

            return completedPasses;
        }

        public double getElapsedMilliseconds() {

            return elapsedNanoseconds / 1000000.0;
        }

        public int getTotalNetCount() {

            return results.size();
        }

        public int getRoutableNetCount() {

            return (int) results.stream()

                    .filter(result ->
                            result.net().isRoutable()
                    )

                    .count();
        }

        public int getRoutedNetCount() {

            return (int) results.stream()

                    .filter(NetRouteResult::isFullyRouted)

                    .count();
        }

        public int getPartiallyRoutedNetCount() {

            return (int) results.stream()

                    .filter(result ->
                            result.status()
                                    == RouteStatus.PARTIALLY_ROUTED
                    )

                    .count();
        }

        public int getFailedNetCount() {

            return getRoutableNetCount()
                    - getRoutedNetCount();
        }

        public int getSkippedNetCount() {

            return (int) results.stream()

                    .filter(result ->
                            result.status()
                                    == RouteStatus.SKIPPED
                    )

                    .count();
        }

        public int getConnectedSinkCount() {

            return results.stream()

                    .mapToInt(
                            NetRouteResult::getConnectedSinkCount
                    )

                    .sum();
        }

        public int getFailedSinkCount() {

            return results.stream()

                    .mapToInt(
                            NetRouteResult::getFailedSinkCount
                    )

                    .sum();
        }

        public long getTotalWireLength() {

            return results.stream()

                    .mapToLong(
                            NetRouteResult::getWireLength
                    )

                    .sum();
        }

        public int getTotalViaCount() {

            return results.stream()

                    .mapToInt(
                            NetRouteResult::getViaCount
                    )

                    .sum();
        }

        public long getTotalRoutingCost() {

            return results.stream()

                    .mapToLong(
                            NetRouteResult::routingCost
                    )

                    .sum();
        }

        public long getTotalExpandedNodes() {

            return results.stream()

                    .mapToLong(
                            NetRouteResult::expandedNodes
                    )

                    .sum();
        }

        public double getRoutingSuccessRate() {

            int routable = getRoutableNetCount();

            if (routable == 0) {

                return 0.0;
            }

            return getRoutedNetCount()
                    * 100.0 / routable;
        }

        public boolean isFullyRouted() {

            return getRoutableNetCount() > 0

                    && getFailedNetCount() == 0

                    && grid.isValid();
        }

        public boolean isGridValid() {

            return grid.isValid();
        }

        public Optional<NetRouteResult> findResult(
                BitRef bit
        ) {

            return results.stream()

                    .filter(result ->
                            result.net().getBit().equals(bit)
                    )

                    .findFirst();
        }

        public Map<RouteStatus, Integer>
                getStatusDistribution() {

            Map<RouteStatus, Integer> distribution =
                    new LinkedHashMap<>();

            for (NetRouteResult result : results) {

                distribution.merge(

                        result.status(),

                        1,

                        Integer::sum
                );
            }

            return Collections.unmodifiableMap(
                    distribution
            );
        }

        public void displaySummary() {

            System.out.println();

            System.out.println(
                    "=========================================="
            );

            System.out.println(
                    "AUTOMATIC ROUTING: " + getModuleName()
            );

            System.out.println(
                    "=========================================="
            );

            System.out.println(
                    "Grid: "
                            + grid.getWidth()
                            + " x "
                            + grid.getHeight()
            );

            System.out.println(
                    "Metal layers: " + grid.getLayerCount()
            );

            System.out.println(
                    "Total nets: " + getTotalNetCount()
            );

            System.out.println(
                    "Routable nets: " + getRoutableNetCount()
            );

            System.out.println(
                    "Fully routed nets: " + getRoutedNetCount()
            );

            System.out.println(
                    "Partially routed nets: "
                            + getPartiallyRoutedNetCount()
            );

            System.out.println(
                    "Incomplete nets: " + getFailedNetCount()
            );

            System.out.println(
                    "Skipped nets: " + getSkippedNetCount()
            );

            System.out.println(
                    "Connected sinks: " + getConnectedSinkCount()
            );

            System.out.println(
                    "Failed sinks: " + getFailedSinkCount()
            );

            System.out.println(
                    "Unique wire length: " + getTotalWireLength()
            );

            System.out.println(
                    "Unique vias: " + getTotalViaCount()
            );

            System.out.println(
                    "Occupied grid nodes: "
                            + grid.getOccupiedNodeCount()
            );

            System.out.println(
                    "Maximum shared-path usage: "
                            + grid.getMaximumUsage()
            );

            System.out.println(
                    "Shared-path nodes: "
                            + grid.getCongestedNodeCount()
            );

            System.out.println(
                    "Routing passes attempted: "
                            + completedPasses
            );

            System.out.println(
                    "Selected-pass routing cost: "
                            + getTotalRoutingCost()
            );

            System.out.println(
                    "Selected-pass expanded states: "
                            + getTotalExpandedNodes()
            );

            System.out.printf(

                    java.util.Locale.US,

                    "Routing success rate: %.2f%%%n",

                    getRoutingSuccessRate()
            );

            System.out.printf(

                    java.util.Locale.US,

                    "Elapsed time: %.3f ms%n",

                    getElapsedMilliseconds()
            );

            System.out.println(
                    "Grid integrity: "
                            + (isGridValid()
                            ? "VALID"
                            : "INVALID")
            );

            System.out.println(
                    "Supported signal routing: "
                            + (isFullyRouted()
                            ? "COMPLETE"
                            : "INCOMPLETE")
            );

            getStatusDistribution().forEach(

                    (status, count) ->

                            System.out.println(
                                    status + ": " + count
                            )
            );
        }
    }

    // =========================================
    // ROUTER CONSTRUCTOR
    // =========================================

    private final RouterOptions options;

    public MultiLayerRouter() {

        this(RouterOptions.createDefault());
    }

    public MultiLayerRouter(RouterOptions options) {

        this.options = Objects.requireNonNull(options);
    }

    public RouterOptions getOptions() {

        return options;
    }

    // =========================================
    // GRID POINT COMPARISON
    // =========================================

    private static int comparePoints(

            GridPoint first,
            GridPoint second

    ) {

        int comparison = Integer.compare(

                first.layer(),

                second.layer()
        );

        if (comparison != 0) {

            return comparison;
        }

        comparison = Integer.compare(

                first.y(),

                second.y()
        );

        if (comparison != 0) {

            return comparison;
        }

        return Integer.compare(

                first.x(),

                second.x()
        );
    }

    // =========================================
    // MOVEMENT DIRECTION
    // =========================================

    private static Direction getDirection(

            GridPoint first,
            GridPoint second

    ) {

        if (first.layer() != second.layer()) {

            return Direction.VIA;
        }

        if (first.x() != second.x()) {

            return Direction.HORIZONTAL;
        }

        if (first.y() != second.y()) {

            return Direction.VERTICAL;
        }

        return Direction.NONE;
    }

    // =========================================
    // MOVEMENT COST
    // =========================================

    private long calculateMovementCost(

            RoutingGrid grid,
            SearchState current,
            GridPoint next

    ) {

        Direction direction = getDirection(

                current.point(),

                next
        );

        long cost;

        if (direction == Direction.VIA) {

            cost = options.viaCost();

        } else {

            cost = options.wireCost();

            boolean horizontalPreferred =

                    current.point().layer() % 2 == 0;

            boolean nonPreferred =

                    horizontalPreferred

                    && direction == Direction.VERTICAL

                    || !horizontalPreferred

                    && direction == Direction.HORIZONTAL;

            if (nonPreferred) {

                cost += options.nonPreferredCost();
            }

            if (current.direction() != Direction.NONE

                    && current.direction() != Direction.VIA

                    && current.direction() != direction) {

                cost += options.bendCost();
            }
        }

        cost += (long) grid.getWireUsage(next)

                * options.congestionCost();

        return cost;
    }

    // =========================================
    // A* HEURISTIC
    // =========================================

    private long heuristic(

            GridPoint current,
            GridPoint target

    ) {

        long planarDistance =

                Math.abs(
                        (long) current.x() - target.x()
                )

                + Math.abs(
                        (long) current.y() - target.y()
                );

        long layerDistance = Math.abs(

                (long) current.layer() - target.layer()
        );

        return planarDistance * options.wireCost()

                + layerDistance * options.viaCost();
    }

    // =========================================
    // RECONSTRUCT SEARCH PATH
    // =========================================

    private static List<GridPoint> reconstructPath(

            SearchState target,

            Map<SearchState, SearchState> parents

    ) {

        List<GridPoint> path = new ArrayList<>();

        SearchState current = target;

        while (current != null) {

            path.add(current.point());

            current = parents.get(current);
        }

        Collections.reverse(path);

        return List.copyOf(path);
    }

    // =========================================
    // SINGLE SOURCE A* ROUTING
    // =========================================

    public PathSearchResult findPath(

            RoutingGrid grid,
            BitRef bit,
            GridPoint source,
            GridPoint target

    ) {

        return findPath(

                grid,

                bit,

                Set.of(source),

                target
        );
    }

    // =========================================
    // MULTI-SOURCE 3D A* ROUTING
    // =========================================

    public PathSearchResult findPath(

            RoutingGrid grid,
            BitRef bit,
            Set<GridPoint> sources,
            GridPoint target

    ) {

        Objects.requireNonNull(grid);
        Objects.requireNonNull(bit);
        Objects.requireNonNull(sources);
        Objects.requireNonNull(target);

        if (sources.isEmpty()

                || !grid.canTraverse(target, bit)) {

            return new PathSearchResult(

                    false, false, List.of(), 0, 0
            );
        }

        PriorityQueue<SearchEntry> open =
                new PriorityQueue<>(

                        Comparator
                                .comparingLong(SearchEntry::f)
                                .thenComparingLong(SearchEntry::h)
                                .thenComparingLong(SearchEntry::sequence)
                );

        Map<SearchState, Long> bestCosts =
                new HashMap<>();

        Map<SearchState, SearchState> parents =
                new HashMap<>();

        long sequence = 0;

        List<GridPoint> orderedSources =
                new ArrayList<>(sources);

        orderedSources.sort(
                MultiLayerRouter::comparePoints
        );

        for (GridPoint source : orderedSources) {

            if (!grid.canTraverse(source, bit)) {

                continue;
            }

            SearchState state = new SearchState(

                    source,

                    Direction.NONE
            );

            bestCosts.put(state, 0L);

            open.add(

                    new SearchEntry(

                            state,

                            0,

                            heuristic(source, target),

                            sequence++
                    )
            );
        }

        int expanded = 0;

        while (!open.isEmpty()) {

            SearchEntry entry = open.poll();

            SearchState current = entry.state();

            long knownCost = bestCosts.getOrDefault(

                    current,

                    Long.MAX_VALUE
            );

            if (entry.g() != knownCost) {

                continue;
            }

            if (current.point().equals(target)) {

                List<GridPoint> path = reconstructPath(

                        current,

                        parents
                );

                if (!grid.isValidPath(bit, path)) {

                    return new PathSearchResult(

                            false,

                            false,

                            List.of(),

                            0,

                            expanded
                    );
                }

                return new PathSearchResult(

                        true,

                        false,

                        path,

                        entry.g(),

                        expanded
                );
            }

            if (expanded >= options.searchLimit()) {

                return new PathSearchResult(

                        false,

                        true,

                        List.of(),

                        0,

                        expanded
                );
            }

            expanded++;

            for (GridPoint neighbor
                    : grid.getTraversableNeighbors(

                            current.point(),

                            bit
                    )) {

                // Respect configured movement rules.

                if (!grid.getConfig().canMove(

                        current.point().x(),

                        current.point().y(),

                        current.point().layer(),

                        neighbor.x(),

                        neighbor.y(),

                        neighbor.layer()
                )) {

                    continue;
                }

                SearchState next = new SearchState(

                        neighbor,

                        getDirection(

                                current.point(),

                                neighbor
                        )
                );

                long tentativeCost =

                        entry.g()

                        + calculateMovementCost(

                                grid,

                                current,

                                neighbor
                        );

                if (tentativeCost >=

                        bestCosts.getOrDefault(

                                next,

                                Long.MAX_VALUE
                        )) {

                    continue;
                }

                bestCosts.put(next, tentativeCost);

                parents.put(next, current);

                open.add(

                        new SearchEntry(

                                next,

                                tentativeCost,

                                heuristic(neighbor, target),

                                sequence++
                        )
                );
            }
        }

        return new PathSearchResult(

                false,

                false,

                List.of(),

                0,

                expanded
        );
    }

    // =========================================
    // DISTANCE FROM ROUTING TREE
    // =========================================

    private long distanceFromTree(

            Set<GridPoint> tree,
            GridPoint target

    ) {

        long minimum = Long.MAX_VALUE;

        for (GridPoint point : tree) {

            minimum = Math.min(

                    minimum,

                    heuristic(point, target)
            );
        }

        return minimum;
    }

    // =========================================
    // AUTOMATIC MULTI-PIN NET ROUTING
    // =========================================

    public NetRouteResult routeNet(

            RoutingGrid grid,
            RoutingNet net

    ) {

        Objects.requireNonNull(grid);
        Objects.requireNonNull(net);

        if (!net.isRoutable()) {

            return new NetRouteResult(

                    net,

                    RouteStatus.SKIPPED,

                    List.of(),

                    List.of(),

                    List.of(),

                    0,

                    0
            );
        }

        if (!net.isReadyForRouting(grid.getConfig())) {

            return new NetRouteResult(

                    net,

                    RouteStatus.UNROUTABLE,

                    List.of(),

                    List.of(),

                    net.getSinks(),

                    0,

                    0
            );
        }

        // Remove any previous route for this net.

        grid.releaseNet(net);

        RoutingPin driver = net.getPrimaryDriver()
                .orElseThrow();

        Set<GridPoint> tree = new LinkedHashSet<>();

        tree.add(driver.getLocation());

        List<RoutingPin> pending =
                new ArrayList<>(net.getSinks());

        List<RoutingPin> connected =
                new ArrayList<>();

        List<RoutingPin> failed =
                new ArrayList<>();

        List<List<GridPoint>> paths =
                new ArrayList<>();

        long totalCost = 0;

        long expandedNodes = 0;

        boolean limitReached = false;

        while (!pending.isEmpty()) {

            // Connect the nearest remaining sink
            // to the existing routing tree.

            pending.sort(

                    Comparator

                            .comparingLong(
                                    (RoutingPin pin) ->

                                            distanceFromTree(

                                                    tree,

                                                    pin.getLocation()
                                            )
                            )

                            .thenComparing(
                                    RoutingPin::getDisplayName
                            )
            );

            RoutingPin sink = pending.remove(0);

            if (tree.contains(sink.getLocation())) {

                connected.add(sink);

                continue;
            }

            PathSearchResult search = findPath(

                    grid,

                    net.getBit(),

                    tree,

                    sink.getLocation()
            );

            expandedNodes += search.expandedNodes();

            if (!search.found()) {

                failed.add(sink);

                limitReached |= search.searchLimitReached();

                continue;
            }

            if (!grid.reservePath(net, search.path())) {

                failed.add(sink);

                continue;
            }

            paths.add(search.path());

            tree.addAll(search.path());

            connected.add(sink);

            totalCost += search.cost();
        }

        // Retry failed sinks after the tree has grown.

        List<RoutingPin> retry =
                new ArrayList<>(failed);

        failed.clear();

        for (RoutingPin sink : retry) {

            if (tree.contains(sink.getLocation())) {

                connected.add(sink);

                continue;
            }

            PathSearchResult search = findPath(

                    grid,

                    net.getBit(),

                    tree,

                    sink.getLocation()
            );

            expandedNodes += search.expandedNodes();

            if (search.found()

                    && grid.reservePath(

                            net,

                            search.path()
                    )) {

                paths.add(search.path());

                tree.addAll(search.path());

                connected.add(sink);

                totalCost += search.cost();

            } else {

                failed.add(sink);

                limitReached |= search.searchLimitReached();
            }
        }

        // A branch may have passed through
        // another sink belonging to this net.

        List<RoutingPin> recovered =
                new ArrayList<>();

        for (RoutingPin sink : failed) {

            if (tree.contains(sink.getLocation())) {

                recovered.add(sink);
            }
        }

        failed.removeAll(recovered);

        connected.addAll(recovered);

        RouteStatus status;

        if (failed.isEmpty()) {

            status = RouteStatus.ROUTED;

        } else if (!connected.isEmpty()) {

            status = RouteStatus.PARTIALLY_ROUTED;

        } else if (limitReached) {

            status = RouteStatus.SEARCH_LIMIT_REACHED;

        } else {

            status = RouteStatus.UNROUTABLE;
        }

        return new NetRouteResult(

                net,

                status,

                paths,

                connected,

                failed,

                totalCost,

                expandedNodes
        );
    }

    // =========================================
    // ROUTING PASS
    // =========================================

    private record RoutingPass(

            RoutingGrid grid,

            List<NetRouteResult> results

    ) {

        public int getRoutedCount() {

            return (int) results.stream()

                    .filter(NetRouteResult::isFullyRouted)

                    .count();
        }

        public int getConnectedCount() {

            return results.stream()

                    .mapToInt(
                            NetRouteResult::getConnectedSinkCount
                    )

                    .sum();
        }

        public long getWireLength() {

            return results.stream()

                    .mapToLong(
                            NetRouteResult::getWireLength
                    )

                    .sum();
        }

        public int getViaCount() {

            return results.stream()

                    .mapToInt(
                            NetRouteResult::getViaCount
                    )

                    .sum();
        }

        public boolean isBetterThan(RoutingPass other) {

            if (getRoutedCount()
                    != other.getRoutedCount()) {

                return getRoutedCount()
                        > other.getRoutedCount();
            }

            if (getConnectedCount()
                    != other.getConnectedCount()) {

                return getConnectedCount()
                        > other.getConnectedCount();
            }

            long score = getWireLength()

                    + 8L * getViaCount();

            long otherScore = other.getWireLength()

                    + 8L * other.getViaCount();

            return score < otherScore;
        }
    }

    // =========================================
    // ROUTE COMPLETE PHYSICAL NETLIST
    // =========================================

    public DesignRoutingResult route(

            PhysicalNetlist netlist

    ) {

        Objects.requireNonNull(netlist);

        if (!netlist.isValid()) {

            throw new IllegalArgumentException(

                    "Invalid physical netlist: "

                            + netlist.getErrors()
            );
        }

        long start = System.nanoTime();

        List<RoutingNet> order =

                new ArrayList<>(

                        netlist.getRoutableNets()
                );

        RoutingPass best = null;

        int completedPasses = 0;

        for (int pass = 0;

                pass < options.routingPasses();

                pass++) {

            // Rebuild grid for every pass.
            // Previous candidate remains untouched.

            RoutingGrid grid =

                    RoutingGrid.fromPhysicalNetlist(
                            netlist
                    );

            List<NetRouteResult> results =
                    new ArrayList<>();

            for (RoutingNet net : order) {

                results.add(

                        routeNet(grid, net)
                );
            }

            for (RoutingNet net
                    : netlist.getNonRoutableNets()) {

                results.add(

                        routeNet(grid, net)
                );
            }

            RoutingPass candidate = new RoutingPass(

                    grid,

                    List.copyOf(results)
            );

            completedPasses++;

            if (best == null

                    || candidate.isBetterThan(best)) {

                best = candidate;
            }

            if (candidate.getRoutedCount()
                    == order.size()) {

                break;
            }

            // Prioritize incomplete nets
            // in the next routing pass.

            Set<BitRef> failedBits =
                    new HashSet<>();

            for (NetRouteResult result : results) {

                if (result.net().isRoutable()

                        && !result.isFullyRouted()) {

                    failedBits.add(

                            result.net().getBit()
                    );
                }
            }

            order.sort(

                    (first, second) -> {

                        boolean firstFailed =
                                failedBits.contains(
                                        first.getBit()
                                );

                        boolean secondFailed =
                                failedBits.contains(
                                        second.getBit()
                                );

                        if (firstFailed != secondFailed) {

                            return firstFailed ? -1 : 1;
                        }

                        return RoutingNet.compareRoutingPriority(

                                first,

                                second
                        );
                    }
            );
        }

        Objects.requireNonNull(best);

        return new DesignRoutingResult(

                netlist,

                best.grid(),

                best.results(),

                completedPasses,

                System.nanoTime() - start
        );
    }

    // =========================================
    // ROUTE DIRECTLY FROM YOSYS DESIGN
    // =========================================

    public DesignRoutingResult route(

            YosysDesign design

    ) {

        return route(

                PhysicalNetlistBuilder.build(design)
        );
    }

    // =========================================
    // ELECTRICAL CONNECTIVITY CHECK
    // =========================================

    public static boolean verifyConnectedSinks(

            NetRouteResult result

    ) {

        if (result.status() == RouteStatus.SKIPPED) {

            return true;
        }

        Optional<RoutingPin> driver =
                result.net().getPrimaryDriver();

        if (driver.isEmpty()) {

            return false;
        }

        Map<GridPoint, Set<GridPoint>> adjacency =
                new HashMap<>();

        for (RoutingEdge edge
                : result.getUniqueEdges()) {

            adjacency.computeIfAbsent(

                    edge.first(),

                    ignored -> new HashSet<>()

            ).add(edge.second());

            adjacency.computeIfAbsent(

                    edge.second(),

                    ignored -> new HashSet<>()

            ).add(edge.first());
        }

        Set<GridPoint> visited =
                new HashSet<>();

        java.util.ArrayDeque<GridPoint> queue =
                new java.util.ArrayDeque<>();

        GridPoint start =
                driver.get().getLocation();

        visited.add(start);

        queue.add(start);

        while (!queue.isEmpty()) {

            GridPoint current = queue.removeFirst();

            for (GridPoint next

                    : adjacency.getOrDefault(

                            current,

                            Set.of()
                    )) {

                if (visited.add(next)) {

                    queue.addLast(next);
                }
            }
        }

        for (RoutingPin sink
                : result.connectedSinks()) {

            if (!visited.contains(
                    sink.getLocation()
            )) {

                return false;
            }
        }

        for (RoutingPin sink
                : result.failedSinks()) {

            if (visited.contains(
                    sink.getLocation()
            )) {

                return false;
            }
        }

        Set<RoutingPin> accounted =
                new HashSet<>(

                        result.connectedSinks()
                );

        accounted.addAll(
                result.failedSinks()
        );

        return accounted.equals(

                new HashSet<>(

                        result.net().getSinks()
                )
        )

                && result.connectedSinks().size()

                + result.failedSinks().size()

                == result.net().getSinkCount()

                && visited.containsAll(
                        result.getUniquePoints()
                );
    }

    // =========================================
    // TEST UTILITIES
    // =========================================

    private static int passedTests;

    private static int failedTests;

    private static void require(

            boolean condition,

            String message

    ) {

        if (!condition) {

            throw new AssertionError(message);
        }
    }

    private static void runTest(

            String name,

            Runnable action

    ) {

        int number = passedTests + failedTests + 1;

        try {

            action.run();

            passedTests++;

            System.out.printf(

                    "TEST %02d PASSED | %s%n",

                    number,

                    name
            );

        } catch (Exception | AssertionError exception) {

            failedTests++;

            System.out.printf(

                    "TEST %02d FAILED | %s%n",

                    number,

                    name
            );

            System.out.println(

                    "Reason: " + exception.getMessage()
            );

            exception.printStackTrace(System.out);
        }
    }

    private static YosysDesign loadDesign(

            String module

    ) throws IOException {

        Path path = Path.of(

                System.getProperty("user.home"),

                "Documents",

                "SiliconRoute_EDA",

                module + ".json"
        );

        return new YosysNetlistImporter()

                .importNetlist(path);
    }

    // =========================================
    // MAIN TEST PROGRAM
    // =========================================

    public static void main(String[] args)

            throws IOException {

        passedTests = 0;

        failedTests = 0;

        System.out.println(
                "=========================================="
        );

        System.out.println(
                "SILICONROUTE V13 - MULTILAYER A* ROUTER"
        );

        System.out.println(
                "Development: Day 14 - Step 6"
        );

        System.out.println(
                "=========================================="
        );

        MultiLayerRouter router =
                new MultiLayerRouter();

        RoutingConfig config =

                RoutingConfig.createDefault()

                        .withLayerCount(2);

        BitRef signal10 = BitRef.signal(10);

        BitRef signal20 = BitRef.signal(20);

        GridPoint source =

                new GridPoint(10, 10, 0);

        GridPoint target =

                new GridPoint(20, 10, 0);

        // =====================================
        // TEST 1
        // =====================================

        runTest("Default router configuration", () -> {

            require(

                    router.getOptions().searchLimit()
                            == 250000,

                    "Search limit mismatch"
            );

            require(

                    router.getOptions().routingPasses()
                            == 3,

                    "Routing pass mismatch"
            );
        });

        // =====================================
        // TEST 2
        // =====================================

        runTest("Straight horizontal A* path", () -> {

            RoutingGrid grid =
                    new RoutingGrid(config);

            PathSearchResult result =

                    router.findPath(

                            grid,

                            signal10,

                            source,

                            target
                    );

            require(
                    result.found(),
                    "Path not found"
            );

            require(
                    result.getWireLength() == 10,
                    "Wire length mismatch"
            );

            require(
                    result.getViaCount() == 0,
                    "Unexpected via"
            );

            require(
                    result.cost() == 10,
                    "Routing cost mismatch"
            );
        });

        // =====================================
        // TEST 3
        // =====================================

        runTest("Source equals target", () -> {

            PathSearchResult result =

                    router.findPath(

                            new RoutingGrid(config),

                            signal10,

                            source,

                            source
                    );

            require(
                    result.found(),
                    "Single-node path rejected"
            );

            require(
                    result.path().size() == 1,
                    "Path size mismatch"
            );

            require(
                    result.cost() == 0,
                    "Unexpected cost"
            );
        });

        // =====================================
        // TEST 4
        // =====================================

        runTest("Obstacle avoidance", () -> {

            RoutingGrid grid =
                    new RoutingGrid(config);

            grid.addObstacleRectangle(

                    14, 9, 3, 3
            );

            PathSearchResult result =

                    router.findPath(

                            grid,

                            signal10,

                            source,

                            target
                    );

            require(
                    result.found(),
                    "Obstacle detour failed"
            );

            require(
                    result.getWireLength() > 10,
                    "Obstacle was not avoided"
            );

            require(

                    grid.isValidPath(

                            signal10,

                            result.path()
                    ),

                    "Invalid obstacle detour"
            );
        });

        // =====================================
        // TEST 5
        // =====================================

        runTest("Metal layer transition", () -> {

            RoutingGrid grid =
                    new RoutingGrid(config);

            GridPoint upper =

                    new GridPoint(10, 10, 1);

            PathSearchResult result =

                    router.findPath(

                            grid,

                            signal10,

                            source,

                            upper
                    );

            require(
                    result.found(),
                    "Via path not found"
            );

            require(
                    result.getViaCount() == 1,
                    "Via count mismatch"
            );

            require(
                    result.getWireLength() == 0,
                    "Unexpected planar wire"
            );

            require(
                    result.cost() == 8,
                    "Via cost mismatch"
            );
        });

        // =====================================
        // TEST 6
        // =====================================

        runTest("Blocked target rejection", () -> {

            RoutingGrid grid =
                    new RoutingGrid(config);

            grid.addObstacle(target);

            require(

                    !router.findPath(

                            grid,

                            signal10,

                            source,

                            target

                    ).found(),

                    "Blocked target accepted"
            );
        });

        // =====================================
        // TEST 7
        // =====================================

        runTest("Blocked source rejection", () -> {

            RoutingGrid grid =
                    new RoutingGrid(config);

            grid.addObstacle(source);

            require(

                    !router.findPath(

                            grid,

                            signal10,

                            source,

                            target

                    ).found(),

                    "Blocked source accepted"
            );
        });

        // =====================================
        // TEST 8
        // =====================================

        runTest("Foreign wire avoidance", () -> {

            RoutingGrid grid =
                    new RoutingGrid(config);

            GridPoint obstacle =

                    new GridPoint(15, 10, 0);

            grid.reservePath(

                    signal20,

                    List.of(obstacle)
            );

            PathSearchResult result =

                    router.findPath(

                            grid,

                            signal10,

                            source,

                            target
                    );

            require(
                    result.found(),
                    "Alternative path not found"
            );

            require(

                    !result.path().contains(obstacle),

                    "Foreign wire collision"
            );
        });

        // =====================================
        // TEST 9
        // =====================================

        runTest("Foreign pin protection", () -> {

            RoutingGrid grid =
                    new RoutingGrid(config);

            RoutingPin pin =

                    RoutingPin.createGatePin(

                            "foreign_gate",

                            "A",

                            0,

                            "input",

                            signal20,

                            15,

                            10,

                            0
                    );

            grid.registerPin(pin);

            PathSearchResult result =

                    router.findPath(

                            grid,

                            signal10,

                            source,

                            target
                    );

            require(
                    result.found(),
                    "Pin avoidance failed"
            );

            require(

                    !result.path().contains(
                            pin.getLocation()
                    ),

                    "Foreign pin accessed"
            );
        });

        // =====================================
        // TEST 10
        // =====================================

        runTest("Multi-source A* search", () -> {

            RoutingGrid grid =
                    new RoutingGrid(config);

            GridPoint closer =

                    new GridPoint(18, 10, 0);

            PathSearchResult result =

                    router.findPath(

                            grid,

                            signal10,

                            Set.of(source, closer),

                            target
                    );

            require(
                    result.found(),
                    "Multi-source path not found"
            );

            require(

                    result.path().get(0).equals(closer),

                    "Nearest source not selected"
            );

            require(
                    result.getWireLength() == 2,
                    "Multi-source wire length mismatch"
            );
        });

        // =====================================
        // TEST 11
        // =====================================

        runTest("Search limit enforcement", () -> {

            MultiLayerRouter limited =

                    new MultiLayerRouter(

                            new RouterOptions(

                                    1, 1, 1, 8, 3, 2, 5
                            )
                    );

            PathSearchResult result =

                    limited.findPath(

                            new RoutingGrid(config),

                            signal10,

                            source,

                            target
                    );

            require(
                    !result.found(),
                    "Search limit ignored"
            );

            require(
                    result.searchLimitReached(),
                    "Search limit status missing"
            );
        });

        // =====================================
        // TEST 12
        // =====================================

        runTest("Completely isolated source", () -> {

            RoutingGrid grid =
                    new RoutingGrid(config);

            for (GridPoint neighbor
                    : grid.getNeighbors(source)) {

                grid.addObstacle(neighbor);
            }

            PathSearchResult result =

                    router.findPath(

                            grid,

                            signal10,

                            source,

                            target
                    );

            require(
                    !result.found(),
                    "Impossible path accepted"
            );

            require(
                    !result.searchLimitReached(),
                    "Incorrect search limit status"
            );
        });

        // =====================================
        // TEST 13
        // =====================================

        runTest("Search does not modify grid", () -> {

            RoutingGrid grid =
                    new RoutingGrid(config);

            router.findPath(

                    grid,

                    signal10,

                    source,

                    target
            );

            require(

                    grid.getOccupiedNodeCount() == 0,

                    "Search unexpectedly reserved wires"
            );
        });

        // =====================================
        // TEST 14
        // =====================================

        runTest("Deterministic A* path", () -> {

            RoutingGrid grid =
                    new RoutingGrid(config);

            PathSearchResult first =

                    router.findPath(

                            grid, signal10, source, target
                    );

            PathSearchResult second =

                    router.findPath(

                            grid, signal10, source, target
                    );

            require(

                    first.path().equals(second.path()),

                    "Non-deterministic path"
            );
        });

        // =====================================
        // TEST 15
        // =====================================

        runTest("Undirected routing edge identity", () -> {

            GridPoint next =

                    new GridPoint(11, 10, 0);

            RoutingEdge first =

                    new RoutingEdge(source, next);

            RoutingEdge second =

                    new RoutingEdge(next, source);

            require(
                    first.equals(second),
                    "Duplicate edge representation"
            );
        });

        // =====================================
        // TEST 16
        // =====================================

        runTest("Automatic multi-pin net routing", () -> {

            RoutingGrid grid =
                    new RoutingGrid(config);

            RoutingPin driver =

                    RoutingPin.createGatePin(

                            "driver_gate",

                            "Y",

                            0,

                            "output",

                            signal10,

                            10,

                            10,

                            0
                    );

            RoutingPin sink1 =

                    RoutingPin.createGatePin(

                            "sink_gate_1",

                            "A",

                            0,

                            "input",

                            signal10,

                            20,

                            10,

                            0
                    );

            RoutingPin sink2 =

                    RoutingPin.createGatePin(

                            "sink_gate_2",

                            "A",

                            0,

                            "input",

                            signal10,

                            20,

                            15,

                            0
                    );

            grid.registerPin(driver);

            grid.registerPin(sink1);

            grid.registerPin(sink2);

            RoutingNet net = new RoutingNet(

                    "multi_pin_signal",

                    signal10,

                    List.of(driver, sink1, sink2)
            );

            NetRouteResult result =

                    router.routeNet(grid, net);

            require(
                    result.isFullyRouted(),
                    "Multi-pin routing failed"
            );

            require(
                    result.getConnectedSinkCount() == 2,
                    "Sink connection mismatch"
            );

            require(
                    verifyConnectedSinks(result),
                    "Disconnected routing tree"
            );

            require(
                    grid.isValid(),
                    "Invalid routed grid"
            );
        });

        // =====================================
        // TEST 17
        // =====================================

        runTest("Preferred metal direction cost", () -> {

            RoutingGrid grid =
                    new RoutingGrid(config);

            GridPoint verticalTarget =

                    new GridPoint(10, 11, 0);

            PathSearchResult result =

                    router.findPath(

                            grid,

                            signal10,

                            source,

                            verticalTarget
                    );

            require(
                    result.found(),
                    "Vertical path not found"
            );

            require(
                    result.cost() == 4,
                    "Non-preferred direction cost mismatch"
            );
        });

        // =====================================
        // TEST 18
        // =====================================

        runTest("Path reservation after A* search", () -> {

            RoutingGrid grid =
                    new RoutingGrid(config);

            PathSearchResult result =

                    router.findPath(

                            grid,

                            signal10,

                            source,

                            target
                    );

            require(

                    grid.reservePath(

                            signal10,

                            result.path()
                    ),

                    "A* path reservation failed"
            );

            require(

                    grid.getOccupiedNodeCount() == 11,

                    "Occupied node count mismatch"
            );

            require(
                    grid.isValid(),
                    "Grid integrity failure"
            );
        });

        // =====================================
        // REAL HARDWARE ROUTING
        // =====================================

        String[] modules = {

                "simple_and",

                "half_adder",

                "full_adder",

                "ripple_carry_adder",

                "alu_4bit"
        };

        int[] expectedPins = {

                6, 10, 20, 74, 375
        };

        int[] expectedNets = {

                3, 4, 8, 29, 130
        };

        Map<String, DesignRoutingResult> hardwareResults =
                new LinkedHashMap<>();

        System.out.println();

        System.out.println(
                "STARTING REAL HARDWARE AUTOMATIC ROUTING"
        );

        System.out.println(
                "------------------------------------------"
        );

        for (String module : modules) {

            System.out.println();

            System.out.println(
                    "Routing hardware: " + module
            );

            YosysDesign design = loadDesign(module);

            DesignRoutingResult result =

                    router.route(design);

            hardwareResults.put(module, result);

            result.displaySummary();
        }

        // =====================================
        // TESTS 19-23
        // =====================================

        for (int i = 0; i < modules.length; i++) {

            final int index = i;

            runTest(

                    modules[index] + " routing integration",

                    () -> {

                DesignRoutingResult result =

                        hardwareResults.get(
                                modules[index]
                        );

                require(

                        result.getNetlist().getPinCount()
                                == expectedPins[index],

                        "Physical pin count mismatch"
                );

                require(

                        result.getNetlist().getSignalNetCount()
                                == expectedNets[index],

                        "Signal net count mismatch"
                );

                require(

                        result.getTotalNetCount()

                                == result.getNetlist()
                                        .getNetCount(),

                        "Missing routing result"
                );

                require(
                        result.isGridValid(),
                        "Invalid routing grid"
                );

                require(

                        result.getRoutedNetCount() > 0,

                        "No nets successfully routed"
                );
            });
        }

        // =====================================
        // TEST 24
        // =====================================

        runTest("Simple AND fully routed", () -> {

            DesignRoutingResult result =

                    hardwareResults.get("simple_and");

            require(
                    result.isFullyRouted(),
                    "Simple AND routing incomplete"
            );

            require(
                    result.getRoutedNetCount() == 3,
                    "AND routed net count mismatch"
            );
        });

        // =====================================
        // TEST 25
        // =====================================

        runTest("All reported sink connections valid", () -> {

            for (DesignRoutingResult result
                    : hardwareResults.values()) {

                for (NetRouteResult netResult
                        : result.getResults()) {

                    require(

                            verifyConnectedSinks(netResult),

                            "Connectivity failure: "

                                    + netResult.net().getName()
                    );
                }
            }
        });

        // =====================================
        // TEST 26
        // =====================================

        runTest("No cross-net wire collisions", () -> {

            for (DesignRoutingResult result
                    : hardwareResults.values()) {

                Map<GridPoint, BitRef> owners =
                        new HashMap<>();

                for (NetRouteResult netResult
                        : result.getResults()) {

                    for (GridPoint point
                            : netResult.getUniquePoints()) {

                        BitRef previous =

                                owners.putIfAbsent(

                                        point,

                                        netResult.net().getBit()
                                );

                        require(

                                previous == null

                                || previous.equals(
                                        netResult.net().getBit()
                                ),

                                "Cross-net collision"
                        );
                    }
                }

                require(

                        owners.equals(

                                result.getGrid().getWireOwners()
                        ),

                        "Wire ownership mismatch"
                );
            }
        });

        // =====================================
        // TEST 27
        // =====================================

        runTest("No obstacle violations", () -> {

            for (DesignRoutingResult result
                    : hardwareResults.values()) {

                RoutingGrid grid = result.getGrid();

                for (GridPoint point
                        : grid.getWireOwners().keySet()) {

                    require(

                            !grid.isBlocked(point),

                            "Wire overlaps gate obstacle"
                    );
                }
            }
        });

        // =====================================
        // TEST 28
        // =====================================

        runTest("Routing movement legality", () -> {

            for (DesignRoutingResult result
                    : hardwareResults.values()) {

                for (NetRouteResult netResult
                        : result.getResults()) {

                    for (RoutingEdge edge
                            : netResult.getUniqueEdges()) {

                        GridPoint first = edge.first();

                        GridPoint second = edge.second();

                        require(

                                result.getGrid()
                                        .getConfig()
                                        .canMove(

                                                first.x(),

                                                first.y(),

                                                first.layer(),

                                                second.x(),

                                                second.y(),

                                                second.layer()
                                        ),

                                "Illegal routing movement"
                        );
                    }
                }
            }
        });

        // =====================================
        // TEST 29
        // =====================================

        runTest("Unique via accounting", () -> {

            for (DesignRoutingResult result
                    : hardwareResults.values()) {

                require(

                        result.getTotalViaCount()

                                == result.getGrid().getViaCount(),

                        "Via count mismatch"
                );
            }
        });

        // =====================================
        // TEST 30
        // =====================================

        runTest("Routing success rate consistency", () -> {

            for (DesignRoutingResult result
                    : hardwareResults.values()) {

                require(

                        result.getRoutingSuccessRate() >= 0

                        && result.getRoutingSuccessRate() <= 100,

                        "Invalid success rate"
                );

                require(

                        result.getRoutedNetCount()

                        + result.getFailedNetCount()

                        == result.getRoutableNetCount(),

                        "Net accounting mismatch"
                );
            }
        });

        // =====================================
        // TEST 31
        // =====================================

        runTest("Routing pass limit", () -> {

            for (DesignRoutingResult result
                    : hardwareResults.values()) {

                require(

                        result.getCompletedPasses() >= 1

                        && result.getCompletedPasses()

                        <= router.getOptions().routingPasses(),

                        "Routing pass limit violated"
                );
            }
        });

        // =====================================
        // TEST 32
        // =====================================

        runTest("Original physical netlists preserved", () -> {

            for (DesignRoutingResult result
                    : hardwareResults.values()) {

                require(

                        result.getNetlist().isValid(),

                        "Physical netlist became invalid"
                );

                require(

                        result.getNetlist().getPinCollisionCount()
                                == 0,

                        "Physical pin collision"
                );
            }
        });

        // =====================================
        // TEST 33
        // =====================================

        runTest("Combined hardware connectivity preserved", () -> {

            int totalPins =

                    hardwareResults.values()

                            .stream()

                            .mapToInt(result ->

                                    result.getNetlist()
                                            .getPinCount()
                            )

                            .sum();

            int totalNets =

                    hardwareResults.values()

                            .stream()

                            .mapToInt(result ->

                                    result.getNetlist()
                                            .getSignalNetCount()
                            )

                            .sum();

            require(
                    totalPins == 485,
                    "Combined pin count mismatch"
            );

            require(
                    totalNets == 174,
                    "Combined signal net count mismatch"
            );
        });

        // =====================================
        // COMBINED HARDWARE REPORT
        // =====================================

        System.out.println();

        System.out.println(
                "=========================================================================="
        );

        System.out.println(
                "COMBINED REAL HARDWARE AUTOMATIC ROUTING RESULTS"
        );

        System.out.println(
                "=========================================================================="
        );

        System.out.printf(

                "%-22s %6s %6s %6s %8s %6s %9s%n",

                "Hardware",

                "Nets",

                "Routed",

                "Failed",

                "Wire",

                "Vias",

                "Success"
        );

        int totalRoutable = 0;

        int totalRouted = 0;

        int totalFailed = 0;

        long totalWireLength = 0;

        int totalVias = 0;

        int totalConnectedSinks = 0;

        int totalFailedSinks = 0;

        for (DesignRoutingResult result
                : hardwareResults.values()) {

            System.out.printf(

                    java.util.Locale.US,

                    "%-22s %6d %6d %6d %8d %6d %8.2f%%%n",

                    result.getModuleName(),

                    result.getRoutableNetCount(),

                    result.getRoutedNetCount(),

                    result.getFailedNetCount(),

                    result.getTotalWireLength(),

                    result.getTotalViaCount(),

                    result.getRoutingSuccessRate()
            );

            totalRoutable +=

                    result.getRoutableNetCount();

            totalRouted +=

                    result.getRoutedNetCount();

            totalFailed +=

                    result.getFailedNetCount();

            totalWireLength +=

                    result.getTotalWireLength();

            totalVias +=

                    result.getTotalViaCount();

            totalConnectedSinks +=

                    result.getConnectedSinkCount();

            totalFailedSinks +=

                    result.getFailedSinkCount();
        }

        System.out.println();

        System.out.println(
                "Hardware designs: " + hardwareResults.size()
        );

        System.out.println(
                "Total routable nets: " + totalRoutable
        );

        System.out.println(
                "Total fully routed nets: " + totalRouted
        );

        System.out.println(
                "Total incomplete nets: " + totalFailed
        );

        System.out.println(
                "Total connected sinks: " + totalConnectedSinks
        );

        System.out.println(
                "Total failed sinks: " + totalFailedSinks
        );

        System.out.println(
                "Total unique wire length: " + totalWireLength
        );

        System.out.println(
                "Total unique vias: " + totalVias
        );

        double successRate = totalRoutable == 0

                ? 0.0

                : totalRouted * 100.0 / totalRoutable;

        System.out.printf(

                java.util.Locale.US,

                "Combined routing success rate: %.2f%%%n",

                successRate
        );

        // =====================================
        // FINAL TEST REPORT
        // =====================================

        System.out.println();

        System.out.println(
                "=========================================="
        );

        System.out.println(
                "FINAL MULTILAYER ROUTER TEST REPORT"
        );

        System.out.println(
                "=========================================="
        );

        int totalTests = passedTests + failedTests;

        System.out.println(
                "Total tests: " + totalTests
        );

        System.out.println(
                "Passed tests: " + passedTests
        );

        System.out.println(
                "Failed tests: " + failedTests
        );

        System.out.printf(

                java.util.Locale.US,

                "Pass rate: %.2f%%%n",

                passedTests * 100.0 / totalTests
        );

        if (failedTests == 0) {

            System.out.println();

            System.out.println(
                    "ALL 33 MULTILAYER ROUTER TESTS PASSED!"
            );

            System.out.println(
                    "3D A* PATHFINDING: VERIFIED"
            );

            System.out.println(
                    "MULTI-SOURCE SEARCH: VERIFIED"
            );

            System.out.println(
                    "MULTI-PIN NET ROUTING: VERIFIED"
            );

            System.out.println(
                    "OBSTACLE AVOIDANCE: VERIFIED"
            );

            System.out.println(
                    "METAL LAYER TRANSITIONS: VERIFIED"
            );

            System.out.println(
                    "VIA COST OPTIMIZATION: VERIFIED"
            );

            System.out.println(
                    "CROSS-NET COLLISION PREVENTION: VERIFIED"
            );

            System.out.println(
                    "REPORTED SINK CONNECTIVITY: VERIFIED"
            );

            System.out.println(
                    "ALL FIVE REAL HARDWARE DESIGNS: PROCESSED"
            );

            System.out.println(
                    "174 SIGNAL NETS: PRESERVED"
            );

            System.out.println(
                    "485 PHYSICAL PINS: PRESERVED"
            );

            System.out.println(

                    "SUPPORTED SIGNAL ROUTING: "

                            + (totalFailed == 0

                            ? "COMPLETE"

                            : "INCOMPLETE - OPTIMIZATION REQUIRED")
            );

            System.out.println(
                    "REAL HARDWARE AUTOMATIC ROUTING: PERFORMED"
            );

            System.out.println();

            System.out.println(
                    "DAY 14 STEP 6 COMPLETE!"
            );

            System.out.println();

            System.out.println(
                    "NEXT: RoutingResult.java"
            );

        } else {

            throw new AssertionError(

                    "Multilayer router tests failed"
            );
        }

        System.out.println(
                "=========================================="
        );
    }
}