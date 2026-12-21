package com.siliconroute.realrouting;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;

import com.siliconroute.eda.YosysCell.BitRef;
import com.siliconroute.realrouting.RoutingPin.GridPoint;
import com.siliconroute.realrouting.RoutingPin.PinKey;

public final class RoutingNet {

    // =========================================
    // NET STATUS
    // =========================================

    public enum NetStatus {

        ROUTABLE,

        SINGLE_PIN,

        EMPTY,

        CONSTANT,

        UNKNOWN_CONSTANT,

        HIGH_IMPEDANCE,

        CONSTANT_DRIVER_CONFLICT,

        MULTIPLE_DRIVERS,

        UNDRIVEN,

        BIDIRECTIONAL,

        NO_SINKS,

        PIN_COLLISION
    }

    // =========================================
    // BOUNDING BOX
    // =========================================

    public record BoundingBox(
            int minX,
            int minY,
            int maxX,
            int maxY
    ) {

        public BoundingBox {

            if (minX < 0 || minY < 0
                    || maxX < minX
                    || maxY < minY) {

                throw new IllegalArgumentException(
                        "Invalid bounding box"
                );
            }
        }

        public long getWidth() {

            return (long) maxX - minX;
        }

        public long getHeight() {

            return (long) maxY - minY;
        }

        public long getArea() {

            return getWidth() * getHeight();
        }

        public long getHalfPerimeterWireLength() {

            return getWidth() + getHeight();
        }

        public boolean contains(GridPoint point) {

            Objects.requireNonNull(point);

            return point.x() >= minX
                    && point.x() <= maxX
                    && point.y() >= minY
                    && point.y() <= maxY;
        }
    }

    // =========================================
    // IMMUTABLE NET FIELDS
    // =========================================

    private final String name;

    private final BitRef bit;

    private final List<String> aliases;

    private final List<RoutingPin> pins;

    private final List<RoutingPin> drivers;

    private final List<RoutingPin> sinks;

    private final List<RoutingPin> bidirectionalPins;

    private final NetStatus status;

    // =========================================
    // CONSTRUCTORS
    // =========================================

    public RoutingNet(
            String name,
            BitRef bit,
            Collection<RoutingPin> pins
    ) {

        this(name, bit, pins, List.of());
    }

    public RoutingNet(
            String name,
            BitRef bit,
            Collection<RoutingPin> pins,
            Collection<String> aliases
    ) {

        if (name == null || name.isBlank()) {

            throw new IllegalArgumentException(
                    "Net name cannot be empty"
            );
        }

        this.name = name;

        this.bit = Objects.requireNonNull(
                bit,
                "Electrical bit"
        );

        Objects.requireNonNull(pins, "Pins");

        Objects.requireNonNull(aliases, "Aliases");

        List<RoutingPin> pinList =
                new ArrayList<>();

        List<RoutingPin> driverList =
                new ArrayList<>();

        List<RoutingPin> sinkList =
                new ArrayList<>();

        List<RoutingPin> inoutList =
                new ArrayList<>();

        Set<PinKey> identities =
                new HashSet<>();

        for (RoutingPin pin : pins) {

            Objects.requireNonNull(pin, "Routing pin");

            if (!bit.equals(pin.getBit())) {

                throw new IllegalArgumentException(
                        "Pin belongs to another electrical net: "
                                + pin.getDisplayName()
                );
            }

            if (!identities.add(pin.getKey())) {

                throw new IllegalArgumentException(
                        "Duplicate logical pin: "
                                + pin.getDisplayName()
                );
            }

            pinList.add(pin);

            if (pin.isDriver()) {

                driverList.add(pin);

            } else if (pin.isSink()) {

                sinkList.add(pin);

            } else {

                inoutList.add(pin);
            }
        }

        Set<String> aliasSet =
                new LinkedHashSet<>();

        for (String alias : aliases) {

            if (alias == null || alias.isBlank()) {

                throw new IllegalArgumentException(
                        "Invalid net alias"
                );
            }

            aliasSet.add(alias);
        }

        this.pins = List.copyOf(pinList);

        this.drivers = List.copyOf(driverList);

        this.sinks = List.copyOf(sinkList);

        this.bidirectionalPins =
                List.copyOf(inoutList);

        this.aliases = List.copyOf(aliasSet);

        this.status = determineStatus();
    }

    // =========================================
    // NET CLASSIFICATION
    // =========================================

