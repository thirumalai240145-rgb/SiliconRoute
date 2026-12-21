package com.siliconroute.realrouting;

import java.util.List;
import java.util.Locale;
import java.util.Objects;

import com.siliconroute.floorplan.FloorplanConfig;

public final class RoutingConfig {

    // =========================================
    // DEFAULT ROUTING SETTINGS
    // =========================================

    public static final int DEFAULT_LAYER_COUNT = 2;

    public static final int DEFAULT_WIRE_COST = 1;

    public static final int DEFAULT_VIA_COST = 8;

    public static final int DEFAULT_NON_PREFERRED_COST = 3;

    public static final int DEFAULT_CONGESTION_COST = 5;

    public static final int DEFAULT_BEND_COST = 2;

    public static final int DEFAULT_MAX_SEARCH_NODES = 250000;

    public static final int DEFAULT_MAX_ROUTING_PASSES = 3;

    public static final int MAX_SUPPORTED_LAYERS = 8;

    public static final long MAX_GRID_NODES = 2000000L;

    // =========================================
    // ROUTING DIRECTIONS
    // =========================================

    public enum PreferredDirection {

        HORIZONTAL,

        VERTICAL
    }

    // =========================================
    // ROUTING LAYER MODEL
    // =========================================

    public record RoutingLayer(

            int index,

            String name,

            PreferredDirection preferredDirection

    ) {

        public RoutingLayer {

            if (index < 0) {

                throw new IllegalArgumentException(
                        "Layer index cannot be negative"
                );
            }

            Objects.requireNonNull(name, "Layer name");

            Objects.requireNonNull(
                    preferredDirection,
                    "Preferred direction"
            );

            if (name.isBlank()) {

                throw new IllegalArgumentException(
                        "Layer name cannot be blank"
                );
            }
        }

        public boolean isHorizontalPreferred() {

            return preferredDirection
                    == PreferredDirection.HORIZONTAL;
        }

        public boolean isVerticalPreferred() {

            return preferredDirection
                    == PreferredDirection.VERTICAL;
        }
    }

    // =========================================
    // IMMUTABLE CONFIGURATION FIELDS
    // =========================================

    private final FloorplanConfig floorplan;

    private final int layerCount;

    private final int wireCost;

    private final int viaCost;

    private final int nonPreferredDirectionCost;

    private final int congestionCost;

    private final int bendCost;

    private final int maxSearchNodes;

    private final int maxRoutingPasses;

    private final boolean allowVias;

    private final boolean allowNonPreferredDirection;

    private final List<RoutingLayer> layers;

    // =========================================
    // CONSTRUCTOR
    // =========================================

    public RoutingConfig(

            FloorplanConfig floorplan,

            int layerCount,

            int wireCost,

            int viaCost,

            int nonPreferredDirectionCost,

            int congestionCost,

            int bendCost,

            int maxSearchNodes,

            int maxRoutingPasses,

            boolean allowVias,

            boolean allowNonPreferredDirection

    ) {

        this.floorplan = Objects.requireNonNull(
                floorplan,
                "Floorplan configuration"
        );

        if (layerCount < 1
                || layerCount > MAX_SUPPORTED_LAYERS) {

            throw new IllegalArgumentException(
                    "Layer count must be between 1 and "
                            + MAX_SUPPORTED_LAYERS
            );
        }

        if (wireCost <= 0) {

            throw new IllegalArgumentException(
                    "Wire cost must be positive"
            );
        }

        if (viaCost <= 0) {

            throw new IllegalArgumentException(
                    "Via cost must be positive"
            );
        }

        if (nonPreferredDirectionCost < 0
                || congestionCost < 0
                || bendCost < 0) {

            throw new IllegalArgumentException(
                    "Penalty costs cannot be negative"
            );
        }

        if (maxSearchNodes <= 0) {

            throw new IllegalArgumentException(
                    "Search node limit must be positive"
            );
        }

        if (maxRoutingPasses <= 0) {

            throw new IllegalArgumentException(
                    "Routing pass limit must be positive"
            );
        }

        long planarNodes =
                (long) floorplan.getDieWidth()
                        * floorplan.getDieHeight();

        if (planarNodes > MAX_GRID_NODES / layerCount) {

            throw new IllegalArgumentException(
                    "Routing grid exceeds supported node limit"
            );
        }

        this.layerCount = layerCount;

        this.wireCost = wireCost;

        this.viaCost = viaCost;

        this.nonPreferredDirectionCost =
                nonPreferredDirectionCost;

        this.congestionCost = congestionCost;

        this.bendCost = bendCost;

        this.maxSearchNodes = maxSearchNodes;

        this.maxRoutingPasses = maxRoutingPasses;

        this.allowVias = allowVias;

        this.allowNonPreferredDirection =
                allowNonPreferredDirection;

        this.layers = createLayers(layerCount);
    }

