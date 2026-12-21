package com.siliconroute.realrouting;

import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.OptionalInt;
import java.util.Set;

import com.siliconroute.eda.YosysCell.BitRef;
import com.siliconroute.floorplan.FloorplanConfig;

public final class RoutingPin {

    // =========================================
    // PIN TYPES
    // =========================================

    public enum PinType {

        GATE_INPUT,

        GATE_OUTPUT,

        GATE_INOUT,

        EXTERNAL_INPUT,

        EXTERNAL_OUTPUT,

        EXTERNAL_INOUT
    }

    public enum ElectricalRole {

        DRIVER,

        SINK,

        BIDIRECTIONAL
    }

    // =========================================
    // ROUTING GRID POINT
    // =========================================

    public record GridPoint(
            int x,
            int y,
            int layer
    ) {

        public GridPoint {

            if (x < 0 || y < 0 || layer < 0) {

                throw new IllegalArgumentException(
                        "Grid coordinates cannot be negative"
                );
            }
        }

        public long manhattanDistance(GridPoint other) {

            Objects.requireNonNull(other, "Other point");

            return Math.abs((long) x - other.x())
                    + Math.abs((long) y - other.y());
        }

        public long layerDistance(GridPoint other) {

            Objects.requireNonNull(other, "Other point");

            return Math.abs((long) layer - other.layer());
        }

        public long spatialDistance(GridPoint other) {

            return manhattanDistance(other)
                    + layerDistance(other);
        }

        public boolean isValid(RoutingConfig config) {

            Objects.requireNonNull(config, "Routing config");

            return config.isValidNode(x, y, layer);
        }

        public boolean isAdjacentTo(
                GridPoint other,
                RoutingConfig config
        ) {

            Objects.requireNonNull(other, "Other point");
            Objects.requireNonNull(config, "Routing config");

            return config.canMove(
                    x,
                    y,
                    layer,
                    other.x(),
                    other.y(),
                    other.layer()
            );
        }

        @Override
        public String toString() {

            return "(" + x + ", " + y
                    + ", M" + (layer + 1L) + ")";
        }
    }

    // =========================================
    // UNIQUE LOGICAL PIN IDENTITY
    // =========================================

    public record PinKey(
            boolean external,
            String ownerName,
            String pinName,
            int bitPosition
    ) {

        public PinKey {

            requireText(ownerName, "Owner name");
            requireText(pinName, "Pin name");

            if (bitPosition < 0) {

                throw new IllegalArgumentException(
                        "Bit position cannot be negative"
                );
            }
        }
    }

    // =========================================
    // IMMUTABLE PIN FIELDS
    // =========================================

    private final String ownerName;

    private final String pinName;

    private final int bitPosition;

    private final int verilogIndex;

    private final PinType type;

    private final BitRef bit;

    private final GridPoint location;

    private final PinKey key;

    // =========================================
    // CONSTRUCTOR
    // =========================================

    public RoutingPin(
            String ownerName,
            String pinName,
            int bitPosition,
            int verilogIndex,
            PinType type,
            BitRef bit,
            int x,
            int y,
            int layer
    ) {

        requireText(ownerName, "Owner name");
        requireText(pinName, "Pin name");

        if (bitPosition < 0) {

            throw new IllegalArgumentException(
                    "Bit position cannot be negative"
            );
        }

        this.ownerName = ownerName;

        this.pinName = pinName;

        this.bitPosition = bitPosition;

        this.verilogIndex = verilogIndex;

        this.type = Objects.requireNonNull(
                type,
                "Pin type"
        );

        this.bit = Objects.requireNonNull(
                bit,
                "Electrical bit"
        );

        this.location = new GridPoint(
                x,
                y,
                layer
        );

        this.key = new PinKey(
                isExternal(),
                ownerName,
                pinName,
                bitPosition
        );
    }

    private static void requireText(
            String value,
            String label
    ) {

        if (value == null || value.isBlank()) {

            throw new IllegalArgumentException(
                    label + " cannot be empty"
            );
        }
    }

    // =========================================
    // GATE PIN FACTORY
    // =========================================