    private NetStatus determineStatus() {

        if (pins.isEmpty()) {

            return NetStatus.EMPTY;
        }

        if (isConstant()) {

            if (!drivers.isEmpty()) {

                return NetStatus.CONSTANT_DRIVER_CONFLICT;
            }

            return switch (bit.getConstant()) {

                case "x" -> NetStatus.UNKNOWN_CONSTANT;

                case "z" -> NetStatus.HIGH_IMPEDANCE;

                default -> NetStatus.CONSTANT;
            };
        }

        if (drivers.size() > 1) {

            return NetStatus.MULTIPLE_DRIVERS;
        }

        if (!bidirectionalPins.isEmpty()) {

            return NetStatus.BIDIRECTIONAL;
        }

        if (drivers.isEmpty()) {

            return NetStatus.UNDRIVEN;
        }

        if (pins.size() == 1) {

            return NetStatus.SINGLE_PIN;
        }

        if (sinks.isEmpty()) {

            return NetStatus.NO_SINKS;
        }

        if (hasPinCollisions()) {

            return NetStatus.PIN_COLLISION;
        }

        return NetStatus.ROUTABLE;
    }

    // =========================================
    // BASIC GETTERS
    // =========================================

    public String getName() {

        return name;
    }

    public BitRef getBit() {

        return bit;
    }

    public List<String> getAliases() {

        return aliases;
    }

    public int getAliasCount() {

        return aliases.size();
    }

    public List<RoutingPin> getPins() {

        return pins;
    }

    public List<RoutingPin> getDrivers() {

        return drivers;
    }

    public List<RoutingPin> getSinks() {

        return sinks;
    }

    public List<RoutingPin> getBidirectionalPins() {

        return bidirectionalPins;
    }

    public NetStatus getStatus() {

        return status;
    }

    public int getPinCount() {

        return pins.size();
    }

    public int getDriverCount() {

        return drivers.size();
    }

    public int getSinkCount() {

        return sinks.size();
    }

    public int getBidirectionalCount() {

        return bidirectionalPins.size();
    }

    public int getFanOut() {

        return sinks.size();
    }

    public int getPotentialFanOut() {

        return sinks.size()
                + bidirectionalPins.size();
    }

    public Optional<RoutingPin> getPrimaryDriver() {

        if (drivers.size() == 1) {

            return Optional.of(drivers.get(0));
        }

        return Optional.empty();
    }

    public Optional<RoutingPin> findPin(PinKey key) {

        Objects.requireNonNull(key);

        return pins.stream()
                .filter(pin -> pin.getKey().equals(key))
                .findFirst();
    }

    // =========================================
    // ELECTRICAL CLASSIFICATION
    // =========================================

    public boolean isSignal() {

        return bit.isSignal();
    }

    public boolean isConstant() {

        return bit.isConstant();
    }

    public OptionalInt getSignalId() {

        return isSignal()

                ? OptionalInt.of(bit.getSignalId())

                : OptionalInt.empty();
    }

    public String getElectricalName() {

        if (isSignal()) {

            return "SIGNAL("
                    + bit.getSignalId() + ")";
        }

        return "CONSTANT("
                + bit.getConstant() + ")";
    }

    public boolean isRoutable() {

        return status == NetStatus.ROUTABLE;
    }

    public boolean requiresRouting() {

        return isRoutable();
    }

    public boolean isMultiPinNet() {

        return pins.size() > 2;
    }

    public boolean isPointToPointNet() {

        return pins.size() == 2
                && isRoutable();
    }

    public boolean isHighFanOut(int threshold) {

        if (threshold <= 0) {

            throw new IllegalArgumentException(
                    "Fanout threshold must be positive"
            );
        }

        return getFanOut() >= threshold;
    }

    public boolean hasMultipleDrivers() {

        return drivers.size() > 1;
    }

    public boolean hasExternalPins() {

        return pins.stream()
                .anyMatch(RoutingPin::isExternal);
    }

    public int getExternalPinCount() {

        return (int) pins.stream()
                .filter(RoutingPin::isExternal)
                .count();
    }

    public int getGatePinCount() {

        return getPinCount()
                - getExternalPinCount();
    }

    public boolean hasAlias(String alias) {

        return aliases.contains(alias);
    }

    // =========================================
    // PHYSICAL VALIDATION
    // =========================================

    public Set<GridPoint> getUniqueGridPoints() {

        Set<GridPoint> points =
                new LinkedHashSet<>();

        for (RoutingPin pin : pins) {

            points.add(pin.getLocation());
        }

        return Set.copyOf(points);
    }

    public int getUniqueGridPointCount() {

        return getUniqueGridPoints().size();
    }

    public int getPinCollisionCount() {

        return getPinCount()
                - getUniqueGridPointCount();
    }

    public boolean hasPinCollisions() {

        return getPinCollisionCount() > 0;
    }

    public List<RoutingPin> getInvalidPins(
            RoutingConfig config
    ) {

        Objects.requireNonNull(config);

        return pins.stream()

                .filter(pin ->
                        !pin.isValidPhysicalLocation(config)
                )

                .toList();
    }

    public boolean hasValidPhysicalPins(
            RoutingConfig config
    ) {

        return getInvalidPins(config).isEmpty();
    }

    public boolean isReadyForRouting(
            RoutingConfig config
    ) {

        return isRoutable()
                && hasValidPhysicalPins(config);
    }

    // =========================================
    // BOUNDING BOX AND HPWL
    // =========================================

