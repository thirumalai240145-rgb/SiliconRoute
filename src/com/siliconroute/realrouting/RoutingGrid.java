package com.siliconroute.realrouting;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

import com.siliconroute.eda.YosysCell.BitRef;
import com.siliconroute.eda.YosysDesign;
import com.siliconroute.eda.YosysNetlistImporter;

import com.siliconroute.floorplan.RealGatePlacer.PlacedGate;

import com.siliconroute.realrouting.RoutingPin.GridPoint;
import com.siliconroute.realrouting.PhysicalNetlistBuilder.PhysicalNetlist;

public final class RoutingGrid {

    // =========================================
    // GRID NODE STATUS
    // =========================================

    public enum NodeStatus {

        FREE,

        BLOCKED,

        PIN,

        OCCUPIED,

        OUT_OF_BOUNDS
    }

    // =========================================
    // GRID STATISTICS
    // =========================================

    public record GridStatistics(

            long totalNodes,

            long blockedNodes,

            long pinNodes,

            long occupiedNodes,

            long occupiedPinNodes,

            long freeNodes,

            long totalWireUsage,

            int maximumUsage,

            int congestedNodes,

            int routedNetCount

    ) {

        public double getOccupancyPercentage() {

            long available =
                    totalNodes - blockedNodes;

            if (available == 0) {

                return 0.0;
            }

            return (occupiedNodes + occupiedPinNodes)
                    * 100.0 / available;
        }

        public double getBlockedPercentage() {

            if (totalNodes == 0) {

                return 0.0;
            }

            return blockedNodes
                    * 100.0 / totalNodes;
        }

        public boolean hasConsistentCounts() {

            return totalNodes ==

                    blockedNodes

                    + pinNodes

                    + occupiedNodes

                    + freeNodes;
        }
    }

    // =========================================
    // GRID FIELDS
    // =========================================

    private final RoutingConfig config;

    private final int width;

    private final int height;

    private final int layerCount;

    private final Set<GridPoint> obstacles =
            new HashSet<>();

    private final Map<GridPoint, RoutingPin> pins =
            new LinkedHashMap<>();

    private final Map<GridPoint, BitRef> wireOwners =
            new HashMap<>();

    private final Map<GridPoint, Integer> wireUsage =
            new HashMap<>();

    private final Map<BitRef, List<List<GridPoint>>> routes =
            new LinkedHashMap<>();

    private final Set<GridPoint> viaLocations =
            new HashSet<>();

    // =========================================
    // CONSTRUCTOR
    // =========================================

    public RoutingGrid(RoutingConfig config) {

        this.config =
                Objects.requireNonNull(config);

        this.width =
                config.getGridWidth();

        this.height =
                config.getGridHeight();

        this.layerCount =
                config.getLayerCount();
    }

    // =========================================
    // BUILD GRID FROM REAL PHYSICAL NETLIST
    // =========================================

    public static RoutingGrid fromPhysicalNetlist(
            PhysicalNetlist netlist
    ) {

        Objects.requireNonNull(netlist);

        if (!netlist.isValid()) {

            throw new IllegalArgumentException(
                    "Invalid physical netlist: "
                            + netlist.getErrors()
            );
        }

        RoutingGrid grid =
                new RoutingGrid(
                        netlist.getConfig()
                );

        // Block all gate footprints.

        for (PlacedGate gate
                : netlist.getPlacedGates()) {

            grid.addObstacleRectangle(

                    gate.x(),

                    gate.y(),

                    gate.width(),

                    gate.height()
            );
        }

        // Register legal pin access points.

        for (RoutingPin pin
                : netlist.getPins()) {

            grid.registerPin(pin);
        }

        return grid;
    }

    // =========================================
    // BASIC GETTERS
    // =========================================

    public RoutingConfig getConfig() {

        return config;
    }

    public int getWidth() {

        return width;
    }

    public int getHeight() {

        return height;
    }

    public int getLayerCount() {

        return layerCount;
    }

    public long getTotalNodeCount() {

        return (long) width
                * height
                * layerCount;
    }

    // =========================================
    // BOUNDARY VALIDATION
    // =========================================

    public boolean isInsideGrid(
            int x,
            int y,
            int layer
    ) {

        return config.isValidNode(
                x,
                y,
                layer
        );
    }

    public boolean isInsideGrid(
            GridPoint point
    ) {

        return point != null

                && isInsideGrid(

                        point.x(),

                        point.y(),

                        point.layer()
                );
    }

    private void requireValidPoint(
            GridPoint point
    ) {

        if (!isInsideGrid(point)) {

            throw new IllegalArgumentException(
                    "Grid point outside routing grid: "
                            + point
            );
        }
    }

    // =========================================
    // OBSTACLE MANAGEMENT
    // =========================================

    public void addObstacle(
            GridPoint point
    ) {

        requireValidPoint(point);

        if (pins.containsKey(point)) {

            throw new IllegalStateException(
                    "Cannot block a registered pin"
            );
        }

        if (wireOwners.containsKey(point)) {

            throw new IllegalStateException(
                    "Cannot block an occupied node"
            );
        }

        obstacles.add(point);
    }

    public void addObstacleRectangle(
            int x,
            int y,
            int rectangleWidth,
            int rectangleHeight
    ) {

        if (rectangleWidth <= 0
                || rectangleHeight <= 0) {

            throw new IllegalArgumentException(
                    "Invalid obstacle dimensions"
            );
        }

        long right =
                (long) x + rectangleWidth;

        long bottom =
                (long) y + rectangleHeight;

        if (x < 0 || y < 0

                || right > width

                || bottom > height) {

            throw new IllegalArgumentException(
                    "Obstacle outside routing grid"
            );
        }

        List<GridPoint> pending =
                new ArrayList<>();

        for (int layer = 0;
                layer < layerCount;
                layer++) {

            for (int row = y;
                    row < bottom;
                    row++) {

                for (int column = x;
                        column < right;
                        column++) {

                    GridPoint point =
                            new GridPoint(
                                    column,
                                    row,
                                    layer
                            );

                    if (pins.containsKey(point)

                            || wireOwners.containsKey(point)) {

                        throw new IllegalStateException(
                                "Obstacle intersects pin or wire"
                        );
                    }

                    pending.add(point);
                }
            }
        }

        obstacles.addAll(pending);
    }

    public boolean removeObstacle(
            GridPoint point
    ) {

        requireValidPoint(point);

        return obstacles.remove(point);
    }

    public boolean isBlocked(
            GridPoint point
    ) {

        return obstacles.contains(point);
    }

    public int getBlockedNodeCount() {

        return obstacles.size();
    }

    public Set<GridPoint> getObstacles() {

        return Set.copyOf(obstacles);
    }

