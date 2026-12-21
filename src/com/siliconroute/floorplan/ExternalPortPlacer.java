package com.siliconroute.floorplan;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

import com.siliconroute.eda.YosysCell.BitRef;
import com.siliconroute.eda.YosysDesign;
import com.siliconroute.eda.YosysPort;
import com.siliconroute.eda.YosysNetlistImporter;

public final class ExternalPortPlacer {

    private static final Path NETLIST_DIRECTORY =
            Path.of(
                    System.getProperty("user.home"),
                    "Documents",
                    "SiliconRoute_EDA"
            );

    private ExternalPortPlacer() {
    }

    // =========================================
    // PHYSICAL BOUNDARY SIDES
    // =========================================

    public enum Side {

        LEFT,

        RIGHT,

        TOP,

        BOTTOM
    }

    // =========================================
    // TERMINAL PLACEMENT STRATEGIES
    // =========================================

    public enum PlacementStrategy {

        SEQUENTIAL,

        DISTRIBUTED
    }

    // =========================================
    // PLACEMENT STATUS
    // =========================================

    public enum PlacementStatus {

        SUCCESS,

        INVALID_DESIGN,

        INSUFFICIENT_CAPACITY,

        VALIDATION_FAILED
    }

    // =========================================
    // IMMUTABLE COORDINATE
    // =========================================

    public record Coordinate(

            int x,

            int y

    ) {

        public long manhattanDistance(
                Coordinate other
        ) {

            Objects.requireNonNull(other);

            return Math.abs((long) x - other.x())

                    + Math.abs((long) y - other.y());
        }
    }

    // =========================================
    // UNIQUE LOGICAL PORT BIT IDENTIFIER
    // =========================================

    public record PortBitKey(

            String portName,

            int bitPosition

    ) {

        public PortBitKey {

            Objects.requireNonNull(portName);

            if (bitPosition < 0) {

                throw new IllegalArgumentException(
                        "Negative bit position"
                );
            }
        }
    }

    // =========================================
    // IMMUTABLE PHYSICAL TERMINAL
    // =========================================

    public record Terminal(

            String portName,

            int portWidth,

            int bitPosition,

            int verilogIndex,

            String direction,

            BitRef bit,

            Side side,

            int slotIndex,

            int x,

            int y

    ) {

        public Terminal {

            Objects.requireNonNull(portName);

            Objects.requireNonNull(direction);

            Objects.requireNonNull(bit);

            Objects.requireNonNull(side);

            if (portWidth <= 0

                    || bitPosition < 0

                    || bitPosition >= portWidth) {

                throw new IllegalArgumentException(
                        "Invalid port bit position"
                );
            }

            if (slotIndex < 0 || x < 0 || y < 0) {

                throw new IllegalArgumentException(
                        "Invalid physical coordinate or slot"
                );
            }
        }

        public String getName() {

            if (portWidth == 1) {

                return portName;
            }

            return portName

                    + "["

                    + verilogIndex

                    + "]";
        }

        public PortBitKey getKey() {

            return new PortBitKey(

                    portName,

                    bitPosition
            );
        }

        public Coordinate getCoordinate() {

            return new Coordinate(x, y);
        }

        public boolean isInput() {

            return "input".equals(direction);
        }

        public boolean isOutput() {

            return "output".equals(direction);
        }

        public boolean isInout() {

            return "inout".equals(direction);
        }

        public boolean isSignal() {

            return bit.isSignal();
        }

        public boolean isConstant() {

            return bit.isConstant();
        }

        public String getElectricalDescription() {

            if (bit.isSignal()) {

                return "SIGNAL("

                        + bit.getSignalId()

                        + ")";
            }

            return "CONSTANT("

                    + bit.getConstant()

                    + ")";
        }

        public int getEdgePosition() {

            return switch (side) {

                case LEFT, RIGHT -> y;

                case TOP, BOTTOM -> x;
            };
        }

        public void displayDetails() {

            System.out.printf(

                    Locale.US,

                    "%-20s | %-6s | %-6s | "
                            + "Slot=%-3d | (%3d,%3d) | %s%n",

                    getName(),

                    direction,

                    side,

                    slotIndex,

                    x,

                    y,

                    getElectricalDescription()
            );
        }
    }

    // =========================================
    // INTERNAL LOGICAL PORT BIT
    // =========================================

    private record LogicalPortBit(

            YosysPort port,

            int bitPosition

    ) {

        private PortBitKey getKey() {

            return new PortBitKey(

                    port.getName(),

                    bitPosition
            );
        }
    }

    // =========================================
    // IMMUTABLE SIDE STATISTICS
    // =========================================

    public record SideStatistics(

            Side side,

            int capacity,

            int requiredTerminals,

            int placedTerminals,

            int minimumObservedSpacing

    ) {

        public int getRemainingCapacity() {

            return capacity - placedTerminals;
        }

        public int getCapacityDeficit() {

            return Math.max(

                    0,

                    requiredTerminals - capacity
            );
        }

        public double getUtilization() {

            if (capacity == 0) {

                return 0.0;
            }

            return placedTerminals

                    * 100.0 / capacity;
        }

        public void displayDetails() {

            System.out.printf(

                    Locale.US,

                    "%-6s | Capacity=%-3d | "
                            + "Required=%-3d | Placed=%-3d | "
                            + "Remaining=%-3d | Util=%.2f%%%n",

                    side,

                    capacity,

                    requiredTerminals,

                    placedTerminals,

                    getRemainingCapacity(),

                    getUtilization()
            );

            if (placedTerminals >= 2) {

                System.out.println(

                        "Minimum observed spacing: "

                                + minimumObservedSpacing
                );
            }
        }
    }

    // =========================================
    // IMMUTABLE PLACEMENT RESULT
    // =========================================

    public static final class TerminalPlacementResult {

        private final String moduleName;

        private final FloorplanConfig config;

        private final PlacementStrategy strategy;

        private final PlacementStatus status;

        private final int expectedTerminalCount;

        private final List<Terminal> terminals;

        private final Map<Side, SideStatistics>
                sideStatistics;

        private final List<String> errors;

        private final List<String> warnings;

        private final long elapsedNanoseconds;

        private TerminalPlacementResult(

                String moduleName,

                FloorplanConfig config,

                PlacementStrategy strategy,

                PlacementStatus status,

                int expectedTerminalCount,

                List<Terminal> terminals,

                Map<Side, SideStatistics> sideStatistics,

                List<String> errors,

                List<String> warnings,

                long elapsedNanoseconds

        ) {

            this.moduleName = moduleName;

            this.config = config;

            this.strategy = strategy;

            this.status = status;

            this.expectedTerminalCount =
                    expectedTerminalCount;

            this.terminals =
                    List.copyOf(terminals);

            this.sideStatistics =
                    Map.copyOf(sideStatistics);

            this.errors =
                    List.copyOf(errors);

            this.warnings =
                    List.copyOf(warnings);

            this.elapsedNanoseconds =
                    elapsedNanoseconds;
        }

        public String getModuleName() {

            return moduleName;
        }

        public FloorplanConfig getConfig() {

            return config;
        }