    public static RoutingPin createGatePin(
            String instanceName,
            String pinName,
            int bitPosition,
            String direction,
            BitRef bit,
            int x,
            int y,
            int layer
    ) {

        Objects.requireNonNull(direction, "Direction");

        PinType type = switch (direction) {

            case "input" -> PinType.GATE_INPUT;

            case "output" -> PinType.GATE_OUTPUT;

            case "inout" -> PinType.GATE_INOUT;

            default -> throw new IllegalArgumentException(
                    "Unsupported gate direction: " + direction
            );
        };

        return new RoutingPin(
                instanceName,
                pinName,
                bitPosition,
                bitPosition,
                type,
                bit,
                x,
                y,
                layer
        );
    }

    // =========================================
    // EXTERNAL PIN FACTORY
    // =========================================

    public static RoutingPin createExternalPin(
            String portName,
            int bitPosition,
            int verilogIndex,
            String direction,
            BitRef bit,
            int x,
            int y,
            int layer
    ) {

        Objects.requireNonNull(direction, "Direction");

        PinType type = switch (direction) {

            case "input" -> PinType.EXTERNAL_INPUT;

            case "output" -> PinType.EXTERNAL_OUTPUT;

            case "inout" -> PinType.EXTERNAL_INOUT;

            default -> throw new IllegalArgumentException(
                    "Unsupported port direction: " + direction
            );
        };

        return new RoutingPin(
                portName,
                portName,
                bitPosition,
                verilogIndex,
                type,
                bit,
                x,
                y,
                layer
        );
    }

    // =========================================
    // BASIC GETTERS
    // =========================================

    public String getOwnerName() {

        return ownerName;
    }

    public String getPinName() {

        return pinName;
    }

    public int getBitPosition() {

        return bitPosition;
    }

    public int getVerilogIndex() {

        return verilogIndex;
    }

    public PinType getType() {

        return type;
    }

    public BitRef getBit() {

        return bit;
    }

    public GridPoint getLocation() {

        return location;
    }

    public PinKey getKey() {

        return key;
    }

    public int getX() {

        return location.x();
    }

    public int getY() {

        return location.y();
    }

    public int getLayer() {

        return location.layer();
    }

    public String getLayerName() {

        return "M" + (getLayer() + 1L);
    }

    // =========================================
    // PIN CLASSIFICATION
    // =========================================

    public boolean isExternal() {

        return switch (type) {

            case EXTERNAL_INPUT,
                 EXTERNAL_OUTPUT,
                 EXTERNAL_INOUT -> true;

            default -> false;
        };
    }

    public boolean isGatePin() {

        return !isExternal();
    }

    public ElectricalRole getElectricalRole() {

        return switch (type) {

            case GATE_OUTPUT,
                 EXTERNAL_INPUT -> ElectricalRole.DRIVER;

            case GATE_INPUT,
                 EXTERNAL_OUTPUT -> ElectricalRole.SINK;

            case GATE_INOUT,
                 EXTERNAL_INOUT -> ElectricalRole.BIDIRECTIONAL;
        };
    }

    public boolean isDriver() {

        return getElectricalRole()
                == ElectricalRole.DRIVER;
    }

    public boolean isSink() {

        return getElectricalRole()
                == ElectricalRole.SINK;
    }

    public boolean isBidirectional() {

        return getElectricalRole()
                == ElectricalRole.BIDIRECTIONAL;
    }

    public boolean isPotentialDriver() {

        return isDriver() || isBidirectional();
    }

    public boolean isPotentialSink() {

        return isSink() || isBidirectional();
    }

    // =========================================
    // ELECTRICAL CONNECTION
    // =========================================

    public boolean isSignal() {

        return bit.isSignal();
    }

    public boolean isConstant() {

        return bit.isConstant();
    }

    public OptionalInt getSignalId() {

        if (isSignal()) {

            return OptionalInt.of(
                    bit.getSignalId()
            );
        }

        return OptionalInt.empty();
    }

    public String getElectricalName() {

        if (isSignal()) {

            return "SIGNAL(" + bit.getSignalId() + ")";
        }

        return "CONSTANT(" + bit.getConstant() + ")";
    }