    public Optional<BoundingBox> getBoundingBox() {

        if (pins.isEmpty()) {

            return Optional.empty();
        }

        int minX = Integer.MAX_VALUE;

        int minY = Integer.MAX_VALUE;

        int maxX = Integer.MIN_VALUE;

        int maxY = Integer.MIN_VALUE;

        for (RoutingPin pin : pins) {

            minX = Math.min(minX, pin.getX());

            minY = Math.min(minY, pin.getY());

            maxX = Math.max(maxX, pin.getX());

            maxY = Math.max(maxY, pin.getY());
        }

        return Optional.of(
                new BoundingBox(
                        minX,
                        minY,
                        maxX,
                        maxY
                )
        );
    }

    public long calculateHPWL() {

        return getBoundingBox()

                .map(BoundingBox::getHalfPerimeterWireLength)

                .orElse(0L);
    }

    // =========================================
    // DRIVER-TO-SINK DISTANCE
    // =========================================

    public long calculateTotalManhattanDistance() {

        Optional<RoutingPin> primary =
                getPrimaryDriver();

        if (primary.isEmpty()) {

            return 0;
        }

        RoutingPin driver = primary.get();

        long total = 0;

        for (RoutingPin sink : sinks) {

            total += driver.calculateManhattanDistance(
                    sink
            );
        }

        return total;
    }

    public long calculateMaximumSinkDistance() {

        Optional<RoutingPin> primary =
                getPrimaryDriver();

        if (primary.isEmpty()) {

            return 0;
        }

        long maximum = 0;

        for (RoutingPin sink : sinks) {

            maximum = Math.max(

                    maximum,

                    primary.get()
                            .calculateManhattanDistance(sink)
            );
        }

        return maximum;
    }

    public double calculateAverageSinkDistance() {

        if (sinks.isEmpty()
                || getPrimaryDriver().isEmpty()) {

            return 0.0;
        }

        return calculateTotalManhattanDistance()
                / (double) sinks.size();
    }

    public long estimateTotalRoutingCost(
            RoutingConfig config
    ) {

        Objects.requireNonNull(config);

        Optional<RoutingPin> primary =
                getPrimaryDriver();

        if (primary.isEmpty()) {

            return 0;
        }

        long total = 0;

        for (RoutingPin sink : sinks) {

            total = Math.addExact(

                    total,

                    primary.get()
                            .estimateMinimumRoutingCost(
                                    sink,
                                    config
                            )
            );
        }

        return total;
    }

    // =========================================
    // MANHATTAN MINIMUM SPANNING TREE
    // =========================================

    public long calculateManhattanMSTLength() {

        int count = pins.size();

        if (count < 2) {

            return 0;
        }

        boolean[] selected =
                new boolean[count];

        long[] minimumDistance =
                new long[count];

        java.util.Arrays.fill(
                minimumDistance,
                Long.MAX_VALUE
        );

        minimumDistance[0] = 0;

        long totalLength = 0;

        for (int step = 0; step < count; step++) {

            int next = -1;

            for (int i = 0; i < count; i++) {

                if (!selected[i]
                        && (next == -1
                        || minimumDistance[i]
                        < minimumDistance[next])) {

                    next = i;
                }
            }

            selected[next] = true;

            totalLength += minimumDistance[next];

            for (int i = 0; i < count; i++) {

                if (!selected[i]) {

                    long distance = pins.get(next)

                            .calculateManhattanDistance(
                                    pins.get(i)
                            );

                    if (distance < minimumDistance[i]) {

                        minimumDistance[i] = distance;
                    }
                }
            }
        }

        return totalLength;
    }

    // =========================================
    // SINK ORDERING
    // =========================================

    public List<RoutingPin> getSinksByDistance() {

        Optional<RoutingPin> primary =
                getPrimaryDriver();

        if (primary.isEmpty()) {

            return sinks;
        }

        RoutingPin driver = primary.get();

        List<RoutingPin> ordered =
                new ArrayList<>(sinks);

        ordered.sort(

                java.util.Comparator

                .comparingLong(
                        (RoutingPin pin) ->
                                driver.calculateManhattanDistance(pin)
                )

                .thenComparing(RoutingPin::getDisplayName)
        );

        return List.copyOf(ordered);
    }

    // =========================================
    // IMMUTABLE NET MODIFIERS
    // =========================================

    public RoutingNet withPins(
            Collection<RoutingPin> newPins
    ) {

        return new RoutingNet(
                name,
                bit,
                newPins,
                aliases
        );
    }

    public RoutingNet withAliases(
            Collection<String> newAliases
    ) {

        return new RoutingNet(
                name,
                bit,
                pins,
                newAliases
        );
    }

    // =========================================
    // ROUTING PRIORITY
    // =========================================