        public PlacementStrategy getStrategy() {

            return strategy;
        }

        public PlacementStatus getStatus() {

            return status;
        }

        public int getExpectedTerminalCount() {

            return expectedTerminalCount;
        }

        public List<Terminal> getTerminals() {

            return terminals;
        }

        public int getPlacedTerminalCount() {

            return terminals.size();
        }

        public int getUnplacedTerminalCount() {

            return expectedTerminalCount

                    - terminals.size();
        }

        public int getInputTerminalCount() {

            return (int) terminals.stream()

                    .filter(Terminal::isInput)

                    .count();
        }

        public int getOutputTerminalCount() {

            return (int) terminals.stream()

                    .filter(Terminal::isOutput)

                    .count();
        }

        public int getInoutTerminalCount() {

            return (int) terminals.stream()

                    .filter(Terminal::isInout)

                    .count();
        }

        public int getSignalTerminalCount() {

            return (int) terminals.stream()

                    .filter(Terminal::isSignal)

                    .count();
        }

        public int getConstantTerminalCount() {

            return (int) terminals.stream()

                    .filter(Terminal::isConstant)

                    .count();
        }

        public List<Terminal> getTerminalsBySide(

                Side side

        ) {

            return terminals.stream()

                    .filter(t -> t.side() == side)

                    .toList();
        }

        public List<Terminal> getTerminalsByPort(

                String portName

        ) {

            return terminals.stream()

                    .filter(t ->

                            t.portName().equals(portName)
                    )

                    .toList();
        }

        public List<Terminal> getTerminalsBySignalId(

                int signalId

        ) {

            return terminals.stream()

                    .filter(t ->

                            t.bit().isSignal()

                            && t.bit().getSignalId()
                                    == signalId
                    )

                    .toList();
        }

        public Optional<Terminal> findTerminal(

                String portName,

                int bitPosition

        ) {

            return terminals.stream()

                    .filter(t ->

                            t.portName().equals(portName)

                            && t.bitPosition() == bitPosition
                    )

                    .findFirst();
        }

        public Map<Side, SideStatistics>
                getSideStatistics() {

            return sideStatistics;
        }

        public SideStatistics getSideStatistics(

                Side side

        ) {

            return sideStatistics.get(side);
        }

        public List<String> getErrors() {

            return errors;
        }

        public List<String> getWarnings() {

            return warnings;
        }

        public int getErrorCount() {

            return errors.size();
        }

        public int getWarningCount() {

            return warnings.size();
        }

        public boolean isSuccessful() {

            return status == PlacementStatus.SUCCESS

                    && errors.isEmpty()

                    && getPlacedTerminalCount()

                            == expectedTerminalCount;
        }

        public double getPlacementCoverage() {

            if (expectedTerminalCount == 0) {

                return isSuccessful() ? 100.0 : 0.0;
            }

            return terminals.size()

                    * 100.0 / expectedTerminalCount;
        }

        public double getElapsedMilliseconds() {

            return elapsedNanoseconds / 1_000_000.0;
        }

        public void displayAllTerminals() {

            printSection("PHYSICAL TERMINAL COORDINATES");

            for (Side side : Side.values()) {

                System.out.println();

                System.out.println("SIDE: " + side);

                for (Terminal terminal :

                        getTerminalsBySide(side)) {

                    terminal.displayDetails();
                }
            }
        }

        public void displaySummary() {

            printSection("EXTERNAL PORT PLACEMENT RESULT");

            System.out.println(

                    "Module: " + moduleName
            );

            System.out.println(

                    "Status: " + status
            );

            System.out.println(

                    "Strategy: " + strategy
            );

            System.out.println(

                    "Die dimensions: "

                            + config.getDieWidth()

                            + " x "

                            + config.getDieHeight()
            );

            System.out.println(

                    "Terminal spacing: "

                            + config.getTerminalSpacing()
            );

            System.out.println(

                    "Expected terminals: "

                            + expectedTerminalCount
            );

            System.out.println(

                    "Placed terminals: "

                            + getPlacedTerminalCount()
            );

            System.out.println(

                    "Unplaced terminals: "

                            + getUnplacedTerminalCount()
            );

            System.out.println(

                    "Input terminals: "

                            + getInputTerminalCount()
            );

            System.out.println(

                    "Output terminals: "

                            + getOutputTerminalCount()
            );

            System.out.println(

                    "Bidirectional terminals: "

                            + getInoutTerminalCount()
            );

            System.out.println(

                    "Signal terminals: "

                            + getSignalTerminalCount()
            );

            System.out.println(

                    "Constant terminals: "

                            + getConstantTerminalCount()
            );

            System.out.printf(

                    Locale.US,

                    "Placement coverage: %.2f%%%n",

                    getPlacementCoverage()
            );

            printSection("BOUNDARY CAPACITY ANALYSIS");

            for (Side side : Side.values()) {

                sideStatistics.get(side)

                        .displayDetails();
            }

            printSection("VALIDATION REPORT");

            System.out.println(

                    "Errors: " + errors.size()
            );

            System.out.println(

                    "Warnings: " + warnings.size()
            );

            for (String error : errors) {

                System.out.println("ERROR: " + error);
            }

            for (String warning : warnings) {

                System.out.println("WARNING: " + warning);
            }

            System.out.printf(

                    Locale.US,

                    "Execution time: %.3f ms%n",

                    getElapsedMilliseconds()
            );

            System.out.println(

                    "External terminal placement: "

                            + (isSuccessful()

                            ? "COMPLETED"

                            : "FAILED")
            );

            System.out.println(

                    "Internal gate placement: NOT PERFORMED"
            );

            System.out.println(

                    "Routing: NOT PERFORMED"
            );

            System.out.println(

                    "Units: Abstract layout units"
            );
        }
    }

    // =========================================
    // DETERMINE SIDE FROM PORT DIRECTION
    // =========================================

    public static Side getSideForDirection(

            String direction

    ) {

        Objects.requireNonNull(direction);

        return switch (direction) {

            case "input" -> Side.LEFT;

            case "output" -> Side.RIGHT;

            case "inout" -> Side.TOP;

            default -> throw new IllegalArgumentException(

                    "Unsupported port direction: "

                            + direction
            );
        };
    }

    // =========================================
    // REUSE EXISTING BOUNDARY CAPACITY RULES
    // =========================================

    public static int getSideCapacity(

            FloorplanConfig config,

            Side side

    ) {

        Objects.requireNonNull(config);

        Objects.requireNonNull(side);

        return switch (side) {

            case LEFT ->

                    config.getLeftTerminalCapacity();

            case RIGHT ->

                    config.getRightTerminalCapacity();

            case TOP ->

                    config.getTopTerminalCapacity();

            case BOTTOM ->

                    config.getBottomTerminalCapacity();
        };
    }

    // =========================================
    // GENERATE TERMINAL SLOT INDICES
    // =========================================