    public boolean hasSameElectricalBit(
            RoutingPin other
    ) {

        Objects.requireNonNull(other, "Other pin");

        return bit.equals(other.bit);
    }

    // =========================================
    // PIN NAMING
    // =========================================

    public String getDisplayName() {

        if (isExternal()) {

            return ownerName
                    + "[" + verilogIndex + "]";
        }

        return ownerName
                + "." + pinName
                + "[" + bitPosition + "]";
    }

    public boolean hasSameIdentity(
            RoutingPin other
    ) {

        Objects.requireNonNull(other, "Other pin");

        return key.equals(other.key);
    }

    // =========================================
    // PHYSICAL LOCATION VALIDATION
    // =========================================

    public boolean isInsideGrid(
            RoutingConfig config
    ) {

        return location.isValid(config);
    }

    public boolean isOnDieBoundary(
            RoutingConfig config
    ) {

        if (!isInsideGrid(config)) {

            return false;
        }

        return getX() == 0
                || getY() == 0
                || getX() == config.getGridWidth() - 1
                || getY() == config.getGridHeight() - 1;
    }

    public boolean isOnDieCorner(
            RoutingConfig config
    ) {

        if (!isInsideGrid(config)) {

            return false;
        }

        boolean horizontalBoundary =
                getX() == 0
                || getX() == config.getGridWidth() - 1;

        boolean verticalBoundary =
                getY() == 0
                || getY() == config.getGridHeight() - 1;

        return horizontalBoundary
                && verticalBoundary;
    }

    public boolean isInsideCore(
            RoutingConfig config
    ) {

        if (!isInsideGrid(config)) {

            return false;
        }

        return config.getFloorplan().isInsideCore(
                getX(),
                getY(),
                1,
                1
        );
    }

    public boolean hasValidExternalLocation(
            RoutingConfig config
    ) {

        if (!isExternal()
                || !isOnDieBoundary(config)
                || isOnDieCorner(config)) {

            return false;
        }

        return switch (type) {

            case EXTERNAL_INPUT -> getX() == 0;

            case EXTERNAL_OUTPUT ->
                getX() == config.getGridWidth() - 1;

            case EXTERNAL_INOUT -> getY() == 0;

            default -> false;
        };
    }

    public boolean isValidPhysicalLocation(
            RoutingConfig config
    ) {

        if (!isInsideGrid(config)) {

            return false;
        }

        if (isExternal()) {

            return hasValidExternalLocation(config);
        }

        return isInsideCore(config);
    }

    // =========================================
    // DISTANCE CALCULATIONS
    // =========================================

    public long calculateManhattanDistance(
            RoutingPin other
    ) {

        Objects.requireNonNull(other, "Other pin");

        return location.manhattanDistance(
                other.location
        );
    }

    public long calculateLayerDistance(
            RoutingPin other
    ) {

        Objects.requireNonNull(other, "Other pin");

        return location.layerDistance(
                other.location
        );
    }

    public long estimateMinimumRoutingCost(
            RoutingPin other,
            RoutingConfig config
    ) {

        Objects.requireNonNull(other, "Other pin");
        Objects.requireNonNull(config, "Routing config");

        return config.estimateMinimumCost(
                getX(),
                getY(),
                getLayer(),
                other.getX(),
                other.getY(),
                other.getLayer()
        );
    }

    public boolean sharesGridPoint(
            RoutingPin other
    ) {

        Objects.requireNonNull(other, "Other pin");

        return location.equals(other.location);
    }

    public boolean sharesPlanarLocation(
            RoutingPin other
    ) {

        Objects.requireNonNull(other, "Other pin");

        return getX() == other.getX()
                && getY() == other.getY();
    }

    // =========================================
    // IMMUTABLE LOCATION MODIFIER
    // =========================================

    public RoutingPin withLocation(
            int newX,
            int newY,
            int newLayer
    ) {

        return new RoutingPin(
                ownerName,
                pinName,
                bitPosition,
                verilogIndex,
                type,
                bit,
                newX,
                newY,
                newLayer
        );
    }

    // =========================================
    // EQUALITY AND HASHING
    // =========================================