    public static int compareRoutingPriority(
            RoutingNet first,
            RoutingNet second
    ) {

        Objects.requireNonNull(first);

        Objects.requireNonNull(second);

        int comparison = Boolean.compare(
                second.isRoutable(),
                first.isRoutable()
        );

        if (comparison != 0) {

            return comparison;
        }

        comparison = Integer.compare(
                second.getFanOut(),
                first.getFanOut()
        );

        if (comparison != 0) {

            return comparison;
        }

        comparison = Long.compare(
                second.calculateHPWL(),
                first.calculateHPWL()
        );

        if (comparison != 0) {

            return comparison;
        }

        comparison = first.getName()
                .compareTo(second.getName());

        if (comparison != 0) {

            return comparison;
        }

        return first.getElectricalName()
                .compareTo(second.getElectricalName());
    }

    // =========================================
    // DISPLAY METHODS
    // =========================================

    @Override
    public String toString() {

        return name

                + " | " + getElectricalName()

                + " | Pins: " + getPinCount()

                + " | Fanout: " + getFanOut()

                + " | HPWL: " + calculateHPWL()

                + " | Status: " + status;
    }

    public void displayDetails() {

        System.out.println();

        System.out.println(
                "------------------------------------------"
        );

        System.out.println("Net: " + name);

        System.out.println(
                "Electrical bit: " + getElectricalName()
        );

        System.out.println("Aliases: " + aliases);

        System.out.println("Status: " + status);

        System.out.println(
                "Total pins: " + getPinCount()
        );

        System.out.println(
                "Drivers: " + getDriverCount()
        );

        System.out.println(
                "Sinks: " + getSinkCount()
        );

        System.out.println(
                "Bidirectional pins: "
                        + getBidirectionalCount()
        );

        System.out.println(
                "Fanout: " + getFanOut()
        );

        System.out.println(
                "External pins: " + getExternalPinCount()
        );

        System.out.println(
                "Gate pins: " + getGatePinCount()
        );

        System.out.println(
                "HPWL: " + calculateHPWL()
        );

        System.out.println(
                "Manhattan MST length: "
                        + calculateManhattanMSTLength()
        );

        System.out.println(
                "Driver-to-sink distance: "
                        + calculateTotalManhattanDistance()
        );

        System.out.println(
                "Maximum sink distance: "
                        + calculateMaximumSinkDistance()
        );

        System.out.printf(
                Locale.US,
                "Average sink distance: %.2f%n",
                calculateAverageSinkDistance()
        );

        System.out.println(
                "Pin collisions: "
                        + getPinCollisionCount()
        );

        System.out.println();

        System.out.println("CONNECTED PINS");

        for (RoutingPin pin : pins) {

            pin.displayDetails();
        }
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
                "Invalid net was accepted"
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
                "SILICONROUTE V13 - PHYSICAL ROUTING NETS"
        );

        System.out.println(
                "Development: Day 14 - Step 3"
        );

        System.out.println(
                "=========================================="
        );

        RoutingConfig config =
                RoutingConfig.createDefault();

        BitRef signal10 = BitRef.signal(10);

        BitRef signal20 = BitRef.signal(20);

        BitRef signal30 = BitRef.signal(30);

        BitRef zero = BitRef.constant("0");

        // =====================================
        // SAMPLE NET 1 - MULTI-PIN NET
        // =====================================

        RoutingPin input = RoutingPin.createExternalPin(
                "a",
                0,
                0,
                "input",
                signal10,
                0,
                10,
                0
        );

        RoutingPin sinkA = RoutingPin.createGatePin(
                "gate_001",
                "A",
                0,
                "input",
                signal10,
                10,
                10,
                0
        );

        RoutingPin sinkB = RoutingPin.createGatePin(
                "gate_002",
                "A",
                0,
                "input",
                signal10,
                20,
                15,
                0
        );

        RoutingPin sinkC = RoutingPin.createGatePin(
                "gate_003",
                "B",
                0,
                "input",
                signal10,
                30,
                20,
                1
        );

        RoutingNet multiPinNet = new RoutingNet(
                "input_a",
                signal10,
                List.of(input, sinkA, sinkB, sinkC),
                List.of("a[0]", "internal_a")
        );

        // =====================================
        // SAMPLE NET 2 - POINT-TO-POINT NET
        // =====================================

        RoutingPin outputDriver =
                RoutingPin.createGatePin(
                        "gate_001",
                        "Y",
                        0,
                        "output",
                        signal20,
                        12,
                        10,
                        0
                );

        RoutingPin outputSink =
                RoutingPin.createExternalPin(
                        "result",
                        0,
                        0,
                        "output",
                        signal20,
                        59,
                        20,
                        1
                );

        RoutingNet outputNet = new RoutingNet(
                "result",
                signal20,
                List.of(outputDriver, outputSink)
        );

        // =====================================
        // SAMPLE NET 3 - CONSTANT NET
        // =====================================

        RoutingPin constantPin =
                RoutingPin.createGatePin(
                        "gate_004",
                        "A",
                        0,
                        "input",
                        zero,
                        15,
                        25,
                        0
                );

        RoutingNet constantNet = new RoutingNet(
                "constant_zero",
                zero,
                List.of(constantPin)
        );