    public static List<Integer> calculateSlotIndices(

            int terminalCount,

            int capacity,

            PlacementStrategy strategy

    ) {

        Objects.requireNonNull(strategy);

        if (terminalCount < 0 || capacity < 0) {

            throw new IllegalArgumentException(

                    "Negative terminal count or capacity"
            );
        }

        if (terminalCount > capacity) {

            throw new IllegalArgumentException(

                    "Terminal count exceeds side capacity"
            );
        }

        ArrayList<Integer> slots =
                new ArrayList<>();

        if (terminalCount == 0) {

            return List.of();
        }

        for (int i = 0; i < terminalCount; i++) {

            int slot;

            if (strategy == PlacementStrategy.SEQUENTIAL) {

                slot = i;

            } else if (terminalCount == 1) {

                slot = (capacity - 1) / 2;

            } else {

                slot = (int) Math.round(

                        i * (double) (capacity - 1)

                        / (terminalCount - 1)
                );
            }

            slots.add(slot);
        }

        return List.copyOf(slots);
    }

    // =========================================
    // CONVERT SLOT INTO PHYSICAL COORDINATE
    // =========================================

    public static Coordinate calculateCoordinate(

            FloorplanConfig config,

            Side side,

            int slotIndex

    ) {

        int capacity = getSideCapacity(config, side);

        if (slotIndex < 0 || slotIndex >= capacity) {

            throw new IllegalArgumentException(

                    "Slot index outside side capacity"
            );
        }

        int position = Math.toIntExact(

                (slotIndex + 1L)

                * config.getTerminalSpacing()
        );

        return switch (side) {

            case LEFT ->

                    new Coordinate(0, position);

            case RIGHT ->

                    new Coordinate(

                            config.getDieWidth() - 1,

                            position
                    );

            case TOP ->

                    new Coordinate(position, 0);

            case BOTTOM ->

                    new Coordinate(

                            position,

                            config.getDieHeight() - 1
                    );
        };
    }

    // =========================================
    // CHECK WHETHER COORDINATE IS A CORNER
    // =========================================

    public static boolean isCorner(

            Coordinate coordinate,

            FloorplanConfig config

    ) {

        boolean horizontalEdge =

                coordinate.x() == 0

                || coordinate.x()

                        == config.getDieWidth() - 1;

        boolean verticalEdge =

                coordinate.y() == 0

                || coordinate.y()

                        == config.getDieHeight() - 1;

        return horizontalEdge && verticalEdge;
    }

    // =========================================
    // CHECK BOUNDARY POSITION
    // =========================================

    public static boolean isOnAssignedBoundary(

            Terminal terminal,

            FloorplanConfig config

    ) {

        int x = terminal.x();

        int y = terminal.y();

        if (x < 0

                || x >= config.getDieWidth()

                || y < 0

                || y >= config.getDieHeight()) {

            return false;
        }

        return switch (terminal.side()) {

            case LEFT -> x == 0;

            case RIGHT ->

                    x == config.getDieWidth() - 1;

            case TOP -> y == 0;

            case BOTTOM ->

                    y == config.getDieHeight() - 1;
        };
    }

    // =========================================
    // DEFAULT TERMINAL PLACEMENT
    // =========================================

    public static TerminalPlacementResult place(

            YosysDesign design,

            FloorplanConfig config

    ) {

        return place(

                design,

                config,

                PlacementStrategy.DISTRIBUTED
        );
    }

    // =========================================
    // AUTOMATIC FLOORPLAN INTEGRATION
    // =========================================

    public static TerminalPlacementResult place(

            YosysDesign design,

            DynamicFloorplanner.OptimizationResult
                    optimization

    ) {

        Objects.requireNonNull(design);

        Objects.requireNonNull(optimization);

        if (!design.getModuleName().equals(

                optimization.getModuleName())) {

            throw new IllegalArgumentException(

                    "Design and optimization module mismatch"
            );
        }

        FloorplanConfig config =

                optimization.getSelectedConfig()

                        .orElseThrow(

                                () -> new IllegalArgumentException(

                                        "Optimization has no selected floorplan"
                                )
                        );

        return place(design, config);
    }

    // =========================================
    // MAIN TERMINAL PLACEMENT ENGINE
    // =========================================

    public static TerminalPlacementResult place(

            YosysDesign design,

            FloorplanConfig config,

            PlacementStrategy strategy

    ) {

        Objects.requireNonNull(design);

        Objects.requireNonNull(config);

        Objects.requireNonNull(strategy);

        long startTime = System.nanoTime();

        ArrayList<String> errors =
                new ArrayList<>();

        ArrayList<String> warnings =
                new ArrayList<>();

        ArrayList<Terminal> terminals =
                new ArrayList<>();

        EnumMap<Side, List<LogicalPortBit>> groups =

                new EnumMap<>(Side.class);

        for (Side side : Side.values()) {

            groups.put(side, new ArrayList<>());
        }

        // -------------------------------------
        // Validate logical connectivity
        // -------------------------------------

        if (!design.isConnectivityBuilt()) {

            errors.add(

                    "Logical connectivity has not been built"
            );

        } else {

            YosysDesign.ValidationReport validation =

                    design.validateDesign();

            errors.addAll(validation.errors());

            warnings.addAll(validation.warnings());
        }

        // -------------------------------------
        // Deterministic port ordering
        // -------------------------------------

        ArrayList<YosysPort> ports =

                new ArrayList<>(

                        design.getPorts().values()
                );

        ports.sort(

                Comparator.comparing(

                        YosysPort::getName
                )
        );

        int expectedTerminalCount = 0;

        // -------------------------------------
        // Expand logical buses into port bits
        // -------------------------------------

        for (YosysPort port : ports) {

            expectedTerminalCount = Math.addExact(

                    expectedTerminalCount,

                    port.getWidth()
            );

            Side side;

            try {

                side = getSideForDirection(

                        port.getDirection()
                );

            } catch (IllegalArgumentException exception) {

                errors.add(

                        "Invalid direction for port: "

                                + port.getName()
                );

                continue;
            }

            for (int position = 0;

                    position < port.getWidth();

                    position++) {

                groups.get(side).add(

                        new LogicalPortBit(

                                port,

                                position
                        )
                );
            }
        }

        // -------------------------------------
        // Stop if logical design is invalid
        // -------------------------------------

        if (!errors.isEmpty()) {

            return createResult(

                    design,

                    config,

                    strategy,

                    PlacementStatus.INVALID_DESIGN,

                    expectedTerminalCount,

                    groups,

                    terminals,

                    errors,

                    warnings,

                    startTime
            );
        }

        // -------------------------------------
        // Check every side before placement
        // -------------------------------------

        for (Side side : Side.values()) {

            int required = groups.get(side).size();

            int capacity = getSideCapacity(

                    config,

                    side
            );

            if (required > capacity) {

                errors.add(

                        side

                        + " capacity insufficient: required="

                        + required

                        + ", available="

                        + capacity
                );
            }
        }

        // -------------------------------------
        // All-or-nothing capacity policy
        // -------------------------------------

        if (!errors.isEmpty()) {

            return createResult(

                    design,

                    config,

                    strategy,

                    PlacementStatus.INSUFFICIENT_CAPACITY,

                    expectedTerminalCount,

                    groups,

                    terminals,

                    errors,

                    warnings,

                    startTime
            );
        }

        // -------------------------------------
        // Place physical terminals
        // -------------------------------------

        for (Side side : Side.values()) {

            List<LogicalPortBit> logicalBits =

                    groups.get(side);

            List<Integer> slots =

                    calculateSlotIndices(

                            logicalBits.size(),

                            getSideCapacity(config, side),

                            strategy
                    );

            for (int i = 0;

                    i < logicalBits.size();

                    i++) {

                LogicalPortBit logicalBit =

                        logicalBits.get(i);

                YosysPort port = logicalBit.port();

                int bitPosition =

                        logicalBit.bitPosition();

                int slotIndex = slots.get(i);

                Coordinate coordinate =

                        calculateCoordinate(

                                config,

                                side,

                                slotIndex
                        );

                Terminal terminal = new Terminal(

                        port.getName(),

                        port.getWidth(),

                        bitPosition,

                        port.getVerilogIndex(bitPosition),

                        port.getDirection(),

                        port.getBit(bitPosition),

                        side,

                        slotIndex,

                        coordinate.x(),

                        coordinate.y()
                );

                terminals.add(terminal);
            }
        }

        // -------------------------------------
        // Validate generated physical terminals
        // -------------------------------------

        errors.addAll(

                validateTerminals(

                        design,

                        config,

                        terminals
                )
        );

        if (expectedTerminalCount == 0) {

            warnings.add(

                    "Design contains no external terminals"
            );
        }

        PlacementStatus status =

                errors.isEmpty()

                ? PlacementStatus.SUCCESS

                : PlacementStatus.VALIDATION_FAILED;

        return createResult(

                design,

                config,

                strategy,

                status,

                expectedTerminalCount,

                groups,

                terminals,

                errors,

                warnings,

                startTime
        );
    }