    // =========================================
    // DEFAULT CONFIGURATION
    // =========================================

    public static RoutingConfig createDefault() {

        return createDefault(
                FloorplanConfig.createDefault()
        );
    }

    public static RoutingConfig createDefault(
            FloorplanConfig floorplan
    ) {

        return new RoutingConfig(

                floorplan,

                DEFAULT_LAYER_COUNT,

                DEFAULT_WIRE_COST,

                DEFAULT_VIA_COST,

                DEFAULT_NON_PREFERRED_COST,

                DEFAULT_CONGESTION_COST,

                DEFAULT_BEND_COST,

                DEFAULT_MAX_SEARCH_NODES,

                DEFAULT_MAX_ROUTING_PASSES,

                true,

                true
        );
    }

    // =========================================
    // CREATE METAL LAYERS
    // =========================================

    private static List<RoutingLayer> createLayers(
            int count
    ) {

        java.util.ArrayList<RoutingLayer> result =
                new java.util.ArrayList<>();

        for (int index = 0; index < count; index++) {

            PreferredDirection direction =

                    index % 2 == 0

                    ? PreferredDirection.HORIZONTAL

                    : PreferredDirection.VERTICAL;

            result.add(

                    new RoutingLayer(

                            index,

                            "M" + (index + 1),

                            direction
                    )
            );
        }

        return List.copyOf(result);
    }

    // =========================================
    // CONFIGURATION GETTERS
    // =========================================

    public FloorplanConfig getFloorplan() {

        return floorplan;
    }

    public int getGridWidth() {

        return floorplan.getDieWidth();
    }

    public int getGridHeight() {

        return floorplan.getDieHeight();
    }

    public int getLayerCount() {

        return layerCount;
    }

    public int getWireCost() {

        return wireCost;
    }

    public int getViaCost() {

        return viaCost;
    }

    public int getNonPreferredDirectionCost() {

        return nonPreferredDirectionCost;
    }

    public int getCongestionCost() {

        return congestionCost;
    }

    public int getBendCost() {

        return bendCost;
    }

    public int getMaxSearchNodes() {

        return maxSearchNodes;
    }

    public int getMaxRoutingPasses() {

        return maxRoutingPasses;
    }

    public boolean isViaAllowed() {

        return allowVias && layerCount > 1;
    }

    public boolean isNonPreferredDirectionAllowed() {

        return allowNonPreferredDirection;
    }

    public List<RoutingLayer> getLayers() {

        return layers;
    }

    public RoutingLayer getLayer(int index) {

        if (!isValidLayer(index)) {

            throw new IllegalArgumentException(
                    "Invalid layer index: " + index
            );
        }

        return layers.get(index);
    }

    // =========================================
    // GRID GEOMETRY
    // =========================================

    public long getNodesPerLayer() {

        return (long) getGridWidth()
                * getGridHeight();
    }

    public long getTotalGridNodes() {

        return getNodesPerLayer() * layerCount;
    }

    public long getPlanarEdgesPerLayer() {

        long horizontalEdges =

                (long) (getGridWidth() - 1)
                        * getGridHeight();

        long verticalEdges =

                (long) getGridWidth()
                        * (getGridHeight() - 1);

        return horizontalEdges + verticalEdges;
    }