        multiPinNet.displayDetails();

        outputNet.displayDetails();

        constantNet.displayDetails();

        System.out.println();

        System.out.println(
                "RUNNING ROUTING NET TESTS"
        );

        System.out.println(
                "------------------------------------------"
        );

        // TEST 1

        runTest("Multi-pin net creation", () -> {

            require(
                    multiPinNet.getPinCount() == 4,
                    "Incorrect pin count"
            );

            require(
                    multiPinNet.isMultiPinNet(),
                    "Multi-pin classification failed"
            );

            require(
                    multiPinNet.isRoutable(),
                    "Valid net is not routable"
            );
        });

        // TEST 2

        runTest("Point-to-point net creation", () -> {

            require(
                    outputNet.isPointToPointNet(),
                    "Point-to-point classification failed"
            );

            require(
                    outputNet.getPinCount() == 2,
                    "Incorrect pin count"
            );
        });

        // TEST 3

        runTest("Driver and sink classification", () -> {

            require(
                    multiPinNet.getDriverCount() == 1,
                    "Driver count mismatch"
            );

            require(
                    multiPinNet.getSinkCount() == 3,
                    "Sink count mismatch"
            );

            require(
                    multiPinNet.getPrimaryDriver()
                            .orElseThrow()
                            .equals(input),
                    "Incorrect primary driver"
            );
        });

        // TEST 4

        runTest("Fanout calculation", () -> {

            require(
                    multiPinNet.getFanOut() == 3,
                    "Fanout mismatch"
            );

            require(
                    multiPinNet.isHighFanOut(3),
                    "High fanout not detected"
            );

            require(
                    !multiPinNet.isHighFanOut(4),
                    "Incorrect high fanout classification"
            );

            expectInvalid(() ->
                    multiPinNet.isHighFanOut(0)
            );
        });

        // TEST 5

        runTest("Electrical signal identification", () -> {

            require(
                    multiPinNet.isSignal(),
                    "Signal not recognized"
            );

            require(
                    multiPinNet.getSignalId()
                            .orElseThrow() == 10,
                    "Signal ID mismatch"
            );

            require(
                    multiPinNet.getElectricalName()
                            .equals("SIGNAL(10)"),
                    "Electrical name mismatch"
            );
        });

        // TEST 6

        runTest("Net alias preservation", () -> {

            require(
                    multiPinNet.getAliasCount() == 2,
                    "Alias count mismatch"
            );

            require(
                    multiPinNet.hasAlias("a[0]"),
                    "Alias not found"
            );

            RoutingNet duplicateAliases =
                    multiPinNet.withAliases(
                            List.of("a", "a", "b")
                    );

            require(
                    duplicateAliases.getAliasCount() == 2,
                    "Duplicate aliases not removed"
            );
        });

        // TEST 7

        runTest("Constant net classification", () -> {

            require(
                    constantNet.isConstant(),
                    "Constant not recognized"
            );

            require(
                    constantNet.getStatus()
                            == NetStatus.CONSTANT,
                    "Incorrect constant status"
            );

            require(
                    !constantNet.requiresRouting(),
                    "Constant incorrectly requires routing"
            );

            require(
                    constantNet.getSignalId().isEmpty(),
                    "Constant has numeric signal ID"
            );
        });

        // TEST 8

        runTest("Unknown constant classification", () -> {

            BitRef unknown = BitRef.constant("x");

            RoutingPin pin = RoutingPin.createGatePin(
                    "gate_x",
                    "A",
                    0,
                    "input",
                    unknown,
                    10,
                    10,
                    0
            );

            RoutingNet net = new RoutingNet(
                    "unknown",
                    unknown,
                    List.of(pin)
            );

            require(
                    net.getStatus()
                            == NetStatus.UNKNOWN_CONSTANT,
                    "Unknown constant status mismatch"
            );
        });

        // TEST 9

        runTest("High impedance classification", () -> {

            BitRef z = BitRef.constant("z");

            RoutingPin pin = RoutingPin.createGatePin(
                    "gate_z",
                    "A",
                    0,
                    "input",
                    z,
                    10,
                    10,
                    0
            );

            RoutingNet net = new RoutingNet(
                    "high_impedance",
                    z,
                    List.of(pin)
            );

            require(
                    net.getStatus()
                            == NetStatus.HIGH_IMPEDANCE,
                    "High impedance status mismatch"
            );
        });

        // TEST 10

        runTest("Multiple driver detection", () -> {

            RoutingPin extraDriver =
                    RoutingPin.createGatePin(
                            "extra_gate",
                            "Y",
                            0,
                            "output",
                            signal10,
                            15,
                            15,
                            0
                    );

            RoutingNet net = new RoutingNet(
                    "multiple_drivers",
                    signal10,
                    List.of(input, extraDriver, sinkA)
            );

            require(
                    net.hasMultipleDrivers(),
                    "Multiple drivers not detected"
            );

            require(
                    net.getStatus()
                            == NetStatus.MULTIPLE_DRIVERS,
                    "Incorrect multiple-driver status"
            );

            require(
                    !net.isRoutable(),
                    "Invalid net marked routable"
            );
        });