    // =========================================
    // INDEPENDENT TERMINAL VALIDATION
    // =========================================

    public static List<String> validateTerminals(

            YosysDesign design,

            FloorplanConfig config,

            List<Terminal> terminals

    ) {

        Objects.requireNonNull(design);

        Objects.requireNonNull(config);

        Objects.requireNonNull(terminals);

        ArrayList<String> errors =
                new ArrayList<>();

        Map<PortBitKey, LogicalPortBit> expected =

                new LinkedHashMap<>();

        Set<PortBitKey> seenKeys =
                new HashSet<>();

        Set<Coordinate> seenCoordinates =
                new HashSet<>();

        EnumMap<Side, List<Integer>> positions =

                new EnumMap<>(Side.class);

        for (Side side : Side.values()) {

            positions.put(side, new ArrayList<>());
        }

        // -------------------------------------
        // Build expected logical terminal set
        // -------------------------------------

        for (YosysPort port :

                design.getPorts().values()) {

            for (int i = 0;

                    i < port.getWidth();

                    i++) {

                LogicalPortBit logicalBit =

                        new LogicalPortBit(port, i);

                expected.put(

                        logicalBit.getKey(),

                        logicalBit
                );
            }
        }

        // -------------------------------------
        // Validate every physical terminal
        // -------------------------------------

        for (Terminal terminal : terminals) {

            if (terminal == null) {

                errors.add("Null physical terminal");

                continue;
            }

            String name = terminal.getName();

            if (!seenKeys.add(terminal.getKey())) {

                errors.add(

                        "Duplicate logical terminal: "

                                + name
                );
            }

            if (!seenCoordinates.add(

                    terminal.getCoordinate())) {

                errors.add(

                        "Duplicate physical coordinate: "

                                + terminal.getCoordinate()
                );
            }

            if (!isOnAssignedBoundary(

                    terminal,

                    config)) {

                errors.add(

                        "Invalid boundary position: "

                                + name
                );
            }

            if (isCorner(

                    terminal.getCoordinate(),

                    config)) {

                errors.add(

                        "Terminal occupies reserved corner: "

                                + name
                );
            }

            // Validate side assignment.

            try {

                Side requiredSide =

                        getSideForDirection(

                                terminal.direction()
                        );

                if (requiredSide != terminal.side()) {

                    errors.add(

                            "Incorrect side assignment: "

                                    + name
                    );
                }

            } catch (IllegalArgumentException exception) {

                errors.add(

                        "Unsupported terminal direction: "

                                + name
                );
            }

            // Validate slot and coordinate agreement.

            try {

                Coordinate expectedCoordinate =

                        calculateCoordinate(

                                config,

                                terminal.side(),

                                terminal.slotIndex()
                        );

                if (!expectedCoordinate.equals(

                        terminal.getCoordinate())) {

                    errors.add(

                            "Slot-coordinate mismatch: "

                                    + name
                    );
                }

            } catch (IllegalArgumentException exception) {

                errors.add(

                        "Invalid terminal slot: "

                                + name
                );
            }

            // Validate original logical information.

            LogicalPortBit logicalBit =

                    expected.get(terminal.getKey());

            if (logicalBit == null) {

                errors.add(

                        "Unexpected physical terminal: "

                                + name
                );

            } else {

                YosysPort port = logicalBit.port();

                int position = logicalBit.bitPosition();

                if (terminal.portWidth()

                        != port.getWidth()) {

                    errors.add(

                            "Port width mismatch: "

                                    + name
                    );
                }

                if (!terminal.direction().equals(

                        port.getDirection())) {

                    errors.add(

                            "Port direction mismatch: "

                                    + name
                    );
                }

                if (terminal.verilogIndex()

                        != port.getVerilogIndex(position)) {

                    errors.add(

                            "Verilog index mismatch: "

                                    + name
                    );
                }

                if (!terminal.bit().equals(

                        port.getBit(position))) {

                    errors.add(

                            "Electrical bit mismatch: "

                                    + name
                    );
                }
            }

            positions.get(terminal.side()).add(

                    terminal.getEdgePosition()
            );
        }

        // -------------------------------------
        // Check missing logical port bits
        // -------------------------------------

        for (PortBitKey key : expected.keySet()) {

            if (!seenKeys.contains(key)) {

                errors.add(

                        "Missing physical terminal: "

                                + key
                );
            }
        }

        // -------------------------------------
        // Check capacity and terminal spacing
        // -------------------------------------

        for (Side side : Side.values()) {

            List<Integer> sidePositions =

                    positions.get(side);

            if (sidePositions.size()

                    > getSideCapacity(config, side)) {

                errors.add(

                        "Boundary capacity exceeded: "

                                + side
                );
            }

            sidePositions.sort(Integer::compareTo);

            for (int i = 1;

                    i < sidePositions.size();

                    i++) {

                long separation =

                        (long) sidePositions.get(i)

                        - sidePositions.get(i - 1);

                if (separation

                        < config.getTerminalSpacing()) {

                    errors.add(

                            "Terminal spacing violation on "

                                    + side
                    );
                }
            }
        }

        if (terminals.size() != expected.size()) {

            errors.add(

                    "Physical terminal count mismatch"
            );
        }

        return List.copyOf(errors);
    }

    // =========================================
    // CALCULATE SIDE STATISTICS
    // =========================================