    // =========================================
    // PIN REGISTRATION
    // =========================================

    public void registerPin(
            RoutingPin pin
    ) {

        Objects.requireNonNull(pin);

        GridPoint point =
                pin.getLocation();

        requireValidPoint(point);

        if (!pin.isValidPhysicalLocation(config)) {

            throw new IllegalArgumentException(
                    "Invalid physical pin location"
            );
        }

        if (pins.containsKey(point)) {

            throw new IllegalArgumentException(
                    "Duplicate physical pin location: "
                            + point
            );
        }

        if (wireOwners.containsKey(point)) {

            throw new IllegalStateException(
                    "Cannot register pin on occupied wire"
            );
        }

        for (RoutingPin existing : pins.values()) {

            if (existing.getKey().equals(pin.getKey())) {

                throw new IllegalArgumentException(
                        "Duplicate logical pin"
                );
            }
        }

        // Open only this specific pin access node.

        obstacles.remove(point);

        pins.put(point, pin);
    }

    public boolean isPin(
            GridPoint point
    ) {

        return pins.containsKey(point);
    }

    public Optional<RoutingPin> getPin(
            GridPoint point
    ) {

        return Optional.ofNullable(
                pins.get(point)
        );
    }

    public int getPinCount() {

        return pins.size();
    }

    public Map<GridPoint, RoutingPin> getPins() {

        return Collections.unmodifiableMap(
                new LinkedHashMap<>(pins)
        );
    }

    // =========================================
    // WIRE OCCUPANCY
    // =========================================

    public boolean isOccupied(
            GridPoint point
    ) {

        return wireOwners.containsKey(point);
    }

    public Optional<BitRef> getWireOwner(
            GridPoint point
    ) {

        return Optional.ofNullable(
                wireOwners.get(point)
        );
    }

    public int getWireUsage(
            GridPoint point
    ) {

        return wireUsage.getOrDefault(
                point,
                0
        );
    }

    public int getOccupiedNodeCount() {

        return wireOwners.size();
    }

    public boolean isOccupiedByNet(
            GridPoint point,
            BitRef bit
    ) {

        Objects.requireNonNull(bit);

        return bit.equals(
                wireOwners.get(point)
        );
    }

    public Map<GridPoint, BitRef> getWireOwners() {

        return Map.copyOf(wireOwners);
    }

    // =========================================
    // NODE CLASSIFICATION
    // =========================================

    public NodeStatus getNodeStatus(
            GridPoint point
    ) {

        if (!isInsideGrid(point)) {

            return NodeStatus.OUT_OF_BOUNDS;
        }

        if (isBlocked(point)) {

            return NodeStatus.BLOCKED;
        }

        if (isPin(point)) {

            return NodeStatus.PIN;
        }

        if (isOccupied(point)) {

            return NodeStatus.OCCUPIED;
        }

        return NodeStatus.FREE;
    }

    public boolean isFree(
            GridPoint point
    ) {

        return getNodeStatus(point)
                == NodeStatus.FREE;
    }

    // =========================================
    // NET-SPECIFIC ACCESS VALIDATION
    // =========================================

    public boolean canTraverse(
            GridPoint point,
            BitRef bit
    ) {

        Objects.requireNonNull(bit);

        if (!isInsideGrid(point)) {

            return false;
        }

        if (isBlocked(point)) {

            return false;
        }

        RoutingPin pin =
                pins.get(point);

        // A different net cannot use this pin.

        if (pin != null
                && !pin.getBit().equals(bit)) {

            return false;
        }

        BitRef owner =
                wireOwners.get(point);

        // Existing wires can only be reused
        // by the same electrical net.

        return owner == null
                || owner.equals(bit);
    }

    public boolean canTraverse(
            GridPoint point,
            RoutingNet net
    ) {

        Objects.requireNonNull(net);

        return canTraverse(
                point,
                net.getBit()
        );
    }

    // =========================================
    // ADJACENT NODE VALIDATION
    // =========================================

    public static boolean areAdjacent(
            GridPoint first,
            GridPoint second
    ) {

        Objects.requireNonNull(first);

        Objects.requireNonNull(second);

        long distance =

                Math.abs(
                        (long) first.x() - second.x()
                )

                + Math.abs(
                        (long) first.y() - second.y()
                )

                + Math.abs(
                        (long) first.layer() - second.layer()
                );

        return distance == 1;
    }

    public static boolean isViaMove(
            GridPoint first,
            GridPoint second
    ) {

        return areAdjacent(first, second)

                && first.x() == second.x()

                && first.y() == second.y()

                && first.layer() != second.layer();
    }

    public boolean canMove(
            GridPoint first,
            GridPoint second,
            BitRef bit
    ) {

        return canTraverse(first, bit)

                && canTraverse(second, bit)

                && areAdjacent(first, second);
    }

    // =========================================
    // NEIGHBOR GENERATION
    // =========================================

    public List<GridPoint> getNeighbors(
            GridPoint point
    ) {

        requireValidPoint(point);

        List<GridPoint> result =
                new ArrayList<>();

        int[][] directions = {

                {1, 0, 0},

                {-1, 0, 0},

                {0, 1, 0},

                {0, -1, 0},

                {0, 0, 1},

                {0, 0, -1}
        };

        for (int[] direction : directions) {

            int x =
                    point.x() + direction[0];

            int y =
                    point.y() + direction[1];

            int layer =
                    point.layer() + direction[2];

            if (isInsideGrid(x, y, layer)) {

                result.add(
                        new GridPoint(x, y, layer)
                );
            }
        }

        return List.copyOf(result);
    }

    public List<GridPoint> getTraversableNeighbors(
            GridPoint point,
            BitRef bit
    ) {

        Objects.requireNonNull(bit);

        if (!canTraverse(point, bit)) {

            return List.of();
        }

        return getNeighbors(point)

                .stream()

                .filter(neighbor ->
                        canMove(
                                point,
                                neighbor,
                                bit
                        )
                )

                .toList();
    }

    public List<GridPoint> getTraversableNeighbors(
            GridPoint point,
            RoutingNet net
    ) {

        Objects.requireNonNull(net);

        return getTraversableNeighbors(
                point,
                net.getBit()
        );
    }

    // =========================================
    // PATH VALIDATION
    // =========================================