    public long getTotalPlanarEdges() {

        return getPlanarEdgesPerLayer()
                * layerCount;
    }

    public long getPotentialViaLocations() {

        if (!isViaAllowed()) {

            return 0;
        }

        return getNodesPerLayer()
                * (layerCount - 1);
    }

    public long getEnabledPlanarEdges() {

        if (allowNonPreferredDirection) {

            return getTotalPlanarEdges();
        }

        long horizontalEdges =

                (long) (getGridWidth() - 1)
                        * getGridHeight();

        long verticalEdges =

                (long) getGridWidth()
                        * (getGridHeight() - 1);

        long total = 0;

        for (RoutingLayer layer : layers) {

            total += layer.isHorizontalPreferred()

                    ? horizontalEdges

                    : verticalEdges;
        }

        return total;
    }

    public long getTotalPotentialConnections() {

        return getEnabledPlanarEdges()
                + getPotentialViaLocations();
    }

    // =========================================
    // COORDINATE VALIDATION
    // =========================================

    public boolean isValidLayer(int layer) {

        return layer >= 0
                && layer < layerCount;
    }

    public boolean isInsideGrid(
            int x,
            int y
    ) {

        return x >= 0
                && x < getGridWidth()
                && y >= 0
                && y < getGridHeight();
    }

    public boolean isValidNode(
            int x,
            int y,
            int layer
    ) {

        return isInsideGrid(x, y)
                && isValidLayer(layer);
    }

    // =========================================
    // ROUTING MOVEMENT RULES
    // =========================================

    public boolean isPreferredMove(

            int layer,

            int deltaX,

            int deltaY

    ) {

        if (!isValidLayer(layer)) {

            return false;
        }

        long distance =
                Math.abs((long) deltaX)
                        + Math.abs((long) deltaY);

        if (distance != 1) {

            return false;
        }

        RoutingLayer routingLayer =
                getLayer(layer);

        if (routingLayer.isHorizontalPreferred()) {

            return deltaY == 0;
        }

        return deltaX == 0;
    }

    public boolean canMove(

            int fromX,

            int fromY,

            int fromLayer,

            int toX,

            int toY,

            int toLayer

    ) {

        if (!isValidNode(fromX, fromY, fromLayer)
                || !isValidNode(toX, toY, toLayer)) {

            return false;
        }

        int deltaX = toX - fromX;

        int deltaY = toY - fromY;

        int deltaLayer = toLayer - fromLayer;

        // Adjacent-layer via movement

        if (deltaLayer != 0) {

            return isViaAllowed()

                    && deltaX == 0

                    && deltaY == 0

                    && Math.abs(deltaLayer) == 1;
        }

        // Horizontal or vertical movement only

        int distance = Math.abs(deltaX)
                + Math.abs(deltaY);

        if (distance != 1) {

            return false;
        }

        return allowNonPreferredDirection

                || isPreferredMove(
                        fromLayer,
                        deltaX,
                        deltaY
                );
    }

    // =========================================
    // BASE MOVEMENT COST
    // =========================================

    public long calculateBaseMoveCost(

            int fromX,

            int fromY,

            int fromLayer,

            int toX,

            int toY,

            int toLayer

    ) {

        if (!canMove(

                fromX,

                fromY,

                fromLayer,

                toX,

                toY,

                toLayer

        )) {

            throw new IllegalArgumentException(
                    "Illegal routing movement"
            );
        }

        if (fromLayer != toLayer) {

            return viaCost;
        }

        boolean preferred = isPreferredMove(

                fromLayer,

                toX - fromX,

                toY - fromY
        );

        return preferred

                ? wireCost

                : (long) wireCost
                        + nonPreferredDirectionCost;
    }

    // =========================================
    // A* LOWER-BOUND HEURISTIC
    // =========================================