        // TEST 11

        runTest("Undriven net detection", () -> {

            RoutingNet net = new RoutingNet(
                    "undriven",
                    signal10,
                    List.of(sinkA, sinkB)
            );

            require(
                    net.getStatus() == NetStatus.UNDRIVEN,
                    "Undriven net not detected"
            );

            require(
                    net.getPrimaryDriver().isEmpty(),
                    "Unexpected driver"
            );
        });

        // TEST 12

        runTest("Single-pin net detection", () -> {

            RoutingNet net = new RoutingNet(
                    "single_pin",
                    signal10,
                    List.of(input)
            );

            require(
                    net.getStatus() == NetStatus.SINGLE_PIN,
                    "Single-pin status mismatch"
            );

            require(
                    net.calculateHPWL() == 0,
                    "Single-pin HPWL must be zero"
            );
        });

        // TEST 13

        runTest("Empty net detection", () -> {

            RoutingNet net = new RoutingNet(
                    "empty",
                    signal30,
                    List.of()
            );

            require(
                    net.getStatus() == NetStatus.EMPTY,
                    "Empty net status mismatch"
            );

            require(
                    net.getBoundingBox().isEmpty(),
                    "Empty net has bounding box"
            );

            require(
                    net.calculateManhattanMSTLength() == 0,
                    "Empty net MST must be zero"
            );
        });

        // TEST 14

        runTest("Bidirectional net detection", () -> {

            RoutingPin inout =
                    RoutingPin.createExternalPin(
                            "data",
                            0,
                            0,
                            "inout",
                            signal10,
                            20,
                            0,
                            0
                    );

            RoutingNet net = new RoutingNet(
                    "bidirectional",
                    signal10,
                    List.of(input, sinkA, inout)
            );

            require(
                    net.getBidirectionalCount() == 1,
                    "Bidirectional count mismatch"
            );

            require(
                    net.getStatus() == NetStatus.BIDIRECTIONAL,
                    "Bidirectional status mismatch"
            );

            require(
                    net.getPotentialFanOut() == 2,
                    "Potential fanout mismatch"
            );
        });

        // TEST 15

        runTest("Constant driver conflict", () -> {

            RoutingPin invalidDriver =
                    RoutingPin.createGatePin(
                            "bad_gate",
                            "Y",
                            0,
                            "output",
                            zero,
                            20,
                            20,
                            0
                    );

            RoutingNet net = new RoutingNet(
                    "constant_conflict",
                    zero,
                    List.of(invalidDriver, constantPin)
            );

            require(
                    net.getStatus()
                            == NetStatus.CONSTANT_DRIVER_CONFLICT,
                    "Constant conflict not detected"
            );
        });

        // TEST 16

        runTest("Electrical mismatch rejection", () -> {

            expectInvalid(() -> new RoutingNet(
                    "invalid",
                    signal10,
                    List.of(input, outputSink)
            ));
        });

        // TEST 17

        runTest("Duplicate logical pin rejection", () -> {

            expectInvalid(() -> new RoutingNet(
                    "duplicate",
                    signal10,
                    List.of(input, sinkA, sinkA)
            ));

            expectInvalid(() -> new RoutingNet(
                    "duplicate_moved",
                    signal10,
                    List.of(
                            input,
                            sinkA,
                            sinkA.withLocation(15, 15, 0)
                    )
            ));
        });

        // TEST 18

        runTest("Bounding box calculation", () -> {

            BoundingBox box = multiPinNet
                    .getBoundingBox()
                    .orElseThrow();

            require(
                    box.minX() == 0,
                    "Minimum X mismatch"
            );

            require(
                    box.minY() == 10,
                    "Minimum Y mismatch"
            );

            require(
                    box.maxX() == 30,
                    "Maximum X mismatch"
            );

            require(
                    box.maxY() == 20,
                    "Maximum Y mismatch"
            );

            require(
                    box.getArea() == 300,
                    "Bounding box area mismatch"
            );

            require(
                    box.contains(sinkC.getLocation()),
                    "Bounding box containment failed"
            );
        });

        // TEST 19

        runTest("HPWL calculation", () -> {

            require(
                    multiPinNet.calculateHPWL() == 40,
                    "Multi-pin HPWL mismatch"
            );

            require(
                    outputNet.calculateHPWL() == 57,
                    "Output HPWL mismatch"
            );
        });

        // TEST 20

        runTest("Total Manhattan distance", () -> {

            require(
                    multiPinNet
                            .calculateTotalManhattanDistance()
                            == 75,
                    "Total distance mismatch"
            );

            require(
                    outputNet
                            .calculateTotalManhattanDistance()
                            == 57,
                    "Output distance mismatch"
            );
        });

        // TEST 21