    public List<String> validatePath(
            BitRef bit,
            List<GridPoint> path
    ) {

        Objects.requireNonNull(bit);

        Objects.requireNonNull(path);

        List<String> errors =
                new ArrayList<>();

        if (path.isEmpty()) {

            errors.add("Path is empty");

            return List.copyOf(errors);
        }

        Set<GridPoint> visited =
                new HashSet<>();

        for (int i = 0;
                i < path.size();
                i++) {

            GridPoint point =
                    path.get(i);

            if (!isInsideGrid(point)) {

                errors.add(
                        "Invalid path node at index " + i
                );

                continue;
            }

            if (!canTraverse(point, bit)) {

                errors.add(
                        "Blocked or conflicting node: "
                                + point
                );
            }

            if (!visited.add(point)) {

                errors.add(
                        "Repeated node in path: "
                                + point
                );
            }

            if (i > 0) {

                GridPoint previous =
                        path.get(i - 1);

                if (previous == null

                        || !areAdjacent(previous, point)) {

                    errors.add(
                            "Non-adjacent path nodes at index "
                                    + i
                    );
                }
            }
        }

        return List.copyOf(errors);
    }

    public boolean isValidPath(
            BitRef bit,
            List<GridPoint> path
    ) {

        return validatePath(
                bit,
                path
        ).isEmpty();
    }

    // =========================================
    // RESERVE ROUTED PATH
    // =========================================

    public boolean reservePath(
            BitRef bit,
            List<GridPoint> path
    ) {

        Objects.requireNonNull(bit);

        Objects.requireNonNull(path);

        // Validate the complete path before
        // changing any grid state.

        if (!isValidPath(bit, path)) {

            return false;
        }

        List<GridPoint> immutablePath =
                List.copyOf(path);

        for (GridPoint point : immutablePath) {

            wireOwners.put(point, bit);

            wireUsage.merge(
                    point,
                    1,
                    Integer::sum
            );
        }

        routes.computeIfAbsent(

                bit,

                ignored -> new ArrayList<>()

        ).add(immutablePath);

        for (int i = 1;
                i < immutablePath.size();
                i++) {

            GridPoint previous =
                    immutablePath.get(i - 1);

            GridPoint current =
                    immutablePath.get(i);

            if (isViaMove(previous, current)) {

                viaLocations.add(

                        new GridPoint(

                                current.x(),

                                current.y(),

                                Math.min(
                                        previous.layer(),
                                        current.layer()
                                )
                        )
                );
            }
        }

        return true;
    }

    public boolean reservePath(
            RoutingNet net,
            List<GridPoint> path
    ) {

        Objects.requireNonNull(net);

        if (!net.isRoutable()) {

            return false;
        }

        return reservePath(
                net.getBit(),
                path
        );
    }

    // =========================================
    // ROUTE INFORMATION
    // =========================================

    public List<List<GridPoint>> getPathsForNet(
            BitRef bit
    ) {

        return List.copyOf(

                routes.getOrDefault(
                        bit,
                        List.of()
                )
        );
    }

    public Set<GridPoint> getOccupiedPointsForNet(
            BitRef bit
    ) {

        Objects.requireNonNull(bit);

        Set<GridPoint> result =
                new LinkedHashSet<>();

        for (Map.Entry<GridPoint, BitRef> entry
                : wireOwners.entrySet()) {

            if (entry.getValue().equals(bit)) {

                result.add(entry.getKey());
            }
        }

        return Set.copyOf(result);
    }

    public int getRoutedNetCount() {

        return routes.size();
    }

    public int getReservedPathCount() {

        return routes.values()

                .stream()

                .mapToInt(List::size)

                .sum();
    }

    public Set<BitRef> getRoutedBits() {

        return Set.copyOf(
                routes.keySet()
        );
    }

    // =========================================
    // VIA TRACKING
    // =========================================

    public int getViaCount() {

        return viaLocations.size();
    }

    public Set<GridPoint> getViaLocations() {

        return Set.copyOf(viaLocations);
    }

    // =========================================
    // PATH LENGTH CALCULATION
    // =========================================

    public static long calculatePathWireLength(
            List<GridPoint> path
    ) {

        Objects.requireNonNull(path);

        long length = 0;

        for (int i = 1;
                i < path.size();
                i++) {

            GridPoint previous =
                    path.get(i - 1);

            GridPoint current =
                    path.get(i);

            if (!areAdjacent(previous, current)) {

                throw new IllegalArgumentException(
                        "Non-adjacent path nodes"
                );
            }

            if (!isViaMove(previous, current)) {

                length++;
            }
        }

        return length;
    }

    public static int calculatePathViaCount(
            List<GridPoint> path
    ) {

        Objects.requireNonNull(path);

        int count = 0;

        for (int i = 1;
                i < path.size();
                i++) {

            GridPoint previous =
                    path.get(i - 1);

            GridPoint current =
                    path.get(i);

            if (!areAdjacent(previous, current)) {

                throw new IllegalArgumentException(
                        "Non-adjacent path nodes"
                );
            }

            if (isViaMove(previous, current)) {

                count++;
            }
        }

        return count;
    }

    // =========================================
    // RIP-UP ROUTING
    // =========================================

    public boolean releaseNet(
            BitRef bit
    ) {

        Objects.requireNonNull(bit);

        List<List<GridPoint>> removed =
                routes.remove(bit);

        if (removed == null) {

            return false;
        }

        for (List<GridPoint> path : removed) {

            for (GridPoint point : path) {

                wireOwners.remove(point);

                wireUsage.remove(point);
            }
        }

        rebuildViaLocations();

        return true;
    }

    public boolean releaseNet(
            RoutingNet net
    ) {

        Objects.requireNonNull(net);

        return releaseNet(
                net.getBit()
        );
    }

    private void rebuildViaLocations() {

        viaLocations.clear();

        for (List<List<GridPoint>> netPaths
                : routes.values()) {

            for (List<GridPoint> path
                    : netPaths) {

                for (int i = 1;
                        i < path.size();
                        i++) {

                    GridPoint previous =
                            path.get(i - 1);

                    GridPoint current =
                            path.get(i);

                    if (isViaMove(previous, current)) {

                        viaLocations.add(

                                new GridPoint(

                                        current.x(),

                                        current.y(),

                                        Math.min(

                                                previous.layer(),

                                                current.layer()
                                        )
                                )
                        );
                    }
                }
            }
        }
    }

    public void clearRouting() {

        wireOwners.clear();

        wireUsage.clear();

        routes.clear();

        viaLocations.clear();
    }

    // =========================================
    // CONGESTION ANALYSIS
    // =========================================

    public int getMaximumUsage() {

        return wireUsage.values()

                .stream()

                .mapToInt(Integer::intValue)

                .max()

                .orElse(0);
    }

    public int getCongestedNodeCount() {

        return (int) wireUsage.values()

                .stream()

                .filter(usage -> usage > 1)

                .count();
    }

    public long getTotalWireUsage() {

        return wireUsage.values()

                .stream()

                .mapToLong(Integer::longValue)

                .sum();
    }