    public long estimateMinimumCost(

            int fromX,

            int fromY,

            int fromLayer,

            int toX,

            int toY,

            int toLayer

    ) {

        if (!isValidNode(fromX, fromY, fromLayer)
                || !isValidNode(toX, toY, toLayer)) {

            throw new IllegalArgumentException(
                    "Invalid routing node"
            );
        }

        long planarDistance =

                Math.abs((long) toX - fromX)

                + Math.abs((long) toY - fromY);

        long layerDistance =

                Math.abs((long) toLayer - fromLayer);

        return planarDistance * wireCost

                + layerDistance * viaCost;
    }

    // =========================================
    // IMMUTABLE CONFIGURATION MODIFIERS
    // =========================================

    public RoutingConfig withLayerCount(
            int newLayerCount
    ) {

        return new RoutingConfig(

                floorplan,

                newLayerCount,

                wireCost,

                viaCost,

                nonPreferredDirectionCost,

                congestionCost,

                bendCost,

                maxSearchNodes,

                maxRoutingPasses,

                allowVias,

                allowNonPreferredDirection
        );
    }

    public RoutingConfig withViaAllowed(
            boolean enabled
    ) {

        return new RoutingConfig(

                floorplan,

                layerCount,

                wireCost,

                viaCost,

                nonPreferredDirectionCost,

                congestionCost,

                bendCost,

                maxSearchNodes,

                maxRoutingPasses,

                enabled,

                allowNonPreferredDirection
        );
    }

    public RoutingConfig withNonPreferredDirectionAllowed(
            boolean enabled
    ) {

        return new RoutingConfig(

                floorplan,

                layerCount,

                wireCost,

                viaCost,

                nonPreferredDirectionCost,

                congestionCost,

                bendCost,

                maxSearchNodes,

                maxRoutingPasses,

                allowVias,

                enabled
        );
    }

    public RoutingConfig withSearchLimits(

            int newMaxSearchNodes,

            int newMaxRoutingPasses

    ) {

        return new RoutingConfig(

                floorplan,

                layerCount,

                wireCost,

                viaCost,

                nonPreferredDirectionCost,

                congestionCost,

                bendCost,

                newMaxSearchNodes,

                newMaxRoutingPasses,

                allowVias,

                allowNonPreferredDirection
        );
    }

    public RoutingConfig withCosts(

            int newWireCost,

            int newViaCost,

            int newNonPreferredCost,

            int newCongestionCost,

            int newBendCost

    ) {

        return new RoutingConfig(

                floorplan,

                layerCount,

                newWireCost,

                newViaCost,

                newNonPreferredCost,

                newCongestionCost,

                newBendCost,

                maxSearchNodes,

                maxRoutingPasses,

                allowVias,

                allowNonPreferredDirection
        );
    }

    // =========================================
    // CONFIGURATION SUMMARY
    // =========================================