    @Override
    public boolean equals(Object object) {

        if (this == object) {

            return true;
        }

        if (!(object instanceof RoutingPin other)) {

            return false;
        }

        return key.equals(other.key)
                && verilogIndex == other.verilogIndex
                && type == other.type
                && bit.equals(other.bit)
                && location.equals(other.location);
    }

    @Override
    public int hashCode() {

        return Objects.hash(
                key,
                verilogIndex,
                type,
                bit,
                location
        );
    }

    @Override
    public String toString() {

        return getDisplayName()
                + " | " + type
                + " | " + getElectricalRole()
                + " | " + getElectricalName()
                + " | " + location;
    }

    public void displayDetails() {

        System.out.println(toString());
    }

    // =========================================
    // SELF-TEST UTILITIES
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
                "Invalid pin was accepted"
        );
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

    // =========================================
    // MAIN SELF-TEST PROGRAM
    // =========================================

    public static void main(String[] args) {

        passedTests = 0;

        failedTests = 0;

        System.out.println(
                "=========================================="
        );

        System.out.println(
                "SILICONROUTE V13 - PHYSICAL ROUTING PINS"
        );

        System.out.println(
                "Development: Day 14 - Step 2"
        );

        System.out.println(
                "=========================================="
        );

        FloorplanConfig floorplan =
                FloorplanConfig.createDefault()
                        .withDieDimensions(64, 45);

        RoutingConfig config =
                RoutingConfig.createDefault(floorplan);

        BitRef signal10 = BitRef.signal(10);

        BitRef signal20 = BitRef.signal(20);

        BitRef constantZero = BitRef.constant("0");

        BitRef constantOne = BitRef.constant("1");

        // Example external input

        RoutingPin input = createExternalPin(
                "a",
                0,
                0,
                "input",
                signal10,
                0,
                10,
                0
        );

        // Example gate input

        RoutingPin gateInput = createGatePin(
                "gate_001",
                "A",
                0,
                "input",
                signal10,
                10,
                10,
                0
        );

        // Example gate output

        RoutingPin gateOutput = createGatePin(
                "gate_001",
                "Y",
                0,
                "output",
                signal20,
                12,
                10,
                0
        );

        // Example external output

        RoutingPin output = createExternalPin(
                "result",
                0,
                0,
                "output",
                signal20,
                63,
                20,
                1
        );

        // Example constant connection

        RoutingPin constantPin = createGatePin(
                "gate_002",
                "B",
                0,
                "input",
                constantZero,
                20,
                15,
                0
        );

        // Example bidirectional terminal

        RoutingPin inout = createExternalPin(
                "data",
                0,
                7,
                "inout",
                BitRef.signal(30),
                20,
                0,
                0
        );

        List<RoutingPin> pins = List.of(
                input,
                gateInput,
                gateOutput,
                output,
                constantPin,
                inout
        );

        System.out.println();

        System.out.println(
                "SAMPLE PHYSICAL PINS"
        );

        System.out.println(
                "------------------------------------------"
        );

        for (RoutingPin pin : pins) {

            pin.displayDetails();
        }

        System.out.println();

        System.out.println(
                "RUNNING ROUTING PIN TESTS"
        );

        System.out.println(
                "------------------------------------------"
        );

        // TEST 1

        runTest("Gate input pin creation", () -> {

            require(
                    gateInput.getType() == PinType.GATE_INPUT,
                    "Gate input type mismatch"
            );

            require(
                    gateInput.isGatePin(),
                    "Gate pin classification failed"
            );

            require(
                    gateInput.getOwnerName().equals("gate_001"),
                    "Gate instance mismatch"
            );

            require(
                    gateInput.getPinName().equals("A"),
                    "Gate pin name mismatch"
            );
        });

        // TEST 2

        runTest("Gate output pin creation", () -> {

            require(
                    gateOutput.getType() == PinType.GATE_OUTPUT,
                    "Gate output type mismatch"
            );

            require(
                    gateOutput.isDriver(),
                    "Gate output must be a driver"
            );
        });

        // TEST 3

        runTest("External input terminal creation", () -> {

            require(
                    input.isExternal(),
                    "External input classification failed"
            );

            require(
                    input.getType() == PinType.EXTERNAL_INPUT,
                    "External input type mismatch"
            );

            require(
                    input.isDriver(),
                    "External input must drive the design"
            );
        });

        // TEST 4

        runTest("External output terminal creation", () -> {

            require(
                    output.getType() == PinType.EXTERNAL_OUTPUT,
                    "External output type mismatch"
            );

            require(
                    output.isSink(),
                    "External output must be a sink"
            );
        });

        // TEST 5

        runTest("Bidirectional pin classification", () -> {

            require(
                    inout.isBidirectional(),
                    "Inout classification failed"
            );

            require(
                    inout.isPotentialDriver(),
                    "Inout driver capability missing"
            );

            require(
                    inout.isPotentialSink(),
                    "Inout sink capability missing"
            );

            RoutingPin gateInout = createGatePin(
                    "gate_003",
                    "IO",
                    0,
                    "inout",
                    BitRef.signal(31),
                    25,
                    20,
                    0
            );

            require(
                    gateInout.isBidirectional(),
                    "Gate inout classification failed"
            );
        });

        // TEST 6

        runTest("Electrical signal identification", () -> {

            require(
                    input.isSignal(),
                    "Signal not recognized"
            );

            require(
                    input.getSignalId().orElseThrow() == 10,
                    "Signal ID mismatch"
            );

            require(
                    gateOutput.getSignalId().orElseThrow() == 20,
                    "Output signal ID mismatch"
            );
        });

        // TEST 7

        runTest("Constant connection identification", () -> {

            require(
                    constantPin.isConstant(),
                    "Constant not recognized"
            );

            require(
                    constantPin.getSignalId().isEmpty(),
                    "Constant incorrectly has signal ID"
            );

            require(
                    constantPin.getElectricalName()
                            .equals("CONSTANT(0)"),
                    "Constant value mismatch"
            );

            RoutingPin onePin = createGatePin(
                    "gate_004",
                    "A",
                    0,
                    "input",
                    constantOne,
                    25,
                    20,
                    0
            );

            require(
                    onePin.getElectricalName()
                            .equals("CONSTANT(1)"),
                    "Constant one mismatch"
            );
        });

        // TEST 8

        runTest("Unknown and high-impedance constants", () -> {

            RoutingPin unknown = createGatePin(
                    "gate_x",
                    "A",
                    0,
                    "input",
                    BitRef.constant("x"),
                    10,
                    10,
                    0
            );

            RoutingPin highImpedance = createGatePin(
                    "gate_z",
                    "A",
                    0,
                    "input",
                    BitRef.constant("z"),
                    12,
                    10,
                    0
            );

            require(
                    unknown.isConstant(),
                    "Unknown constant not recognized"
            );

            require(
                    highImpedance.isConstant(),
                    "High impedance not recognized"
            );

            require(
                    !unknown.hasSameElectricalBit(highImpedance),
                    "Different constants treated as identical"
            );
        });

        // TEST 9

        runTest("Electrical connectivity matching", () -> {

            require(
                    input.hasSameElectricalBit(gateInput),
                    "Matching input signal not recognized"
            );

            require(
                    gateOutput.hasSameElectricalBit(output),
                    "Matching output signal not recognized"
            );

            require(
                    !gateInput.hasSameElectricalBit(gateOutput),
                    "Different signals treated as identical"
            );
        });

        // TEST 10

        runTest("Unique logical pin identity", () -> {

            require(
                    !gateInput.hasSameIdentity(gateOutput),
                    "Different gate pins have same identity"
            );

            RoutingPin moved = gateInput.withLocation(
                    11,
                    10,
                    1
            );

            require(
                    gateInput.hasSameIdentity(moved),
                    "Moving a pin changed its identity"
            );
        });

        // TEST 11

        runTest("Verilog bus index preservation", () -> {

            require(
                    inout.getBitPosition() == 0,
                    "Bit position mismatch"
            );

            require(
                    inout.getVerilogIndex() == 7,
                    "Verilog index mismatch"
            );

            require(
                    inout.getDisplayName().equals("data[7]"),
                    "Bus display name mismatch"
            );

            RoutingPin negativeIndex = createExternalPin(
                    "bus",
                    0,
                    -2,
                    "input",
                    BitRef.signal(40),
                    0,
                    12,
                    0
            );

            require(
                    negativeIndex.getVerilogIndex() == -2,
                    "Negative Verilog index not preserved"
            );
        });

        // TEST 12

        runTest("Physical grid coordinate validation", () -> {

            for (RoutingPin pin : pins) {

                require(
                        pin.isInsideGrid(config),
                        "Valid pin rejected"
                );
            }

            require(
                    !input.withLocation(64, 10, 0)
                            .isInsideGrid(config),
                    "Invalid X accepted"
            );

            require(
                    !input.withLocation(0, 45, 0)
                            .isInsideGrid(config),
                    "Invalid Y accepted"
            );

            require(
                    !input.withLocation(0, 10, 2)
                            .isInsideGrid(config),
                    "Invalid layer accepted"
            );
        });

        // TEST 13

        runTest("External terminal boundary validation", () -> {

            require(
                    input.hasValidExternalLocation(config),
                    "Valid input boundary rejected"
            );

            require(
                    output.hasValidExternalLocation(config),
                    "Valid output boundary rejected"
            );

            require(
                    inout.hasValidExternalLocation(config),
                    "Valid inout boundary rejected"
            );

            require(
                    !input.withLocation(63, 10, 0)
                            .hasValidExternalLocation(config),
                    "Input accepted on wrong edge"
            );

            require(
                    !output.withLocation(0, 20, 0)
                            .hasValidExternalLocation(config),
                    "Output accepted on wrong edge"
            );
        });

        // TEST 14

        runTest("Reserved die corner rejection", () -> {

            RoutingPin corner = input.withLocation(
                    0,
                    0,
                    0
            );

            require(
                    corner.isOnDieCorner(config),
                    "Die corner not recognized"
            );

            require(
                    !corner.hasValidExternalLocation(config),
                    "Reserved corner incorrectly accepted"
            );
        });

        // TEST 15

        runTest("Gate pin core validation", () -> {

            require(
                    gateInput.isInsideCore(config),
                    "Valid gate pin rejected"
            );

            require(
                    gateOutput.isValidPhysicalLocation(config),
                    "Valid physical gate pin rejected"
            );

            require(
                    !gateInput.withLocation(0, 10, 0)
                            .isValidPhysicalLocation(config),
                    "Gate pin outside core accepted"
            );
        });

        // TEST 16

        runTest("Manhattan distance calculation", () -> {

            require(
                    input.calculateManhattanDistance(gateInput)
                            == 10,
                    "Input distance mismatch"
            );

            require(
                    gateOutput.calculateManhattanDistance(output)
                            == 61,
                    "Output distance mismatch"
            );

            require(
                    input.calculateManhattanDistance(input) == 0,
                    "Identical pin distance must be zero"
            );
        });

        // TEST 17

        runTest("Layer distance and routing cost", () -> {

            require(
                    gateOutput.calculateLayerDistance(output) == 1,
                    "Layer distance mismatch"
            );

            require(
                    gateOutput.estimateMinimumRoutingCost(
                            output,
                            config
                    ) == 69,
                    "Estimated routing cost mismatch"
            );

            require(
                    input.estimateMinimumRoutingCost(
                            gateInput,
                            config
                    ) == 10,
                    "Input routing cost mismatch"
            );
        });

        // TEST 18

        runTest("Grid point adjacency", () -> {

            GridPoint first = new GridPoint(
                    10, 10, 0
            );

            GridPoint horizontal = new GridPoint(
                    11, 10, 0
            );

            GridPoint via = new GridPoint(
                    10, 10, 1
            );

            GridPoint diagonal = new GridPoint(
                    11, 11, 0
            );

            require(
                    first.isAdjacentTo(horizontal, config),
                    "Horizontal adjacency rejected"
            );

            require(
                    first.isAdjacentTo(via, config),
                    "Via adjacency rejected"
            );

            require(
                    !first.isAdjacentTo(diagonal, config),
                    "Diagonal adjacency accepted"
            );

            require(
                    !first.isAdjacentTo(first, config),
                    "Stationary adjacency accepted"
            );
        });

        // TEST 19

        runTest("Physical pin collision identification", () -> {

            RoutingPin samePoint = gateOutput.withLocation(
                    gateInput.getX(),
                    gateInput.getY(),
                    gateInput.getLayer()
            );

            require(
                    gateInput.sharesGridPoint(samePoint),
                    "Shared grid point not detected"
            );

            RoutingPin otherLayer = samePoint.withLocation(
                    gateInput.getX(),
                    gateInput.getY(),
                    1
            );

            require(
                    gateInput.sharesPlanarLocation(otherLayer),
                    "Shared planar location not detected"
            );

            require(
                    !gateInput.sharesGridPoint(otherLayer),
                    "Different layers treated as same grid point"
            );
        });

        // TEST 20

        runTest("Immutable pin relocation", () -> {

            RoutingPin moved = gateInput.withLocation(
                    15,
                    20,
                    1
            );

            require(
                    gateInput.getX() == 10,
                    "Original X changed"
            );

            require(
                    gateInput.getY() == 10,
                    "Original Y changed"
            );

            require(
                    gateInput.getLayer() == 0,
                    "Original layer changed"
            );

            require(
                    moved.getX() == 15
                            && moved.getY() == 20
                            && moved.getLayer() == 1,
                    "New location mismatch"
            );

            require(
                    moved.hasSameElectricalBit(gateInput),
                    "Electrical connectivity changed"
            );
        });

        // TEST 21

        runTest("Pin equality and hash consistency", () -> {

            RoutingPin duplicate = createGatePin(
                    "gate_001",
                    "A",
                    0,
                    "input",
                    BitRef.signal(10),
                    10,
                    10,
                    0
            );

            require(
                    duplicate.equals(gateInput),
                    "Equivalent pins are not equal"
            );

            require(
                    duplicate.hashCode() == gateInput.hashCode(),
                    "Equal pins have different hash codes"
            );

            Set<RoutingPin> unique = new HashSet<>();

            unique.add(gateInput);

            unique.add(duplicate);

            require(
                    unique.size() == 1,
                    "Duplicate pin was not eliminated"
            );

            require(
                    !gateInput.equals(
                            gateInput.withLocation(11, 10, 0)
                    ),
                    "Different physical locations treated as equal"
            );
        });

        // TEST 22

        runTest("Invalid pin data rejection", () -> {

            expectInvalid(() -> createGatePin(
                    "",
                    "A",
                    0,
                    "input",
                    signal10,
                    10,
                    10,
                    0
            ));

            expectInvalid(() -> createGatePin(
                    "gate_001",
                    "A",
                    -1,
                    "input",
                    signal10,
                    10,
                    10,
                    0
            ));

            expectInvalid(() -> createGatePin(
                    "gate_001",
                    "A",
                    0,
                    "unknown",
                    signal10,
                    10,
                    10,
                    0
            ));

            expectInvalid(() ->
                    gateInput.withLocation(-1, 10, 0)
            );

            expectInvalid(() ->
                    gateInput.withLocation(10, -1, 0)
            );

            expectInvalid(() ->
                    gateInput.withLocation(10, 10, -1)
            );
        });

        // TEST 23

        runTest("External and gate identity separation", () -> {

            RoutingPin external = createExternalPin(
                    "shared",
                    0,
                    0,
                    "input",
                    signal10,
                    0,
                    10,
                    0
            );

            RoutingPin internal = createGatePin(
                    "shared",
                    "shared",
                    0,
                    "input",
                    signal10,
                    10,
                    10,
                    0
            );

            require(
                    !external.hasSameIdentity(internal),
                    "External and gate identities collided"
            );

            require(
                    external.hasSameElectricalBit(internal),
                    "Shared signal identity lost"
            );
        });

        // TEST 24

        runTest("All five floorplan grid compatibility", () -> {

            int[][] dimensions = {

                    {10, 11},

                    {12, 15},

                    {15, 18},

                    {24, 30},

                    {64, 45}
            };

            for (int[] size : dimensions) {

                RoutingConfig current =
                        RoutingConfig.createDefault(
                                FloorplanConfig.createDefault()
                                        .withDieDimensions(
                                                size[0],
                                                size[1]
                                        )
                        );

                RoutingPin left = createExternalPin(
                        "input",
                        0,
                        0,
                        "input",
                        signal10,
                        0,
                        2,
                        0
                );

                RoutingPin right = createExternalPin(
                        "output",
                        0,
                        0,
                        "output",
                        signal20,
                        size[0] - 1,
                        2,
                        0
                );

                RoutingPin gate = createGatePin(
                        "test_gate",
                        "A",
                        0,
                        "input",
                        signal10,
                        current.getFloorplan().getCoreX(),
                        current.getFloorplan().getCoreY(),
                        0
                );

                require(
                        left.isValidPhysicalLocation(current),
                        "Input incompatible with floorplan"
                );

                require(
                        right.isValidPhysicalLocation(current),
                        "Output incompatible with floorplan"
                );

                require(
                        gate.isValidPhysicalLocation(current),
                        "Gate pin incompatible with floorplan"
                );
            }
        });

        // =====================================
        // SAMPLE PIN STATISTICS
        // =====================================

        long gatePins = pins.stream()
                .filter(RoutingPin::isGatePin)
                .count();

        long externalPins = pins.stream()
                .filter(RoutingPin::isExternal)
                .count();

        long drivers = pins.stream()
                .filter(RoutingPin::isDriver)
                .count();

        long sinks = pins.stream()
                .filter(RoutingPin::isSink)
                .count();

        long bidirectional = pins.stream()
                .filter(RoutingPin::isBidirectional)
                .count();

        long signalPins = pins.stream()
                .filter(RoutingPin::isSignal)
                .count();

        long constantPins = pins.stream()
                .filter(RoutingPin::isConstant)
                .count();

        System.out.println();

        System.out.println(
                "=========================================="
        );

        System.out.println(
                "SAMPLE PHYSICAL PIN STATISTICS"
        );

        System.out.println(
                "=========================================="
        );

        System.out.println(
                "Total sample pins: " + pins.size()
        );

        System.out.println(
                "Gate pins: " + gatePins
        );

        System.out.println(
                "External terminals: " + externalPins
        );

        System.out.println(
                "Drivers: " + drivers
        );

        System.out.println(
                "Sinks: " + sinks
        );

        System.out.println(
                "Bidirectional pins: " + bidirectional
        );

        System.out.println(
                "Signal pins: " + signalPins
        );

        System.out.println(
                "Constant pins: " + constantPins
        );

        System.out.println(
                "Input Manhattan distance: "
                        + input.calculateManhattanDistance(
                                gateInput
                        )
        );

        System.out.println(
                "Output Manhattan distance: "
                        + gateOutput.calculateManhattanDistance(
                                output
                        )
        );

        System.out.println(
                "Output minimum routing cost: "
                        + gateOutput.estimateMinimumRoutingCost(
                                output,
                                config
                        )
        );

        // =====================================
        // FINAL TEST REPORT
        // =====================================

        System.out.println();

        System.out.println(
                "=========================================="
        );

        System.out.println(
                "FINAL ROUTING PIN TEST REPORT"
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
                    "ALL 24 ROUTING PIN TESTS PASSED!"
            );

            System.out.println(
                    "GATE PIN MODEL: VERIFIED"
            );

            System.out.println(
                    "EXTERNAL TERMINAL MODEL: VERIFIED"
            );

            System.out.println(
                    "ELECTRICAL BIT MODEL: VERIFIED"
            );

            System.out.println(
                    "PHYSICAL COORDINATES: VERIFIED"
            );

            System.out.println(
                    "MULTI-LAYER PIN SUPPORT: VERIFIED"
            );

            System.out.println(
                    "ALL 5 REFERENCE GRIDS: COMPATIBLE"
            );

            System.out.println(
                    "REAL NETLIST PIN EXTRACTION: NOT PERFORMED"
            );

            System.out.println(
                    "ACTUAL ROUTING: NOT PERFORMED"
            );

            System.out.println(
                    "DAY 14 STEP 2 COMPLETE!"
            );

            System.out.println(
                    "NEXT: RoutingNet.java"
            );

        } else {

            throw new AssertionError(
                    "Routing pin tests failed"
            );
        }

        System.out.println(
                "=========================================="
        );
    }
}