        runTest("Maximum and average sink distance", () -> {

            require(
                    multiPinNet.calculateMaximumSinkDistance()
                            == 40,
                    "Maximum distance mismatch"
            );

            require(
                    multiPinNet.calculateAverageSinkDistance()
                            == 25.0,
                    "Average distance mismatch"
            );
        });

        // TEST 22

        runTest("Estimated routing cost", () -> {

            require(
                    multiPinNet.estimateTotalRoutingCost(config)
                            == 83,
                    "Multi-pin routing cost mismatch"
            );

            require(
                    outputNet.estimateTotalRoutingCost(config)
                            == 65,
                    "Output routing cost mismatch"
            );
        });

        // TEST 23

        runTest("Manhattan minimum spanning tree", () -> {

            require(
                    multiPinNet.calculateManhattanMSTLength()
                            == 40,
                    "Multi-pin MST mismatch"
            );

            require(
                    outputNet.calculateManhattanMSTLength()
                            == 57,
                    "Point-to-point MST mismatch"
            );

            require(
                    constantNet.calculateManhattanMSTLength()
                            == 0,
                    "Single-pin MST mismatch"
            );
        });

        // TEST 24

        runTest("Physical pin validation", () -> {

            require(
                    multiPinNet.hasValidPhysicalPins(config),
                    "Valid pins rejected"
            );

            require(
                    outputNet.isReadyForRouting(config),
                    "Valid output net rejected"
            );

            RoutingNet invalid = multiPinNet.withPins(
                    List.of(
                            input,
                            sinkA.withLocation(100, 100, 0)
                    )
            );

            require(
                    invalid.getInvalidPins(config).size() == 1,
                    "Invalid pin not detected"
            );

            require(
                    !invalid.isReadyForRouting(config),
                    "Invalid physical net accepted"
            );
        });

        // TEST 25

        runTest("Physical pin collision detection", () -> {

            RoutingNet collision = multiPinNet.withPins(
                    List.of(
                            input,
                            sinkA,
                            sinkB.withLocation(10, 10, 0)
                    )
            );

            require(
                    collision.hasPinCollisions(),
                    "Collision not detected"
            );

            require(
                    collision.getPinCollisionCount() == 1,
                    "Collision count mismatch"
            );

            require(
                    collision.getStatus()
                            == NetStatus.PIN_COLLISION,
                    "Collision status mismatch"
            );

            RoutingNet separateLayers =
                    multiPinNet.withPins(
                            List.of(
                                    input,
                                    sinkA,
                                    sinkB.withLocation(10, 10, 1)
                            )
                    );

            require(
                    !separateLayers.hasPinCollisions(),
                    "Different layers treated as collision"
            );
        });

        // TEST 26

        runTest("Sink distance ordering", () -> {

            RoutingNet reversed = multiPinNet.withPins(
                    List.of(input, sinkC, sinkB, sinkA)
            );

            List<RoutingPin> ordered =
                    reversed.getSinksByDistance();

            require(
                    ordered.get(0).equals(sinkA),
                    "Nearest sink mismatch"
            );

            require(
                    ordered.get(1).equals(sinkB),
                    "Middle sink mismatch"
            );

            require(
                    ordered.get(2).equals(sinkC),
                    "Farthest sink mismatch"
            );
        });

        // TEST 27

        runTest("Routing priority ordering", () -> {

            List<RoutingNet> ordered =
                    new ArrayList<>(
                            List.of(
                                    constantNet,
                                    outputNet,
                                    multiPinNet
                            )
                    );

            ordered.sort(
                    RoutingNet::compareRoutingPriority
            );

            require(
                    ordered.get(0) == multiPinNet,
                    "High fanout net priority mismatch"
            );

            require(
                    ordered.get(1) == outputNet,
                    "Output net priority mismatch"
            );

            require(
                    ordered.get(2) == constantNet,
                    "Constant net priority mismatch"
            );
        });

        // TEST 28

        runTest("Immutable net collections", () -> {

            expectImmutable(() ->
                    multiPinNet.getPins().clear()
            );

            expectImmutable(() ->
                    multiPinNet.getDrivers().clear()
            );

            expectImmutable(() ->
                    multiPinNet.getSinks().clear()
            );

            expectImmutable(() ->
                    multiPinNet.getAliases().clear()
            );

            expectImmutable(() ->
                    multiPinNet.getUniqueGridPoints().clear()
            );

            List<RoutingPin> original =
                    new ArrayList<>(
                            List.of(input, sinkA)
                    );

            RoutingNet copied = new RoutingNet(
                    "copied",
                    signal10,
                    original
            );

            original.clear();

            require(
                    copied.getPinCount() == 2,
                    "Original collection modified net"
            );
        });

        // TEST 29

        runTest("Immutable net modification", () -> {

            RoutingNet modified =
                    multiPinNet.withPins(
                            List.of(input, sinkA)
                    );

            require(
                    multiPinNet.getPinCount() == 4,
                    "Original net changed"
            );

            require(
                    modified.getPinCount() == 2,
                    "Modified net count mismatch"
            );

            require(
                    modified.getBit().equals(signal10),
                    "Electrical identity changed"
            );

            require(
                    modified.getAliases()
                            .equals(multiPinNet.getAliases()),
                    "Aliases not preserved"
            );
        });