    public int getProjectedUsage(
            int x,
            int y
    ) {

        if (x < 0 || x >= width

                || y < 0 || y >= height) {

            throw new IllegalArgumentException(
                    "Invalid projected coordinates"
            );
        }

        int total = 0;

        for (int layer = 0;
                layer < layerCount;
                layer++) {

            total += getWireUsage(
                    new GridPoint(x, y, layer)
            );
        }

        return total;
    }

    public int[][] createCongestionMap() {

        int[][] result =
                new int[height][width];

        for (int y = 0;
                y < height;
                y++) {

            for (int x = 0;
                    x < width;
                    x++) {

                result[y][x] =
                        getProjectedUsage(x, y);
            }
        }

        return result;
    }

    // =========================================
    // LAYER STATISTICS
    // =========================================

    private void requireValidLayer(
            int layer
    ) {

        if (layer < 0
                || layer >= layerCount) {

            throw new IllegalArgumentException(
                    "Invalid metal layer"
            );
        }
    }

    public int getLayerBlockedCount(
            int layer
    ) {

        requireValidLayer(layer);

        return (int) obstacles.stream()

                .filter(point ->
                        point.layer() == layer
                )

                .count();
    }

    public int getLayerPinCount(
            int layer
    ) {

        requireValidLayer(layer);

        return (int) pins.keySet()

                .stream()

                .filter(point ->
                        point.layer() == layer
                )

                .count();
    }

    public int getLayerOccupiedCount(
            int layer
    ) {

        requireValidLayer(layer);

        return (int) wireOwners.keySet()

                .stream()

                .filter(point ->
                        point.layer() == layer
                )

                .count();
    }

    // =========================================
    // GRID STATISTICS
    // =========================================

    public GridStatistics getStatistics() {

        long total =
                getTotalNodeCount();

        long blocked =
                getBlockedNodeCount();

        long pinCount =
                getPinCount();

        long occupiedPins =
                wireOwners.keySet()

                .stream()

                .filter(pins::containsKey)

                .count();

        long occupiedNonPins =
                getOccupiedNodeCount()
                        - occupiedPins;

        long free =

                total

                - blocked

                - pinCount

                - occupiedNonPins;

        return new GridStatistics(

                total,

                blocked,

                pinCount,

                occupiedNonPins,

                occupiedPins,

                free,

                getTotalWireUsage(),

                getMaximumUsage(),

                getCongestedNodeCount(),

                getRoutedNetCount()
        );
    }

    // =========================================
    // GRID INTEGRITY VALIDATION
    // =========================================

    public List<String> validateGrid() {

        List<String> errors =
                new ArrayList<>();

        for (GridPoint point : obstacles) {

            if (!isInsideGrid(point)) {

                errors.add(
                        "Obstacle outside grid"
                );
            }

            if (pins.containsKey(point)) {

                errors.add(
                        "Blocked pin detected"
                );
            }

            if (wireOwners.containsKey(point)) {

                errors.add(
                        "Wire overlaps obstacle"
                );
            }
        }

        for (GridPoint point : pins.keySet()) {

            if (!isInsideGrid(point)) {

                errors.add(
                        "Pin outside grid"
                );
            }
        }

        Map<GridPoint, Integer> expectedUsage =
                new HashMap<>();

        Map<GridPoint, BitRef> expectedOwners =
                new HashMap<>();

        Set<GridPoint> expectedVias =
                new HashSet<>();

        for (Map.Entry<BitRef, List<List<GridPoint>>> entry
                : routes.entrySet()) {

            BitRef bit =
                    entry.getKey();

            for (List<GridPoint> path
                    : entry.getValue()) {

                errors.addAll(
                        validatePath(bit, path)
                );

                for (GridPoint point : path) {

                    BitRef previous =
                            expectedOwners.putIfAbsent(
                                    point,
                                    bit
                            );

                    if (previous != null

                            && !previous.equals(bit)) {

                        errors.add(
                                "Cross-net wire collision"
                        );
                    }

                    expectedUsage.merge(

                            point,

                            1,

                            Integer::sum
                    );
                }

                for (int i = 1;
                        i < path.size();
                        i++) {

                    GridPoint first =
                            path.get(i - 1);

                    GridPoint second =
                            path.get(i);

                    if (isViaMove(first, second)) {

                        expectedVias.add(

                                new GridPoint(

                                        first.x(),

                                        first.y(),

                                        Math.min(

                                                first.layer(),

                                                second.layer()
                                        )
                                )
                        );
                    }
                }
            }
        }

        if (!expectedUsage.equals(wireUsage)) {

            errors.add(
                    "Wire usage index mismatch"
            );
        }

        if (!expectedOwners.equals(wireOwners)) {

            errors.add(
                    "Wire ownership index mismatch"
            );
        }

        if (!expectedVias.equals(viaLocations)) {

            errors.add(
                    "Via index mismatch"
            );
        }

        if (!getStatistics().hasConsistentCounts()) {

            errors.add(
                    "Inconsistent grid statistics"
            );
        }

        return List.copyOf(errors);
    }

    public boolean isValid() {

        return validateGrid().isEmpty();
    }

    // =========================================
    // DISPLAY GRID SUMMARY
    // =========================================