    private static Map<Side, SideStatistics>
            calculateSideStatistics(

                    FloorplanConfig config,

                    Map<Side, List<LogicalPortBit>> groups,

                    List<Terminal> terminals

    ) {

        EnumMap<Side, SideStatistics> statistics =

                new EnumMap<>(Side.class);

        for (Side side : Side.values()) {

            List<Integer> positions = terminals.stream()

                    .filter(t -> t.side() == side)

                    .map(Terminal::getEdgePosition)

                    .sorted()

                    .toList();

            int minimumSpacing = 0;

            if (positions.size() >= 2) {

                minimumSpacing = Integer.MAX_VALUE;

                for (int i = 1;

                        i < positions.size();

                        i++) {

                    minimumSpacing = Math.min(

                            minimumSpacing,

                            positions.get(i)

                            - positions.get(i - 1)
                    );
                }
            }

            statistics.put(

                    side,

                    new SideStatistics(

                            side,

                            getSideCapacity(config, side),

                            groups.get(side).size(),

                            positions.size(),

                            minimumSpacing
                    )
            );
        }

        return statistics;
    }

    // =========================================
    // BUILD IMMUTABLE RESULT
    // =========================================

    private static TerminalPlacementResult createResult(

            YosysDesign design,

            FloorplanConfig config,

            PlacementStrategy strategy,

            PlacementStatus status,

            int expectedTerminalCount,

            Map<Side, List<LogicalPortBit>> groups,

            List<Terminal> terminals,

            List<String> errors,

            List<String> warnings,

            long startTime

    ) {

        Map<Side, SideStatistics> statistics =

                calculateSideStatistics(

                        config,

                        groups,

                        terminals
                );

        return new TerminalPlacementResult(

                design.getModuleName(),

                config,

                strategy,

                status,

                expectedTerminalCount,

                terminals,

                statistics,

                errors,

                warnings,

                System.nanoTime() - startTime
        );
    }

    // =========================================
    // IMPORT REAL HARDWARE DESIGN
    // =========================================

    private static YosysDesign loadDesign(

            String moduleName

    ) throws IOException {

        YosysNetlistImporter importer =

                new YosysNetlistImporter();

        return importer.importNetlist(

                NETLIST_DIRECTORY.resolve(

                        moduleName + ".json"
                ),

                moduleName
        );
    }

    // =========================================
    // TEST UTILITIES
    // =========================================

    private static void require(

            boolean condition,

            String message

    ) {

        if (!condition) {

            throw new AssertionError(message);
        }
    }

    private static void printSection(String title) {

        System.out.println();

        System.out.println(

                "========================================"
        );

        System.out.println(title);

        System.out.println(

                "========================================"
        );
    }

    private static void printPassed(int testNumber) {

        System.out.println(

                "TEST " + testNumber + " PASSED"
        );
    }

    private static void verifySuccessfulPlacement(

            YosysDesign design,

            TerminalPlacementResult result

    ) {

        require(

                result.isSuccessful(),

                "Placement failed: " + result.getErrors()
        );

        require(

                result.getPlacedTerminalCount()

                        == design.getTotalPortBits(),

                "Incorrect terminal count"
        );

        require(

                result.getInputTerminalCount()

                        == design.getInputBitCount(),

                "Incorrect input terminal count"
        );

        require(

                result.getOutputTerminalCount()

                        == design.getOutputBitCount(),

                "Incorrect output terminal count"
        );

        require(

                result.getInoutTerminalCount()

                        == design.getInoutBitCount(),

                "Incorrect inout terminal count"
        );

        require(

                validateTerminals(

                        design,

                        result.getConfig(),

                        result.getTerminals()

                ).isEmpty(),

                "Independent terminal validation failed"
        );
    }

    // =========================================
    // CREATE SYNTHETIC BUS TEST DESIGN
    // =========================================

    private static YosysDesign createBusTestDesign() {

        YosysDesign design =

                new YosysDesign("bus_index_test");

        List<BitRef> bits = List.of(

                BitRef.signal(100),

                BitRef.signal(101),

                BitRef.signal(102),

                BitRef.signal(103)
        );

        // Descending Verilog range [7:4].

        design.addPort(

                new YosysPort(

                        "data_in",

                        "input",

                        bits,

                        4,

                        false,

                        false
                )
        );

        // Ascending Verilog range [4:7].

        design.addPort(

                new YosysPort(

                        "data_out",

                        "output",

                        bits,

                        4,

                        true,

                        false
                )
        );

        design.buildConnectivity();

        return design;
    }

    // =========================================
    // MAIN TEST PROGRAM
    // =========================================

    public static void main(String[] args)