    public void displaySummary() {

        System.out.println();

        System.out.println(
                "========================================"
        );

        System.out.println(
                "REAL NETLIST ROUTING CONFIGURATION"
        );

        System.out.println(
                "========================================"
        );

        System.out.println(
                "Grid width: " + getGridWidth()
        );

        System.out.println(
                "Grid height: " + getGridHeight()
        );

        System.out.println(
                "Metal layers: " + layerCount
        );

        System.out.println(
                "Nodes per layer: " + getNodesPerLayer()
        );

        System.out.println(
                "Total grid nodes: " + getTotalGridNodes()
        );

        System.out.println(
                "Planar edges per layer: "
                        + getPlanarEdgesPerLayer()
        );

        System.out.println(
                "Total planar edges: "
                        + getTotalPlanarEdges()
        );

        System.out.println(
                "Enabled planar edges: "
                        + getEnabledPlanarEdges()
        );

        System.out.println(
                "Potential via locations: "
                        + getPotentialViaLocations()
        );

        System.out.println(
                "Total potential connections: "
                        + getTotalPotentialConnections()
        );

        System.out.println();

        System.out.println("METAL LAYER CONFIGURATION");

        for (RoutingLayer layer : layers) {

            System.out.println(

                    layer.name()

                    + " | Index: "

                    + layer.index()

                    + " | Preferred: "

                    + layer.preferredDirection()
            );
        }

        System.out.println();

        System.out.println("ROUTING COSTS");

        System.out.println(
                "Wire cost: " + wireCost
        );

        System.out.println(
                "Via cost: " + viaCost
        );

        System.out.println(
                "Non-preferred direction penalty: "
                        + nonPreferredDirectionCost
        );

        System.out.println(
                "Congestion penalty: " + congestionCost
        );

        System.out.println(
                "Bend penalty: " + bendCost
        );

        System.out.println();

        System.out.println("ROUTING RULES");

        System.out.println(
                "Vias enabled: " + isViaAllowed()
        );

        System.out.println(
                "Non-preferred movement enabled: "
                        + allowNonPreferredDirection
        );

        System.out.println(
                "Diagonal movement: DISABLED"
        );

        System.out.println(
                "Maximum search nodes: " + maxSearchNodes
        );

        System.out.println(
                "Maximum routing passes: " + maxRoutingPasses
        );

        System.out.println(
                "Grid units: Abstract layout units"
        );

        System.out.println(
                "Obstacles and occupancy: NOT BUILT"
        );

        System.out.println(
                "Actual routing: NOT PERFORMED"
        );

        System.out.println(
                "========================================"
        );
    }

    // =========================================
    // SELF-TEST UTILITIES
    // =========================================

    @FunctionalInterface
    private interface TestAction {

        void execute() throws Exception;
    }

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

    private static void expectInvalid(
            Runnable action
    ) {

        boolean rejected = false;

        try {

            action.run();

        } catch (IllegalArgumentException exception) {

            rejected = true;
        }

        require(
                rejected,
                "Invalid configuration was accepted"
        );
    }