        // TEST 30

        runTest("External and gate pin statistics", () -> {

            require(
                    multiPinNet.getExternalPinCount() == 1,
                    "External pin count mismatch"
            );

            require(
                    multiPinNet.getGatePinCount() == 3,
                    "Gate pin count mismatch"
            );

            require(
                    multiPinNet.hasExternalPins(),
                    "External pins not recognized"
            );

            require(
                    !constantNet.hasExternalPins(),
                    "Incorrect external pin classification"
            );

            require(
                    multiPinNet.findPin(sinkB.getKey())
                            .orElseThrow()
                            .equals(sinkB),
                    "Pin lookup failed"
            );
        });

        // =====================================
        // SAMPLE NET STATISTICS
        // =====================================

        List<RoutingNet> nets = List.of(
                multiPinNet,
                outputNet,
                constantNet
        );

        int totalPins = nets.stream()
                .mapToInt(RoutingNet::getPinCount)
                .sum();

        long routableNets = nets.stream()
                .filter(RoutingNet::isRoutable)
                .count();

        long constantNets = nets.stream()
                .filter(RoutingNet::isConstant)
                .count();

        long totalHPWL = nets.stream()
                .filter(RoutingNet::isRoutable)
                .mapToLong(RoutingNet::calculateHPWL)
                .sum();

        long totalMST = nets.stream()
                .filter(RoutingNet::isRoutable)
                .mapToLong(
                        RoutingNet::calculateManhattanMSTLength
                )
                .sum();

        long totalDistance = nets.stream()
                .filter(RoutingNet::isRoutable)
                .mapToLong(
                        RoutingNet::calculateTotalManhattanDistance
                )
                .sum();

        int maximumFanOut = nets.stream()
                .mapToInt(RoutingNet::getFanOut)
                .max()
                .orElse(0);

        System.out.println();

        System.out.println(
                "=========================================="
        );

        System.out.println(
                "SAMPLE ROUTING NET STATISTICS"
        );

        System.out.println(
                "=========================================="
        );

        System.out.printf(
                "%-18s %6s %7s %6s %6s%n",
                "Net",
                "Pins",
                "Fanout",
                "HPWL",
                "MST"
        );

        for (RoutingNet net : nets) {

            System.out.printf(
                    "%-18s %6d %7d %6d %6d%n",
                    net.getName(),
                    net.getPinCount(),
                    net.getFanOut(),
                    net.calculateHPWL(),
                    net.calculateManhattanMSTLength()
            );
        }

        System.out.println();

        System.out.println(
                "Total nets: " + nets.size()
        );

        System.out.println(
                "Total physical pins: " + totalPins
        );

        System.out.println(
                "Routable signal nets: " + routableNets
        );

        System.out.println(
                "Constant nets: " + constantNets
        );

        System.out.println(
                "Maximum fanout: " + maximumFanOut
        );

        System.out.println(
                "Total HPWL: " + totalHPWL
        );

        System.out.println(
                "Total Manhattan MST length: " + totalMST
        );

        System.out.println(
                "Total driver-to-sink distance: "
                        + totalDistance
        );

        // =====================================
        // FINAL TEST REPORT
        // =====================================

        System.out.println();

        System.out.println(
                "=========================================="
        );

        System.out.println(
                "FINAL ROUTING NET TEST REPORT"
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
                Locale.US,
                "Pass rate: %.2f%%%n",
                passedTests * 100.0 / totalTests
        );

        if (failedTests == 0) {

            System.out.println();

            System.out.println(
                    "ALL 30 ROUTING NET TESTS PASSED!"
            );

            System.out.println(
                    "MULTI-PIN NET MODEL: VERIFIED"
            );

            System.out.println(
                    "ELECTRICAL CONNECTIVITY: VERIFIED"
            );

            System.out.println(
                    "FANOUT ANALYSIS: VERIFIED"
            );

            System.out.println(
                    "HPWL CALCULATION: VERIFIED"
            );

            System.out.println(
                    "MANHATTAN MST: VERIFIED"
            );

            System.out.println(
                    "ROUTING PRIORITY: VERIFIED"
            );

            System.out.println(
                    "PHYSICAL PIN VALIDATION: VERIFIED"
            );

            System.out.println(
                    "REAL NETLIST EXTRACTION: NOT PERFORMED"
            );

            System.out.println(
                    "ACTUAL ROUTING: NOT PERFORMED"
            );

            System.out.println(
                    "DAY 14 STEP 3 COMPLETE!"
            );

            System.out.println(
                    "NEXT: PhysicalNetlistBuilder.java"
            );

        } else {

            throw new AssertionError(
                    "Routing net tests failed"
            );
        }

        System.out.println(
                "=========================================="
        );
    }
}