            throws IOException {

        printSection(

                "SILICONROUTE V12 - EXTERNAL PORT PLACER"
        );

        System.out.println(

                "Development: Day 13 - Step 4"
        );

        System.out.println(

                "Netlist directory: " + NETLIST_DIRECTORY
        );

        FloorplanConfig reference =

                FloorplanConfig.createDefault();

        YosysDesign alu = loadDesign("alu_4bit");

        // =====================================
        // TEST 1: DIRECTION AND SIDE POLICY
        // =====================================

        printSection(

                "TEST 1: DIRECTION AND SIDE POLICY"
        );

        require(

                getSideForDirection("input") == Side.LEFT,

                "Incorrect input side"
        );

        require(

                getSideForDirection("output") == Side.RIGHT,

                "Incorrect output side"
        );

        require(

                getSideForDirection("inout") == Side.TOP,

                "Incorrect bidirectional side"
        );

        boolean unknownRejected = false;

        try {

            getSideForDirection("unknown");

        } catch (IllegalArgumentException exception) {

            unknownRejected = true;
        }

        require(

                unknownRejected,

                "Unknown direction was accepted"
        );

        printPassed(1);

        // =====================================
        // TEST 2: SLOT GENERATION
        // =====================================

        printSection(

                "TEST 2: SLOT GENERATION"
        );

        require(

                calculateSlotIndices(

                        4, 10,

                        PlacementStrategy.SEQUENTIAL

                ).equals(List.of(0, 1, 2, 3)),

                "Incorrect sequential slots"
        );

        require(

                calculateSlotIndices(

                        4, 10,

                        PlacementStrategy.DISTRIBUTED

                ).equals(List.of(0, 3, 6, 9)),

                "Incorrect distributed slots"
        );

        require(

                calculateSlotIndices(

                        1, 21,

                        PlacementStrategy.DISTRIBUTED

                ).equals(List.of(10)),

                "Incorrect single-terminal slot"
        );

        require(

                calculateSlotIndices(

                        0, 0,

                        PlacementStrategy.DISTRIBUTED

                ).isEmpty(),

                "Empty side should contain no slots"
        );

        printPassed(2);

        // =====================================
        // TEST 3: PHYSICAL COORDINATES
        // =====================================

        printSection(

                "TEST 3: PHYSICAL COORDINATES"
        );

        FloorplanConfig coordinateConfig =

                reference.withDieDimensions(64, 45);

        require(

                calculateCoordinate(

                        coordinateConfig,

                        Side.LEFT,

                        0

                ).equals(new Coordinate(0, 2)),

                "Incorrect left coordinate"
        );

        require(

                calculateCoordinate(

                        coordinateConfig,

                        Side.RIGHT,

                        0

                ).equals(new Coordinate(63, 2)),

                "Incorrect right coordinate"
        );

        require(

                calculateCoordinate(

                        coordinateConfig,

                        Side.TOP,

                        0

                ).equals(new Coordinate(2, 0)),

                "Incorrect top coordinate"
        );

        require(

                calculateCoordinate(

                        coordinateConfig,

                        Side.BOTTOM,

                        0

                ).equals(new Coordinate(2, 44)),

                "Incorrect bottom coordinate"
        );

        printPassed(3);

        // =====================================
        // TEST 4: SIMPLE AND TERMINALS
        // =====================================

        printSection(

                "TEST 4: SIMPLE AND TERMINALS"
        );

        YosysDesign simpleAnd =

                loadDesign("simple_and");

        DynamicFloorplanner.OptimizationResult andPlan =

                DynamicFloorplanner.optimize(simpleAnd);

        TerminalPlacementResult andResult =

                place(simpleAnd, andPlan);

        verifySuccessfulPlacement(

                simpleAnd,

                andResult
        );

        require(

                andResult.getPlacedTerminalCount() == 3,

                "AND should contain three terminals"
        );

        require(

                andResult.getInputTerminalCount() == 2,

                "AND should contain two inputs"
        );

        require(

                andResult.getOutputTerminalCount() == 1,

                "AND should contain one output"
        );

        andResult.displayAllTerminals();

        printPassed(4);

        // =====================================
        // TEST 5: OPTIMIZED ALU PLACEMENT
        // =====================================

        printSection(

                "TEST 5: OPTIMIZED ALU PLACEMENT"
        );

        DynamicFloorplanner.OptimizationResult aluPlan =

                DynamicFloorplanner.optimize(alu);

        TerminalPlacementResult aluResult =

                place(alu, aluPlan);

        verifySuccessfulPlacement(alu, aluResult);

        require(

                aluResult.getPlacedTerminalCount() == 18,

                "ALU should contain 18 terminals"
        );

        require(

                aluResult.getInputTerminalCount() == 11,

                "ALU should contain 11 input terminals"
        );

        require(

                aluResult.getOutputTerminalCount() == 7,

                "ALU should contain 7 output terminals"
        );

        require(

                aluResult.getConfig().getDieWidth() == 64

                && aluResult.getConfig().getDieHeight() == 45,

                "Unexpected optimized ALU dimensions"
        );

        aluResult.displaySummary();

        aluResult.displayAllTerminals();

        printPassed(5);

        // =====================================
        // TEST 6: BOUNDARY CAPACITY
        // =====================================

        printSection(

                "TEST 6: BOUNDARY CAPACITY"
        );

        require(

                aluResult.getSideStatistics(Side.LEFT)

                        .capacity() == 21,

                "Incorrect left capacity"
        );

        require(

                aluResult.getSideStatistics(Side.RIGHT)

                        .capacity() == 21,

                "Incorrect right capacity"
        );

        require(

                aluResult.getSideStatistics(Side.TOP)

                        .capacity() == 31,

                "Incorrect top capacity"
        );

        require(

                aluResult.getSideStatistics(Side.LEFT)

                        .getRemainingCapacity() == 10,

                "Incorrect remaining input capacity"
        );

        require(

                aluResult.getSideStatistics(Side.RIGHT)

                        .getRemainingCapacity() == 14,

                "Incorrect remaining output capacity"
        );

        printPassed(6);

        // =====================================
        // TEST 7: UNIQUE PHYSICAL COORDINATES
        // =====================================

        printSection(

                "TEST 7: UNIQUE PHYSICAL COORDINATES"
        );

        Set<Coordinate> coordinates =

                new HashSet<>();

        for (Terminal terminal :

                aluResult.getTerminals()) {

            require(

                    coordinates.add(

                            terminal.getCoordinate()
                    ),

                    "Duplicate physical coordinate"
            );
        }

        require(

                coordinates.size() == 18,

                "Incorrect unique coordinate count"
        );

        System.out.println(

                "Unique ALU coordinates: "

                        + coordinates.size()
        );

        printPassed(7);

        // =====================================
        // TEST 8: CORNER AND BOUNDARY SAFETY
        // =====================================

        printSection(

                "TEST 8: CORNER AND BOUNDARY SAFETY"
        );

        for (Terminal terminal :

                aluResult.getTerminals()) {

            require(

                    !isCorner(

                            terminal.getCoordinate(),

                            aluResult.getConfig()
                    ),

                    "Terminal occupies corner"
            );

            require(

                    isOnAssignedBoundary(

                            terminal,

                            aluResult.getConfig()
                    ),

                    "Terminal is outside assigned boundary"
            );
        }

        printPassed(8);

        // =====================================
        // TEST 9: TERMINAL SPACING
        // =====================================

        printSection(

                "TEST 9: TERMINAL SPACING"
        );

        require(

                aluResult.getSideStatistics(Side.LEFT)

                        .minimumObservedSpacing() == 4,

                "Incorrect distributed input spacing"
        );

        require(

                aluResult.getSideStatistics(Side.RIGHT)

                        .minimumObservedSpacing() == 6,

                "Incorrect distributed output spacing"
        );

        System.out.println(

                "Minimum input spacing: "

                        + aluResult

                        .getSideStatistics(Side.LEFT)

                        .minimumObservedSpacing()
        );

        System.out.println(

                "Minimum output spacing: "

                        + aluResult

                        .getSideStatistics(Side.RIGHT)

                        .minimumObservedSpacing()
        );

        printPassed(9);

        // =====================================
        // TEST 10: ELECTRICAL CONNECTIVITY
        // =====================================

        printSection(

                "TEST 10: ELECTRICAL CONNECTIVITY"
        );

        for (YosysPort port :

                alu.getPorts().values()) {

            for (int i = 0;

                    i < port.getWidth();

                    i++) {

                Terminal terminal =

                        aluResult.findTerminal(

                                port.getName(),

                                i

                        ).orElseThrow();

                require(

                        terminal.bit().equals(

                                port.getBit(i)
                        ),

                        "Electrical bit reference changed"
                );

                require(

                        terminal.verilogIndex()

                                == port.getVerilogIndex(i),

                        "Original Verilog index changed"
                );

                if (terminal.isSignal()) {

                    require(

                            alu.findSignalNet(

                                    terminal.bit()

                                            .getSignalId()

                            ).isPresent(),

                            "Terminal signal missing from netlist"
                    );
                }
            }
        }

        System.out.println(

                "Electrical bit references: PRESERVED"
        );

        printPassed(10);

        // =====================================
        // TEST 11: BUS INDEX PRESERVATION
        // =====================================

        printSection(

                "TEST 11: BUS INDEX PRESERVATION"
        );

        YosysDesign busDesign =

                createBusTestDesign();

        TerminalPlacementResult busResult =

                place(busDesign, reference);

        verifySuccessfulPlacement(

                busDesign,

                busResult
        );

        List<Terminal> descending =

                busResult.getTerminalsByPort("data_in");

        List<Terminal> ascending =

                busResult.getTerminalsByPort("data_out");

        require(

                descending.stream()

                        .map(Terminal::verilogIndex)

                        .toList()

                        .equals(List.of(4, 5, 6, 7)),

                "Descending range indices changed"
        );

        require(

                ascending.stream()

                        .map(Terminal::verilogIndex)

                        .toList()

                        .equals(List.of(7, 6, 5, 4)),

                "Ascending range indices changed"
        );

        busResult.displayAllTerminals();

        printPassed(11);

        // =====================================
        // TEST 12: CONSTANT TERMINAL CONNECTION
        // =====================================

        printSection(

                "TEST 12: CONSTANT TERMINAL CONNECTION"
        );

        YosysDesign constantDesign =

                new YosysDesign("constant_output_test");

        constantDesign.addPort(

                new YosysPort(

                        "constant_out",

                        "output",

                        List.of(BitRef.constant("1"))
                )
        );

        constantDesign.buildConnectivity();

        TerminalPlacementResult constantResult =

                place(constantDesign, reference);

        verifySuccessfulPlacement(

                constantDesign,

                constantResult
        );

        require(

                constantResult.getConstantTerminalCount()

                        == 1,

                "Constant terminal was not preserved"
        );

        require(

                constantResult.getSignalTerminalCount()

                        == 0,

                "Constant incorrectly treated as signal"
        );

        constantResult.displayAllTerminals();

        printPassed(12);

        // =====================================
        // TEST 13: BIDIRECTIONAL TERMINALS
        // =====================================

        printSection(

                "TEST 13: BIDIRECTIONAL TERMINALS"
        );

        YosysDesign inoutDesign =

                new YosysDesign("inout_test");

        inoutDesign.addPort(

                new YosysPort(

                        "io",

                        "inout",

                        List.of(

                                BitRef.signal(200),

                                BitRef.signal(201)
                        )
                )
        );

        inoutDesign.buildConnectivity();

        TerminalPlacementResult inoutResult =

                place(inoutDesign, reference);

        verifySuccessfulPlacement(

                inoutDesign,

                inoutResult
        );

        require(

                inoutResult.getInoutTerminalCount() == 2,

                "Incorrect bidirectional count"
        );

        require(

                inoutResult.getTerminalsBySide(Side.TOP)

                        .size() == 2,

                "Bidirectional terminals not placed on top"
        );

        inoutResult.displayAllTerminals();

        printPassed(13);

        // =====================================
        // TEST 14: INSUFFICIENT SIDE CAPACITY
        // =====================================

        printSection(

                "TEST 14: INSUFFICIENT SIDE CAPACITY"
        );

        FloorplanConfig smallConfig =

                reference.withDieDimensions(20, 20);

        TerminalPlacementResult failedResult =

                place(alu, smallConfig);

        require(

                failedResult.getStatus()

                        == PlacementStatus.INSUFFICIENT_CAPACITY,

                "Insufficient capacity was not detected"
        );

        require(

                failedResult.getPlacedTerminalCount() == 0,

                "Partial placement should not occur"
        );

        require(

                failedResult.getSideStatistics(Side.LEFT)

                        .getCapacityDeficit() == 2,

                "Incorrect input capacity deficit"
        );

        System.out.println(

                "Detected errors: "

                        + failedResult.getErrors()
        );

        printPassed(14);

        // =====================================
        // TEST 15: STRATEGY COMPARISON
        // =====================================

        printSection(

                "TEST 15: STRATEGY COMPARISON"
        );

        TerminalPlacementResult sequential =

                place(

                        alu,

                        aluResult.getConfig(),

                        PlacementStrategy.SEQUENTIAL
                );

        verifySuccessfulPlacement(alu, sequential);

        require(

                sequential.getSideStatistics(Side.LEFT)

                        .minimumObservedSpacing() == 2,

                "Incorrect sequential spacing"
        );

        require(

                sequential.getPlacedTerminalCount()

                        == aluResult.getPlacedTerminalCount(),

                "Strategy changed terminal count"
        );

        require(

                !sequential.getTerminals().equals(

                        aluResult.getTerminals()
                ),

                "Strategies unexpectedly identical"
        );

        System.out.println(

                "Sequential input spacing: "

                        + sequential

                        .getSideStatistics(Side.LEFT)

                        .minimumObservedSpacing()
        );

        System.out.println(

                "Distributed input spacing: "

                        + aluResult

                        .getSideStatistics(Side.LEFT)

                        .minimumObservedSpacing()
        );

        printPassed(15);

        // =====================================
        // TEST 16: INVALID TERMINAL DETECTION
        // =====================================

        printSection(

                "TEST 16: INVALID TERMINAL DETECTION"
        );

        ArrayList<Terminal> damaged =

                new ArrayList<>(aluResult.getTerminals());

        Terminal original = damaged.get(0);

        Terminal cornerTerminal = new Terminal(

                original.portName(),

                original.portWidth(),

                original.bitPosition(),

                original.verilogIndex(),

                original.direction(),

                original.bit(),

                original.side(),

                original.slotIndex(),

                0,

                0
        );

        damaged.set(0, cornerTerminal);

        List<String> detectedErrors =

                validateTerminals(

                        alu,

                        aluResult.getConfig(),

                        damaged
                );

        require(

                detectedErrors.stream()

                        .anyMatch(e -> e.contains("corner")),

                "Corner violation was not detected"
        );

        ArrayList<Terminal> duplicate =

                new ArrayList<>(aluResult.getTerminals());

        duplicate.add(duplicate.get(0));

        require(

                validateTerminals(

                        alu,

                        aluResult.getConfig(),

                        duplicate

                ).stream().anyMatch(

                        e -> e.contains(

                                "Duplicate physical coordinate"
                        )
                ),

                "Duplicate coordinate was not detected"
        );

        ArrayList<Terminal> missing =

                new ArrayList<>(aluResult.getTerminals());

        missing.remove(0);

        require(

                validateTerminals(

                        alu,

                        aluResult.getConfig(),

                        missing

                ).stream().anyMatch(

                        e -> e.contains(

                                "Missing physical terminal"
                        )
                ),

                "Missing terminal was not detected"
        );

        System.out.println(

                "Corner violation: DETECTED"
        );

        System.out.println(

                "Duplicate coordinate: DETECTED"
        );

        System.out.println(

                "Missing terminal: DETECTED"
        );

        printPassed(16);

        // =====================================
        // TEST 17: DETERMINISM AND IMMUTABILITY
        // =====================================

        printSection(

                "TEST 17: DETERMINISM AND IMMUTABILITY"
        );

        TerminalPlacementResult repeated =

                place(alu, aluResult.getConfig());

        require(

                repeated.getTerminals().equals(

                        aluResult.getTerminals()
                ),

                "Repeated placement changed coordinates"
        );

        boolean immutable = false;

        try {

            aluResult.getTerminals().clear();

        } catch (UnsupportedOperationException exception) {

            immutable = true;
        }

        require(

                immutable,

                "Terminal collection is mutable"
        );

        System.out.println(

                "Deterministic placement: VERIFIED"
        );

        System.out.println(

                "Immutable terminal collection: VERIFIED"
        );

        printPassed(17);

        // =====================================
        // TEST 18: ALL FIVE REAL DESIGNS
        // =====================================

        printSection(

                "TEST 18: ALL FIVE REAL HARDWARE DESIGNS"
        );

        String[] modules = {

                "simple_and",

                "half_adder",

                "full_adder",

                "ripple_carry_adder",

                "alu_4bit"
        };

        int combinedTerminals = 0;

        int combinedInputs = 0;

        int combinedOutputs = 0;

        int combinedInouts = 0;

        double combinedPlacementTime = 0.0;

        for (String module : modules) {

            YosysDesign design = loadDesign(module);

            DynamicFloorplanner.OptimizationResult plan =

                    DynamicFloorplanner.optimize(design);

            TerminalPlacementResult result =

                    place(design, plan);

            verifySuccessfulPlacement(design, result);

            combinedTerminals +=

                    result.getPlacedTerminalCount();

            combinedInputs +=

                    result.getInputTerminalCount();

            combinedOutputs +=

                    result.getOutputTerminalCount();

            combinedInouts +=

                    result.getInoutTerminalCount();

            combinedPlacementTime +=

                    result.getElapsedMilliseconds();

            System.out.printf(

                    Locale.US,

                    "%s | Die=%dx%d | Inputs=%d | "
                            + "Outputs=%d | Inouts=%d | "
                            + "Terminals=%d | Time=%.3f ms%n",

                    module,

                    result.getConfig().getDieWidth(),

                    result.getConfig().getDieHeight(),

                    result.getInputTerminalCount(),

                    result.getOutputTerminalCount(),

                    result.getInoutTerminalCount(),

                    result.getPlacedTerminalCount(),

                    result.getElapsedMilliseconds()
            );
        }

        require(

                combinedTerminals

                        == combinedInputs

                        + combinedOutputs

                        + combinedInouts,

                "Combined terminal count mismatch"
        );

        System.out.println(

                "Real designs placed: " + modules.length
        );

        System.out.println(

                "Combined input terminals: "

                        + combinedInputs
        );

        System.out.println(

                "Combined output terminals: "

                        + combinedOutputs
        );

        System.out.println(

                "Combined bidirectional terminals: "

                        + combinedInouts
        );

        System.out.println(

                "Combined physical terminals: "

                        + combinedTerminals
        );

        System.out.printf(

                Locale.US,

                "Combined terminal placement time: %.3f ms%n",

                combinedPlacementTime
        );

        printPassed(18);

        // =====================================
        // TEST 19: INVALID DESIGN DETECTION
        // =====================================

        printSection(

                "TEST 19: INVALID DESIGN DETECTION"
        );

        YosysDesign unbuiltDesign =

                new YosysDesign("unbuilt_design");

        unbuiltDesign.addPort(

                new YosysPort(

                        "input_a",

                        "input",

                        List.of(BitRef.signal(300))
                )
        );

        TerminalPlacementResult invalid =

                place(unbuiltDesign, reference);

        require(

                invalid.getStatus()

                        == PlacementStatus.INVALID_DESIGN,

                "Unbuilt logical design was accepted"
        );

        require(

                invalid.getPlacedTerminalCount() == 0,

                "Invalid design received terminals"
        );

        printPassed(19);

        // =====================================
        // TEST 20: EXISTING DESIGN INTEGRITY
        // =====================================

        printSection(

                "TEST 20: EXISTING DESIGN INTEGRITY"
        );

        require(

                alu.getCellCount() == 119,

                "Original ALU cell count changed"
        );

        require(

                alu.getConnectedSignalCount() == 130,

                "Original ALU connectivity changed"
        );

        require(

                alu.getTotalEndpointCount() == 375,

                "Original ALU endpoint count changed"
        );

        require(

                reference.getDieWidth() == 60

                && reference.getDieHeight() == 50,

                "Reference configuration changed"
        );

        require(

                !aluPlan.getSelectedResult()

                        .orElseThrow()

                        .isPlacementPerformed(),

                "Internal gate placement has not occurred"
        );

        require(

                !aluPlan.getSelectedResult()

                        .orElseThrow()

                        .isRoutingPerformed(),

                "Routing has not occurred"
        );

        System.out.println(

                "Original logical design: PRESERVED"
        );

        System.out.println(

                "Original floorplan configuration: PRESERVED"
        );

        printPassed(20);

        // =====================================
        // FINAL VERIFICATION REPORT
        // =====================================

        printSection("FINAL VERIFICATION REPORT");

        System.out.println(

                "Direction and side assignment: PASSED"
        );

        System.out.println(

                "Slot generation: PASSED"
        );

        System.out.println(

                "Physical coordinate generation: PASSED"
        );

        System.out.println(

                "Simple AND placement: PASSED"
        );

        System.out.println(

                "Optimized ALU placement: PASSED"
        );

        System.out.println(

                "Boundary capacity: PASSED"
        );

        System.out.println(

                "Unique coordinates: PASSED"
        );

        System.out.println(

                "Corner and boundary safety: PASSED"
        );

        System.out.println(

                "Terminal spacing: PASSED"
        );

        System.out.println(

                "Electrical connectivity: PASSED"
        );

        System.out.println(

                "Bus index preservation: PASSED"
        );

        System.out.println(

                "Constant connections: PASSED"
        );

        System.out.println(

                "Bidirectional terminals: PASSED"
        );

        System.out.println(

                "Insufficient capacity detection: PASSED"
        );

        System.out.println(

                "Placement strategy comparison: PASSED"
        );

        System.out.println(

                "Invalid terminal detection: PASSED"
        );

        System.out.println(

                "Determinism and immutability: PASSED"
        );

        System.out.println(

                "All five real hardware designs: PASSED"
        );

        System.out.println(

                "Invalid design detection: PASSED"
        );

        System.out.println(

                "Existing design integrity: PASSED"
        );

        printSection(

                "ALL 20 EXTERNAL PORT PLACER TESTS PASSED!"
        );

        System.out.println(

                "ALL 5 REAL HARDWARE DESIGNS PLACED!"
        );

        System.out.println(

                "ALU EXTERNAL TERMINALS: 18"
        );

        System.out.println(

                "ALU INPUT TERMINALS: 11"
        );

        System.out.println(

                "ALU OUTPUT TERMINALS: 7"
        );

        System.out.println(

                "ALU UNIQUE TERMINAL COORDINATES: 18"
        );

        System.out.println(

                "COMBINED PHYSICAL TERMINALS: "

                        + combinedTerminals
        );

        System.out.println(

                "EXTERNAL TERMINAL PLACEMENT ENGINE READY"
        );

        System.out.println(

                "INTERNAL GATE PLACEMENT: NOT PERFORMED"
        );

        System.out.println(

                "ROUTING: NOT PERFORMED"
        );

        System.out.println(

                "DAY 13 - STEP 4 COMPLETE"
        );

        System.out.println(

                "========================================"
        );
    }
}