    private static void runTest(

            String name,

            TestAction action

    ) {

        int number =
                passedTests + failedTests + 1;

        try {

            action.execute();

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

    // =========================================
    // MAIN TEST PROGRAM
    // =========================================

    public static void main(String[] args) {

        passedTests = 0;

        failedTests = 0;

        System.out.println(
                "========================================"
        );

        System.out.println(
                "SILICONROUTE V13 - ROUTING CONFIGURATION"
        );

        System.out.println(
                "Development: Day 14 - Step 1"
        );

        System.out.println(
                "========================================"
        );

        FloorplanConfig aluFloorplan =

                FloorplanConfig.createDefault()

                .withDieDimensions(64, 45);

        RoutingConfig config =
                createDefault(aluFloorplan);

        config.displaySummary();

        System.out.println();

        System.out.println(
                "RUNNING ROUTING CONFIGURATION TESTS"
        );

        System.out.println(
                "----------------------------------------"
        );

        // TEST 1

        runTest("Default routing configuration", () -> {

            require(
                    config.getLayerCount() == 2,
                    "Incorrect layer count"
            );

            require(
                    config.getWireCost() == 1,
                    "Incorrect wire cost"
            );

            require(
                    config.getViaCost() == 8,
                    "Incorrect via cost"
            );

            require(
                    config.isViaAllowed(),
                    "Vias should be enabled"
            );
        });

        // TEST 2

        runTest("ALU grid dimensions", () -> {

            require(
                    config.getGridWidth() == 64,
                    "Incorrect grid width"
            );

            require(
                    config.getGridHeight() == 45,
                    "Incorrect grid height"
            );

            require(
                    config.getNodesPerLayer() == 2880,
                    "Incorrect planar node count"
            );

            require(
                    config.getTotalGridNodes() == 5760,
                    "Incorrect total grid nodes"
            );
        });

        // TEST 3

        runTest("Metal layer directions", () -> {

            require(
                    config.getLayer(0)
                            .isHorizontalPreferred(),
                    "M1 direction mismatch"
            );

            require(
                    config.getLayer(1)
                            .isVerticalPreferred(),
                    "M2 direction mismatch"
            );
        });

        // TEST 4

        runTest("Grid coordinate validation", () -> {

            require(
                    config.isValidNode(0, 0, 0),
                    "Origin rejected"
            );

            require(
                    config.isValidNode(63, 44, 1),
                    "Valid boundary node rejected"
            );

            require(
                    !config.isValidNode(64, 44, 1),
                    "Invalid X accepted"
            );

            require(
                    !config.isValidNode(63, 45, 1),
                    "Invalid Y accepted"
            );

            require(
                    !config.isValidNode(-1, 0, 0),
                    "Negative coordinate accepted"
            );

            require(
                    !config.isValidNode(0, 0, 2),
                    "Invalid layer accepted"
            );
        });

        // TEST 5

        runTest("Planar edge calculations", () -> {

            require(
                    config.getPlanarEdgesPerLayer()
                            == 5651,
                    "Incorrect planar edge count"
            );

            require(
                    config.getTotalPlanarEdges()
                            == 11302,
                    "Incorrect total planar edges"
            );
        });

        // TEST 6

        runTest("Via location calculations", () -> {

            require(
                    config.getPotentialViaLocations()
                            == 2880,
                    "Incorrect via location count"
            );

            require(
                    config.getTotalPotentialConnections()
                            == 14182,
                    "Incorrect total connection count"
            );
        });

        // TEST 7

        runTest("Preferred routing movement", () -> {

            require(
                    config.isPreferredMove(0, 1, 0),
                    "M1 horizontal move rejected"
            );

            require(
                    config.isPreferredMove(1, 0, -1),
                    "M2 vertical move rejected"
            );

            require(
                    !config.isPreferredMove(0, 0, 1),
                    "Incorrect M1 preferred direction"
            );
        });

        // TEST 8

        runTest("Non-preferred movement rules", () -> {

            require(
                    config.canMove(5, 5, 0, 5, 6, 0),
                    "Non-preferred movement rejected"
            );

            RoutingConfig strict =

                    config.withNonPreferredDirectionAllowed(
                            false
                    );

            require(
                    !strict.canMove(5, 5, 0, 5, 6, 0),
                    "Strict direction rule violated"
            );

            require(
                    strict.getEnabledPlanarEdges() == 5651,
                    "Incorrect strict edge count"
            );
        });

        // TEST 9

        runTest("Adjacent layer via movement", () -> {

            require(
                    config.canMove(5, 5, 0, 5, 5, 1),
                    "Valid via rejected"
            );

            require(
                    config.canMove(5, 5, 1, 5, 5, 0),
                    "Reverse via rejected"
            );

            require(
                    !config.canMove(5, 5, 0, 6, 5, 1),
                    "Invalid diagonal via accepted"
            );
        });

        // TEST 10

        runTest("Illegal movement rejection", () -> {

            require(
                    !config.canMove(5, 5, 0, 6, 6, 0),
                    "Diagonal movement accepted"
            );

            require(
                    !config.canMove(5, 5, 0, 7, 5, 0),
                    "Multi-step movement accepted"
            );

            require(
                    !config.canMove(5, 5, 0, 5, 5, 0),
                    "Stationary movement accepted"
            );

            require(
                    !config.canMove(0, 0, 0, -1, 0, 0),
                    "Out-of-grid movement accepted"
            );
        });

        // TEST 11

        runTest("Base routing cost calculation", () -> {

            require(
                    config.calculateBaseMoveCost(
                            5, 5, 0,
                            6, 5, 0
                    ) == 1,
                    "Preferred wire cost mismatch"
            );

            require(
                    config.calculateBaseMoveCost(
                            5, 5, 0,
                            5, 6, 0
                    ) == 4,
                    "Non-preferred wire cost mismatch"
            );

            require(
                    config.calculateBaseMoveCost(
                            5, 5, 0,
                            5, 5, 1
                    ) == 8,
                    "Via cost mismatch"
            );

            expectInvalid(() ->

                    config.calculateBaseMoveCost(
                            5, 5, 0,
                            6, 6, 0
                    )
            );
        });

        // TEST 12

        runTest("A-star lower-bound heuristic", () -> {

            long estimate =

                    config.estimateMinimumCost(
                            2, 3, 0,
                            12, 8, 1
                    );

            require(
                    estimate == 23,
                    "Heuristic cost mismatch"
            );

            require(
                    config.estimateMinimumCost(
                            5, 5, 0,
                            5, 5, 0
                    ) == 0,
                    "Identical node heuristic must be zero"
            );
        });

        // TEST 13

        runTest("Four-layer routing configuration", () -> {

            RoutingConfig fourLayers =
                    config.withLayerCount(4);

            require(
                    fourLayers.getLayerCount() == 4,
                    "Layer expansion failed"
            );

            require(
                    fourLayers.getTotalGridNodes()
                            == 11520,
                    "Four-layer node count mismatch"
            );

            require(
                    fourLayers.getPotentialViaLocations()
                            == 8640,
                    "Four-layer via count mismatch"
            );

            require(
                    fourLayers.getLayer(2)
                            .isHorizontalPreferred(),
                    "M3 direction mismatch"
            );

            require(
                    fourLayers.getLayer(3)
                            .isVerticalPreferred(),
                    "M4 direction mismatch"
            );

            require(
                    !fourLayers.canMove(
                            5, 5, 0,
                            5, 5, 2
                    ),
                    "Non-adjacent via accepted"
            );
        });

        // TEST 14

        runTest("Single-layer routing configuration", () -> {

            RoutingConfig singleLayer =
                    config.withLayerCount(1);

            require(
                    singleLayer.getTotalGridNodes()
                            == 2880,
                    "Single-layer node count mismatch"
            );

            require(
                    !singleLayer.isViaAllowed(),
                    "Single-layer vias incorrectly enabled"
            );

            require(
                    singleLayer.getPotentialViaLocations()
                            == 0,
                    "Unexpected via locations"
            );
        });

        // TEST 15

        runTest("Via disabling", () -> {

            RoutingConfig disabled =
                    config.withViaAllowed(false);

            require(
                    !disabled.isViaAllowed(),
                    "Via disabling failed"
            );

            require(
                    !disabled.canMove(
                            5, 5, 0,
                            5, 5, 1
                    ),
                    "Disabled via movement accepted"
            );

            require(
                    disabled.getPotentialViaLocations()
                            == 0,
                    "Disabled via locations reported"
            );
        });

        // TEST 16

        runTest("Invalid configuration rejection", () -> {

            expectInvalid(() ->
                    config.withLayerCount(0)
            );

            expectInvalid(() ->
                    config.withLayerCount(9)
            );

            expectInvalid(() ->
                    config.withCosts(0, 8, 3, 5, 2)
            );

            expectInvalid(() ->
                    config.withCosts(1, 0, 3, 5, 2)
            );

            expectInvalid(() ->
                    config.withCosts(1, 8, -1, 5, 2)
            );

            expectInvalid(() ->
                    config.withSearchLimits(0, 3)
            );

            expectInvalid(() ->
                    config.withSearchLimits(1000, 0)
            );

            expectInvalid(() ->

                    createDefault(

                            FloorplanConfig.createDefault()

                            .withDieDimensions(2000, 2000)
                    )
            );
        });

        // TEST 17

        runTest("Immutable routing configuration", () -> {

            RoutingConfig modified =

                    config.withLayerCount(4)

                    .withCosts(2, 10, 4, 6, 3)

                    .withSearchLimits(100000, 5);

            require(
                    config.getLayerCount() == 2,
                    "Original layer count changed"
            );

            require(
                    config.getWireCost() == 1,
                    "Original wire cost changed"
            );

            require(
                    modified.getWireCost() == 2,
                    "Modified wire cost mismatch"
            );

            require(
                    modified.getMaxRoutingPasses() == 5,
                    "Modified pass limit mismatch"
            );

            boolean immutable = false;

            try {

                config.getLayers().clear();

            } catch (UnsupportedOperationException exception) {

                immutable = true;
            }

            require(
                    immutable,
                    "Layer collection is mutable"
            );
        });

        // TEST 18

        runTest("All five floorplan configurations", () -> {

            int[][] dimensions = {

                    {10, 11},

                    {12, 15},

                    {15, 18},

                    {24, 30},

                    {64, 45}
            };

            long totalNodes = 0;

            for (int[] size : dimensions) {

                FloorplanConfig floorplan =

                        FloorplanConfig.createDefault()

                        .withDieDimensions(
                                size[0],
                                size[1]
                        );

                RoutingConfig routing =
                        createDefault(floorplan);

                require(
                        routing.getGridWidth() == size[0],
                        "Floorplan width mismatch"
                );

                require(
                        routing.getGridHeight() == size[1],
                        "Floorplan height mismatch"
                );

                totalNodes +=
                        routing.getTotalGridNodes();
            }

            require(
                    totalNodes == 8320,
                    "Combined routing node count mismatch"
            );
        });

        // =====================================
        // HARDWARE ROUTING CONFIGURATION TABLE
        // =====================================

        System.out.println();

        System.out.println(
                "========================================"
        );

        System.out.println(
                "FIVE HARDWARE ROUTING CONFIGURATIONS"
        );

        System.out.println(
                "========================================"
        );

        String[] modules = {

                "simple_and",

                "half_adder",

                "full_adder",

                "ripple_carry_adder",

                "alu_4bit"
        };

        int[][] dimensions = {

                {10, 11},

                {12, 15},

                {15, 18},

                {24, 30},

                {64, 45}
        };

        System.out.printf(

                "%-22s %8s %8s %10s%n",

                "Module",

                "Grid",

                "Layers",

                "Nodes"
        );

        long combinedNodes = 0;

        long combinedVias = 0;

        for (int i = 0; i < modules.length; i++) {

            FloorplanConfig floorplan =

                    FloorplanConfig.createDefault()

                    .withDieDimensions(

                            dimensions[i][0],

                            dimensions[i][1]
                    );

            RoutingConfig routing =
                    createDefault(floorplan);

            System.out.printf(

                    "%-22s %8s %8d %10d%n",

                    modules[i],

                    routing.getGridWidth()

                            + "x"

                            + routing.getGridHeight(),

                    routing.getLayerCount(),

                    routing.getTotalGridNodes()
            );

            combinedNodes +=
                    routing.getTotalGridNodes();

            combinedVias +=
                    routing.getPotentialViaLocations();
        }

        System.out.println();

        System.out.println(
                "Combined routing grid nodes: "
                        + combinedNodes
        );

        System.out.println(
                "Combined potential via locations: "
                        + combinedVias
        );

        // =====================================
        // FINAL TEST REPORT
        // =====================================

        System.out.println();

        System.out.println(
                "========================================"
        );

        System.out.println(
                "FINAL ROUTING CONFIGURATION TEST REPORT"
        );

        System.out.println(
                "========================================"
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

                Locale.US,

                "Pass rate: %.2f%%%n",

                passedTests * 100.0 / totalTests
        );

        if (failedTests == 0) {

            System.out.println();

            System.out.println(
                    "ALL 18 ROUTING CONFIGURATION TESTS PASSED!"
            );

            System.out.println(
                    "ALL 5 REFERENCE FLOORPLANS CONFIGURED!"
            );

            System.out.println(
                    "MULTI-LAYER CONFIGURATION: VERIFIED"
            );

            System.out.println(
                    "ROUTING MOVEMENT RULES: VERIFIED"
            );

            System.out.println(
                    "ROUTING COST MODEL: VERIFIED"
            );

            System.out.println(
                    "ACTUAL ROUTING: NOT PERFORMED"
            );

            System.out.println(
                    "DAY 14 STEP 1 COMPLETE!"
            );

            System.out.println(
                    "NEXT: RoutingPin.java"
            );

        } else {

            throw new AssertionError(
                    "Routing configuration tests failed"
            );
        }

        System.out.println(
                "========================================"
        );
    }
}