    public void displaySummary() {

        GridStatistics statistics =
                getStatistics();

        System.out.println();

        System.out.println(
                "=========================================="
        );

        System.out.println(
                "MULTILAYER ROUTING GRID SUMMARY"
        );

        System.out.println(
                "=========================================="
        );

        System.out.println(
                "Grid dimensions: "
                        + width
                        + " x "
                        + height
        );

        System.out.println(
                "Metal layers: " + layerCount
        );

        System.out.println(
                "Total grid nodes: "
                        + statistics.totalNodes()
        );

        System.out.println(
                "Blocked nodes: "
                        + statistics.blockedNodes()
        );

        System.out.println(
                "Pin access nodes: "
                        + statistics.pinNodes()
        );

        System.out.println(
                "Occupied non-pin nodes: "
                        + statistics.occupiedNodes()
        );

        System.out.println(
                "Occupied pin nodes: "
                        + statistics.occupiedPinNodes()
        );

        System.out.println(
                "Free nodes: "
                        + statistics.freeNodes()
        );

        System.out.println(
                "Reserved nets: "
                        + getRoutedNetCount()
        );

        System.out.println(
                "Reserved paths: "
                        + getReservedPathCount()
        );

        System.out.println(
                "Total wire usage: "
                        + getTotalWireUsage()
        );

        System.out.println(
                "Maximum node usage: "
                        + getMaximumUsage()
        );

        System.out.println(
                "Shared-path nodes: "
                        + getCongestedNodeCount()
        );

        System.out.println(
                "Unique vias: " + getViaCount()
        );

        System.out.printf(

                java.util.Locale.US,

                "Grid occupancy: %.2f%%%n",

                statistics.getOccupancyPercentage()
        );

        System.out.println();

        System.out.println(
                "METAL LAYER STATISTICS"
        );

        System.out.printf(

                "%-10s %10s %10s %10s%n",

                "Layer",

                "Blocked",

                "Pins",

                "Occupied"
        );

        for (int layer = 0;
                layer < layerCount;
                layer++) {

            System.out.printf(

                    "%-10s %10d %10d %10d%n",

                    "Metal " + (layer + 1),

                    getLayerBlockedCount(layer),

                    getLayerPinCount(layer),

                    getLayerOccupiedCount(layer)
            );
        }

        System.out.println();

        System.out.println(
                "Grid integrity: "
                        + (isValid()
                        ? "VALID"
                        : "INVALID")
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

        int number =
                passedTests + failedTests + 1;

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

    private static void expectInvalid(
            Runnable action
    ) {

        boolean rejected = false;

        try {

            action.run();

        } catch (IllegalArgumentException
                | IllegalStateException exception) {

            rejected = true;
        }

        require(
                rejected,
                "Invalid operation was accepted"
        );
    }

    private static void expectImmutable(
            Runnable action
    ) {

        boolean rejected = false;

        try {

            action.run();

        } catch (UnsupportedOperationException exception) {

            rejected = true;
        }

        require(
                rejected,
                "Collection is mutable"
        );
    }

    private static YosysDesign loadDesign(
            String moduleName
    ) throws IOException {

        Path path = Path.of(

                System.getProperty("user.home"),

                "Documents",

                "SiliconRoute_EDA",

                moduleName + ".json"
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
                "SILICONROUTE V13 - MULTILAYER ROUTING GRID"
        );

        System.out.println(
                "Development: Day 14 - Step 5"
        );

        System.out.println(
                "=========================================="
        );

        RoutingConfig config =
                RoutingConfig.createDefault()
                        .withLayerCount(2);

        BitRef signal10 =
                BitRef.signal(10);

        BitRef signal20 =
                BitRef.signal(20);

        GridPoint p1 =
                new GridPoint(10, 10, 0);

        GridPoint p2 =
                new GridPoint(11, 10, 0);

        GridPoint p3 =
                new GridPoint(12, 10, 0);

        GridPoint p4 =
                new GridPoint(12, 10, 1);

        GridPoint p5 =
                new GridPoint(12, 11, 1);

        List<GridPoint> samplePath =
                List.of(p1, p2, p3, p4, p5);

        // =====================================
        // TEST 1
        // =====================================

        runTest("Empty routing grid creation", () -> {

            RoutingGrid grid =
                    new RoutingGrid(config);

            require(
                    grid.getWidth()
                            == config.getGridWidth(),
                    "Width mismatch"
            );

            require(
                    grid.getHeight()
                            == config.getGridHeight(),
                    "Height mismatch"
            );

            require(
                    grid.getLayerCount() == 2,
                    "Layer count mismatch"
            );

            require(
                    grid.getStatistics().freeNodes()
                            == grid.getTotalNodeCount(),
                    "Empty grid is not completely free"
            );
        });

        // =====================================
        // TEST 2
        // =====================================

        runTest("Grid boundary validation", () -> {

            RoutingGrid grid =
                    new RoutingGrid(config);

            require(
                    grid.isInsideGrid(0, 0, 0),
                    "Valid origin rejected"
            );

            require(
                    grid.isInsideGrid(
                            grid.getWidth() - 1,
                            grid.getHeight() - 1,
                            1
                    ),
                    "Valid final node rejected"
            );

            require(
                    !grid.isInsideGrid(-1, 0, 0),
                    "Negative coordinate accepted"
            );

            require(
                    !grid.isInsideGrid(
                            grid.getWidth(),
                            0,
                            0
                    ),
                    "Invalid width accepted"
            );

            require(
                    !grid.isInsideGrid(0, 0, 2),
                    "Invalid layer accepted"
            );
        });

        // =====================================
        // TEST 3
        // =====================================

        runTest("Single obstacle registration", () -> {

            RoutingGrid grid =
                    new RoutingGrid(config);

            grid.addObstacle(p1);

            require(
                    grid.isBlocked(p1),
                    "Obstacle missing"
            );

            require(
                    grid.getBlockedNodeCount() == 1,
                    "Obstacle count mismatch"
            );

            require(
                    !grid.canTraverse(p1, signal10),
                    "Blocked node is traversable"
            );
        });

        // =====================================
        // TEST 4
        // =====================================

        runTest("Multilayer rectangle obstacles", () -> {

            RoutingGrid grid =
                    new RoutingGrid(config);

            grid.addObstacleRectangle(
                    5, 5, 4, 3
            );

            require(
                    grid.getBlockedNodeCount() == 24,
                    "Rectangle obstacle count mismatch"
            );

            require(
                    grid.getLayerBlockedCount(0) == 12,
                    "Layer zero obstacle mismatch"
            );

            require(
                    grid.getLayerBlockedCount(1) == 12,
                    "Layer one obstacle mismatch"
            );
        });

        // =====================================
        // TEST 5
        // =====================================

        runTest("Invalid obstacle rejection", () -> {

            RoutingGrid grid =
                    new RoutingGrid(config);

            expectInvalid(() ->

                    grid.addObstacleRectangle(
                            -1, 0, 3, 3
                    )
            );

            expectInvalid(() ->

                    grid.addObstacleRectangle(
                            0, 0, 0, 3
                    )
            );

            require(
                    grid.getBlockedNodeCount() == 0,
                    "Invalid obstacle modified grid"
            );
        });

        // =====================================
        // TEST 6
        // =====================================

        runTest("Obstacle removal", () -> {

            RoutingGrid grid =
                    new RoutingGrid(config);

            grid.addObstacle(p1);

            require(
                    grid.removeObstacle(p1),
                    "Obstacle removal failed"
            );

            require(
                    grid.isFree(p1),
                    "Removed obstacle is not free"
            );
        });

        // =====================================
        // TEST 7
        // =====================================

        runTest("Gate pin access registration", () -> {

            RoutingGrid grid =
                    new RoutingGrid(config);

            grid.addObstacle(p1);

            RoutingPin pin =
                    RoutingPin.createGatePin(

                            "gate_001",

                            "A",

                            0,

                            "input",

                            signal10,

                            10,

                            10,

                            0
                    );

            grid.registerPin(pin);

            require(
                    grid.isPin(p1),
                    "Pin not registered"
            );

            require(
                    !grid.isBlocked(p1),
                    "Pin access remains blocked"
            );

            require(
                    grid.getPinCount() == 1,
                    "Pin count mismatch"
            );
        });

        // =====================================
        // TEST 8
        // =====================================

        runTest("External pin registration", () -> {

            RoutingGrid grid =
                    new RoutingGrid(config);

            RoutingPin pin =
                    RoutingPin.createExternalPin(

                            "a",

                            0,

                            0,

                            "input",

                            signal10,

                            0,

                            10,

                            0
                    );

            grid.registerPin(pin);

            require(
                    grid.getPin(pin.getLocation())
                            .orElseThrow()
                            .equals(pin),
                    "External pin lookup failed"
            );
        });

        // =====================================
        // TEST 9
        // =====================================

        runTest("Duplicate pin rejection", () -> {

            RoutingGrid grid =
                    new RoutingGrid(config);

            RoutingPin pin =
                    RoutingPin.createGatePin(

                            "gate_001",

                            "A",

                            0,

                            "input",

                            signal10,

                            10,

                            10,

                            0
                    );

            grid.registerPin(pin);

            expectInvalid(() ->
                    grid.registerPin(pin)
            );

            require(
                    grid.getPinCount() == 1,
                    "Duplicate pin modified grid"
            );
        });

        // =====================================
        // TEST 10
        // =====================================

        runTest("Net-specific pin protection", () -> {

            RoutingGrid grid =
                    new RoutingGrid(config);

            RoutingPin pin =
                    RoutingPin.createGatePin(

                            "gate_001",

                            "A",

                            0,

                            "input",

                            signal10,

                            10,

                            10,

                            0
                    );

            grid.registerPin(pin);

            require(
                    grid.canTraverse(p1, signal10),
                    "Owning net cannot access pin"
            );

            require(
                    !grid.canTraverse(p1, signal20),
                    "Foreign net accessed pin"
            );
        });

        // =====================================
        // TEST 11
        // =====================================

        runTest("Interior neighbor generation", () -> {

            RoutingGrid grid =
                    new RoutingGrid(config);

            require(
                    grid.getNeighbors(p1).size() == 5,
                    "Interior neighbor count mismatch"
            );
        });

        // =====================================
        // TEST 12
        // =====================================

        runTest("Corner neighbor generation", () -> {

            RoutingGrid grid =
                    new RoutingGrid(config);

            GridPoint corner =
                    new GridPoint(0, 0, 0);

            require(
                    grid.getNeighbors(corner).size() == 3,
                    "Corner neighbor count mismatch"
            );
        });

        // =====================================
        // TEST 13
        // =====================================

        runTest("Obstacle-aware neighbors", () -> {

            RoutingGrid grid =
                    new RoutingGrid(config);

            grid.addObstacle(p2);

            require(

                    !grid.getTraversableNeighbors(
                            p1,
                            signal10
                    ).contains(p2),

                    "Blocked neighbor returned"
            );
        });

        // =====================================
        // TEST 14
        // =====================================

        runTest("Via movement validation", () -> {

            require(
                    isViaMove(p3, p4),
                    "Valid via move rejected"
            );

            require(
                    !isViaMove(p1, p2),
                    "Planar move classified as via"
            );

            require(
                    !areAdjacent(p2, p4),
                    "Diagonal layer move accepted"
            );
        });

        // =====================================
        // TEST 15
        // =====================================

        runTest("Valid multilayer path", () -> {

            RoutingGrid grid =
                    new RoutingGrid(config);

            require(
                    grid.isValidPath(
                            signal10,
                            samplePath
                    ),
                    "Valid path rejected"
            );
        });

        // =====================================
        // TEST 16
        // =====================================

        runTest("Invalid path rejection", () -> {

            RoutingGrid grid =
                    new RoutingGrid(config);

            require(

                    !grid.isValidPath(
                            signal10,
                            List.of(p1, p3)
                    ),

                    "Non-adjacent path accepted"
            );

            require(

                    !grid.isValidPath(
                            signal10,
                            List.of(p1, p2, p1)
                    ),

                    "Repeated node accepted"
            );

            require(

                    !grid.isValidPath(
                            signal10,
                            List.of()
                    ),

                    "Empty path accepted"
            );
        });

        // =====================================
        // TEST 17
        // =====================================

        runTest("Path reservation", () -> {

            RoutingGrid grid =
                    new RoutingGrid(config);

            require(

                    grid.reservePath(
                            signal10,
                            samplePath
                    ),

                    "Path reservation failed"
            );

            require(
                    grid.getOccupiedNodeCount() == 5,
                    "Occupied node count mismatch"
            );

            require(
                    grid.getRoutedNetCount() == 1,
                    "Reserved net count mismatch"
            );

            require(
                    grid.getReservedPathCount() == 1,
                    "Reserved path count mismatch"
            );
        });

        // =====================================
        // TEST 18
        // =====================================

        runTest("Cross-net collision prevention", () -> {

            RoutingGrid grid =
                    new RoutingGrid(config);

            grid.reservePath(
                    signal10,
                    samplePath
            );

            require(

                    !grid.reservePath(
                            signal20,
                            List.of(p1, p2)
                    ),

                    "Foreign net occupied existing wire"
            );

            require(
                    grid.getRoutedNetCount() == 1,
                    "Conflicting path modified grid"
            );
        });

        // =====================================
        // TEST 19
        // =====================================

        runTest("Same-net wire reuse", () -> {

            RoutingGrid grid =
                    new RoutingGrid(config);

            grid.reservePath(
                    signal10,
                    samplePath
            );

            GridPoint branch =
                    new GridPoint(11, 11, 0);

            require(

                    grid.reservePath(

                            signal10,

                            List.of(p1, p2, branch)
                    ),

                    "Same-net branch rejected"
            );

            require(
                    grid.getOccupiedNodeCount() == 6,
                    "Unique occupied node count mismatch"
            );

            require(
                    grid.getWireUsage(p1) == 2,
                    "Shared wire usage mismatch"
            );
        });

        // =====================================
        // TEST 20
        // =====================================

        runTest("Atomic path reservation", () -> {

            RoutingGrid grid =
                    new RoutingGrid(config);

            grid.addObstacle(p3);

            require(

                    !grid.reservePath(
                            signal10,
                            samplePath
                    ),

                    "Blocked path accepted"
            );

            require(
                    grid.getOccupiedNodeCount() == 0,
                    "Failed reservation left partial wires"
            );

            require(
                    grid.getRoutedNetCount() == 0,
                    "Failed reservation created net"
            );
        });

        // =====================================
        // TEST 21
        // =====================================

        runTest("Via tracking", () -> {

            RoutingGrid grid =
                    new RoutingGrid(config);

            grid.reservePath(
                    signal10,
                    samplePath
            );

            require(
                    grid.getViaCount() == 1,
                    "Via count mismatch"
            );

            require(
                    grid.getViaLocations().contains(p3),
                    "Via location mismatch"
            );
        });

        // =====================================
        // TEST 22
        // =====================================

        runTest("Wire length and via calculation", () -> {

            require(

                    calculatePathWireLength(
                            samplePath
                    ) == 3,

                    "Wire length mismatch"
            );

            require(

                    calculatePathViaCount(
                            samplePath
                    ) == 1,

                    "Via move count mismatch"
            );
        });

        // =====================================
        // TEST 23
        // =====================================

        runTest("Congestion usage analysis", () -> {

            RoutingGrid grid =
                    new RoutingGrid(config);

            grid.reservePath(
                    signal10,
                    samplePath
            );

            grid.reservePath(

                    signal10,

                    List.of(

                            p1,

                            p2,

                            new GridPoint(11, 11, 0)
                    )
            );

            require(
                    grid.getMaximumUsage() == 2,
                    "Maximum usage mismatch"
            );

            require(
                    grid.getCongestedNodeCount() == 2,
                    "Shared-path node count mismatch"
            );

            require(
                    grid.getTotalWireUsage() == 8,
                    "Total usage mismatch"
            );
        });

        // =====================================
        // TEST 24
        // =====================================

        runTest("Projected congestion map", () -> {

            RoutingGrid grid =
                    new RoutingGrid(config);

            grid.reservePath(
                    signal10,
                    samplePath
            );

            int[][] heatmap =
                    grid.createCongestionMap();

            require(
                    heatmap.length == grid.getHeight(),
                    "Heatmap height mismatch"
            );

            require(
                    heatmap[0].length == grid.getWidth(),
                    "Heatmap width mismatch"
            );

            require(
                    heatmap[10][12] == 2,
                    "Projected usage mismatch"
            );
        });

        // =====================================
        // TEST 25
        // =====================================

        runTest("Net rip-up and release", () -> {

            RoutingGrid grid =
                    new RoutingGrid(config);

            grid.reservePath(
                    signal10,
                    samplePath
            );

            require(
                    grid.releaseNet(signal10),
                    "Net release failed"
            );

            require(
                    grid.getOccupiedNodeCount() == 0,
                    "Released wires remain occupied"
            );

            require(
                    grid.getViaCount() == 0,
                    "Released vias remain"
            );

            require(
                    grid.getRoutedNetCount() == 0,
                    "Released net remains registered"
            );
        });

        // =====================================
        // TEST 26
        // =====================================

        runTest("Routing reset preserves obstacles", () -> {

            RoutingGrid grid =
                    new RoutingGrid(config);

            GridPoint obstacle =
                    new GridPoint(20, 20, 0);

            grid.addObstacle(obstacle);

            grid.reservePath(
                    signal10,
                    samplePath
            );

            grid.clearRouting();

            require(
                    grid.getOccupiedNodeCount() == 0,
                    "Routing reset failed"
            );

            require(
                    grid.isBlocked(obstacle),
                    "Routing reset removed obstacle"
            );
        });

        // =====================================
        // TEST 27
        // =====================================

        runTest("Grid statistics consistency", () -> {

            RoutingGrid grid =
                    new RoutingGrid(config);

            grid.addObstacleRectangle(
                    5, 5, 3, 3
            );

            grid.reservePath(
                    signal10,
                    samplePath
            );

            require(
                    grid.getStatistics()
                            .hasConsistentCounts(),
                    "Grid node counts inconsistent"
            );

            require(
                    grid.isValid(),
                    grid.validateGrid().toString()
            );
        });

        // =====================================
        // TEST 28
        // =====================================

        runTest("Immutable grid snapshots", () -> {

            RoutingGrid grid =
                    new RoutingGrid(config);

            grid.addObstacle(
                    new GridPoint(20, 20, 0)
            );

            grid.reservePath(
                    signal10,
                    samplePath
            );

            expectImmutable(() ->
                    grid.getObstacles().clear()
            );

            expectImmutable(() ->
                    grid.getWireOwners().clear()
            );

            expectImmutable(() ->
                    grid.getPathsForNet(signal10).clear()
            );

            expectImmutable(() ->

                    grid.getPathsForNet(signal10)
                            .get(0)
                            .clear()
            );
        });

        // =====================================
        // SAMPLE GRID DEMONSTRATION
        // =====================================

        RoutingGrid sampleGrid =
                new RoutingGrid(config);

        sampleGrid.addObstacleRectangle(
                5, 5, 4, 3
        );

        sampleGrid.reservePath(
                signal10,
                samplePath
        );

        sampleGrid.reservePath(

                signal10,

                List.of(

                        p1,

                        p2,

                        new GridPoint(11, 11, 0)
                )
        );

        System.out.println();

        System.out.println(
                "SAMPLE MULTILAYER GRID"
        );

        sampleGrid.displaySummary();

        // =====================================
        // REAL HARDWARE INTEGRATION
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

        long[] expectedCellAreas = {
                9, 24, 48, 192, 1017
        };

        Map<String, RoutingGrid> hardwareGrids =
                new LinkedHashMap<>();

        Map<String, PhysicalNetlist> physicalDesigns =
                new LinkedHashMap<>();

        System.out.println();

        System.out.println(
                "BUILDING REAL HARDWARE ROUTING GRIDS"
        );

        System.out.println(
                "------------------------------------------"
        );

        for (String module : modules) {

            YosysDesign design =
                    loadDesign(module);

            PhysicalNetlist physical =
                    PhysicalNetlistBuilder.build(design);

            RoutingGrid grid =
                    RoutingGrid.fromPhysicalNetlist(
                            physical
                    );

            physicalDesigns.put(
                    module,
                    physical
            );

            hardwareGrids.put(
                    module,
                    grid
            );

            System.out.println();

            System.out.println(
                    "Hardware: " + module
            );

            grid.displaySummary();
        }

        // =====================================
        // TESTS 29-33
        // =====================================

        for (int i = 0;
                i < modules.length;
                i++) {

            final int index = i;

            runTest(

                    modules[index]
                            + " real routing grid",

                    () -> {

                RoutingGrid grid =
                        hardwareGrids.get(
                                modules[index]
                        );

                PhysicalNetlist physical =
                        physicalDesigns.get(
                                modules[index]
                        );

                require(
                        grid.isValid(),
                        grid.validateGrid().toString()
                );

                require(
                        grid.getPinCount()
                                == expectedPins[index],
                        "Physical pin count mismatch"
                );

                long expectedBlocked =

                        expectedCellAreas[index]
                                * grid.getLayerCount()

                        - physical.getGatePinCount();

                require(
                        grid.getBlockedNodeCount()
                                == expectedBlocked,
                        "Gate obstacle count mismatch"
                );

                require(
                        grid.getOccupiedNodeCount() == 0,
                        "Unexpected routed wire"
                );

                require(
                        grid.getRoutedNetCount() == 0,
                        "Unexpected reserved net"
                );

                for (RoutingPin pin
                        : physical.getPins()) {

                    require(

                            grid.canTraverse(

                                    pin.getLocation(),

                                    pin.getBit()
                            ),

                            "Physical pin inaccessible"
                    );
                }
            });
        }

        // =====================================
        // TEST 34
        // =====================================

        runTest("ALU optimized routing dimensions", () -> {

            RoutingGrid alu =
                    hardwareGrids.get("alu_4bit");

            require(
                    alu.getWidth() == 64,
                    "ALU grid width mismatch"
            );

            require(
                    alu.getHeight() == 45,
                    "ALU grid height mismatch"
            );

            require(
                    alu.getPinCount() == 375,
                    "ALU pin count mismatch"
            );
        });

        // =====================================
        // TEST 35
        // =====================================

        runTest("All gate obstacles preserved", () -> {

            for (String module : modules) {

                RoutingGrid grid =
                        hardwareGrids.get(module);

                PhysicalNetlist physical =
                        physicalDesigns.get(module);

                for (PlacedGate gate
                        : physical.getPlacedGates()) {

                    for (int layer = 0;
                            layer < grid.getLayerCount();
                            layer++) {

                        for (int y = gate.y();
                                y < gate.getBottom();
                                y++) {

                            for (int x = gate.x();
                                    x < gate.getRight();
                                    x++) {

                                GridPoint point =
                                        new GridPoint(
                                                x,
                                                y,
                                                layer
                                        );

                                require(

                                        grid.isBlocked(point)

                                        || grid.isPin(point),

                                        "Unprotected gate node"
                                );
                            }
                        }
                    }
                }
            }
        });

        // =====================================
        // TEST 36
        // =====================================

        runTest("Combined physical pin count", () -> {

            int totalPins =
                    hardwareGrids.values()

                    .stream()

                    .mapToInt(RoutingGrid::getPinCount)

                    .sum();

            require(
                    totalPins == 485,
                    "Combined pin count mismatch"
            );
        });

        // =====================================
        // TEST 37
        // =====================================

        runTest("Previous physical netlists unchanged", () -> {

            for (PhysicalNetlist physical
                    : physicalDesigns.values()) {

                require(
                        physical.isValid(),
                        "Physical netlist became invalid"
                );

                require(
                        physical.isReadyForRouting(),
                        "Physical netlist readiness changed"
                );

                require(
                        !physical.isRoutingPerformed(),
                        "Routing incorrectly marked complete"
                );
            }
        });

        // =====================================
        // COMBINED HARDWARE RESULTS
        // =====================================

        System.out.println();

        System.out.println(
                "=============================================================="
        );

        System.out.println(
                "COMBINED REAL HARDWARE ROUTING GRID RESULTS"
        );

        System.out.println(
                "=============================================================="
        );

        System.out.printf(

                "%-22s %8s %8s %8s %8s%n",

                "Hardware",

                "Grid",

                "Nodes",

                "Blocked",

                "Pins"
        );

        long combinedNodes = 0;

        long combinedBlocked = 0;

        long combinedFree = 0;

        int combinedPins = 0;

        for (String module : modules) {

            RoutingGrid grid =
                    hardwareGrids.get(module);

            GridStatistics statistics =
                    grid.getStatistics();

            System.out.printf(

                    "%-22s %8s %8d %8d %8d%n",

                    module,

                    grid.getWidth()
                            + "x"
                            + grid.getHeight(),

                    grid.getTotalNodeCount(),

                    grid.getBlockedNodeCount(),

                    grid.getPinCount()
            );

            combinedNodes +=
                    grid.getTotalNodeCount();

            combinedBlocked +=
                    grid.getBlockedNodeCount();

            combinedPins +=
                    grid.getPinCount();

            combinedFree +=
                    statistics.freeNodes();
        }

        System.out.println();

        System.out.println(
                "Hardware designs: "
                        + hardwareGrids.size()
        );

        System.out.println(
                "Combined grid nodes: "
                        + combinedNodes
        );

        System.out.println(
                "Combined blocked nodes: "
                        + combinedBlocked
        );

        System.out.println(
                "Combined pin access nodes: "
                        + combinedPins
        );

        System.out.println(
                "Combined free nodes: "
                        + combinedFree
        );

        System.out.println(
                "Real hardware routed nets: 0"
        );

        // =====================================
        // FINAL TEST REPORT
        // =====================================

        System.out.println();

        System.out.println(
                "=========================================="
        );

        System.out.println(
                "FINAL ROUTING GRID TEST REPORT"
        );

        System.out.println(
                "=========================================="
        );

        int totalTests =
                passedTests + failedTests;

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
                    "ALL 37 ROUTING GRID TESTS PASSED!"
            );

            System.out.println(
                    "MULTILAYER GRID: VERIFIED"
            );

            System.out.println(
                    "GATE OBSTACLES: VERIFIED"
            );

            System.out.println(
                    "PHYSICAL PIN ACCESS: VERIFIED"
            );

            System.out.println(
                    "WIRE OCCUPANCY: VERIFIED"
            );

            System.out.println(
                    "CROSS-NET COLLISION PREVENTION: VERIFIED"
            );

            System.out.println(
                    "SAME-NET WIRE REUSE: VERIFIED"
            );

            System.out.println(
                    "VIA TRACKING: VERIFIED"
            );

            System.out.println(
                    "CONGESTION TRACKING: VERIFIED"
            );

            System.out.println(
                    "RIP-UP ROUTING: VERIFIED"
            );

            System.out.println(
                    "ALL FIVE HARDWARE GRIDS: VERIFIED"
            );

            System.out.println(
                    "485 PHYSICAL PIN ACCESS POINTS: VERIFIED"
            );

            System.out.println(
                    "REAL HARDWARE AUTOMATIC ROUTING: NOT PERFORMED"
            );

            System.out.println();

            System.out.println(
                    "DAY 14 STEP 5 COMPLETE!"
            );

            System.out.println();

            System.out.println(
                    "NEXT: MultiLayerRouter.java"
            );

        } else {

            throw new AssertionError(
                    "Routing grid tests failed"
            );
        }

        System.out.println(
                "=========================================="
        );
    }
}