package com.siliconroute.eda;

import com.siliconroute.eda.YosysCell.BitRef;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

public class YosysPort {

    // ========================================
    // PORT ATTRIBUTES
    // ========================================

    private final String name;

    private final String direction;

    private final List<BitRef> bits;

    private final int offset;

    private final boolean upto;

    private final boolean signed;

    // ========================================
    // CONSTRUCTOR 1: BASIC PORT
    // ========================================

    public YosysPort(
            String name,
            String direction,
            List<BitRef> bits) {

        this(
            name,
            direction,
            bits,
            0,
            false,
            false
        );

    }

    // ========================================
    // CONSTRUCTOR 2: EXTENDED PORT
    // ========================================

    public YosysPort(
            String name,
            String direction,
            List<BitRef> bits,
            int offset,
            boolean upto,
            boolean signed) {

        if (name == null || name.isBlank()) {

            throw new IllegalArgumentException(
                "Port name cannot be empty"
            );

        }

        if (direction == null
                || !Set.of(
                    "input",
                    "output",
                    "inout",
                    "unknown"
                ).contains(direction)) {

            throw new IllegalArgumentException(
                "Invalid port direction: "
                + direction
            );

        }

        Objects.requireNonNull(
            bits,
            "Port bits cannot be null"
        );

        if (bits.isEmpty()) {

            throw new IllegalArgumentException(
                "Port must contain at least one bit"
            );

        }

        // Ensure the declared range fits in int

        Math.addExact(
            offset,
            bits.size() - 1
        );

        this.name = name;

        this.direction = direction;

        this.bits = List.copyOf(bits);

        this.offset = offset;

        this.upto = upto;

        this.signed = signed;

    }

    // ========================================
    // BASIC GETTERS
    // ========================================

    public String getName() {

        return name;

    }

    public String getDirection() {

        return direction;

    }

    public List<BitRef> getBits() {

        return bits;

    }

    public int getWidth() {

        return bits.size();

    }

    public int getOffset() {

        return offset;

    }

    public boolean isUpto() {

        return upto;

    }

    public boolean isSigned() {

        return signed;

    }

    // ========================================
    // PORT DIRECTION
    // ========================================

    public boolean isInput() {

        return direction.equals("input");

    }

    public boolean isOutput() {

        return direction.equals("output");

    }

    public boolean isInout() {

        return direction.equals("inout");

    }

    public boolean isUnknown() {

        return direction.equals("unknown");

    }

    // ========================================
    // DRIVER AND SINK IDENTIFICATION
    // ========================================

    public boolean isPotentialDriver() {

        return isInput() || isInout();

    }

    public boolean isPotentialSink() {

        return isOutput() || isInout();

    }

    public String getRole() {

        if (isInput()) {

            return "DRIVER";

        }

        if (isOutput()) {

            return "SINK";

        }

        if (isInout()) {

            return "BIDIRECTIONAL";

        }

        return "UNKNOWN";

    }

    // ========================================
    // BIT ACCESS
    // ========================================

    public BitRef getBit(int position) {

        return bits.get(position);

    }

    // Convert JSON array position
    // into the declared Verilog index

    public int getVerilogIndex(int position) {

        Objects.checkIndex(
            position,
            getWidth()
        );

        if (upto) {

            return offset
                    + (getWidth() - 1 - position);

        }

        return offset + position;

    }

    // Access a bit using its
    // original Verilog index

    public BitRef getBitByVerilogIndex(
            int verilogIndex) {

        long relativeIndex =
                (long) verilogIndex - offset;

        if (relativeIndex < 0
                || relativeIndex >= getWidth()) {

            throw new IndexOutOfBoundsException(
                "Invalid Verilog index: "
                + verilogIndex
            );

        }

        int position;

        if (upto) {

            position = getWidth()
                    - 1
                    - (int) relativeIndex;

        } else {

            position = (int) relativeIndex;

        }

        return bits.get(position);

    }

    // ========================================
    // DECLARED BUS RANGE
    // ========================================

    public String getDeclaredRange() {

        if (getWidth() == 1 && offset == 0) {

            return "";

        }

        int highestIndex =
                offset + getWidth() - 1;

        if (upto) {

            return "["
                    + offset
                    + ":"
                    + highestIndex
                    + "]";

        }

        return "["
                + highestIndex
                + ":"
                + offset
                + "]";

    }

    // ========================================
    // SIGNAL INFORMATION
    // ========================================

    public Set<Integer> getSignalIds() {

        Set<Integer> signalIds =
                new LinkedHashSet<>();

        for (BitRef bit : bits) {

            if (bit.isSignal()) {

                signalIds.add(
                    bit.getSignalId()
                );

            }

        }

        return Collections.unmodifiableSet(
            signalIds
        );

    }

    // ========================================
    // CONSTANT INFORMATION
    // ========================================

    public int getConstantConnectionCount() {

        int count = 0;

        for (BitRef bit : bits) {

            if (bit.isConstant()) {

                count++;

            }

        }

        return count;

    }

    public Map<String, Integer>
            getConstantDistribution() {

        Map<String, Integer> counts =
                new LinkedHashMap<>();

        for (BitRef bit : bits) {

            if (bit.isConstant()) {

                counts.merge(
                    bit.getConstant(),
                    1,
                    Integer::sum
                );

            }

        }

        return Collections.unmodifiableMap(
            counts
        );

    }

    // ========================================
    // DISPLAY PORT DETAILS
    // ========================================

    public void displayDetails() {

        System.out.println();

        System.out.println(
            "----------------------------------------"
        );

        System.out.println(
            "PORT NAME: " + name
        );

        System.out.println(
            "----------------------------------------"
        );

        System.out.println(
            "Direction: " + direction
        );

        System.out.println(
            "Width: " + getWidth()
        );

        System.out.println(
            "Declaration: "
            + name
            + getDeclaredRange()
        );

        System.out.println(
            "Role: " + getRole()
        );

        System.out.println(
            "Potential driver: "
            + isPotentialDriver()
        );

        System.out.println(
            "Potential sink: "
            + isPotentialSink()
        );

        System.out.println(
            "Offset: " + offset
        );

        System.out.println(
            "Upto: " + upto
        );

        System.out.println(
            "Signed: " + signed
        );

        System.out.println();

        System.out.println("BIT CONNECTIONS");

        for (int i = 0; i < bits.size(); i++) {

            System.out.println(
                "  Position "
                + i
                + " | "
                + name
                + "["
                + getVerilogIndex(i)
                + "]"
                + " | "
                + bits.get(i)
            );

        }

        System.out.println();

        System.out.println(
            "Unique signal IDs: "
            + getSignalIds()
        );

        System.out.println(
            "Constant connections: "
            + getConstantConnectionCount()
        );

        System.out.println(
            "Constant distribution: "
            + getConstantDistribution()
        );

    }

    // ========================================
    // TEST VALIDATION HELPER
    // ========================================

    private static void require(
            boolean condition,
            String message) {

        if (!condition) {

            throw new IllegalStateException(
                "TEST FAILED: " + message
            );

        }

    }

    // ========================================
    // TEST 1: INPUT PORT
    // ========================================

    private static void testInputPort() {

        System.out.println();
        System.out.println(
            "TEST 1: INPUT PORT"
        );

        YosysPort port = new YosysPort(
            "a",
            "input",
            List.of(
                BitRef.signal(2),
                BitRef.signal(3),
                BitRef.signal(4),
                BitRef.signal(5)
            )
        );

        port.displayDetails();

        require(
            port.getWidth() == 4,
            "Expected four input bits"
        );

        require(
            port.isInput(),
            "Expected input direction"
        );

        require(
            port.isPotentialDriver(),
            "External input must be a driver"
        );

        require(
            !port.isPotentialSink(),
            "Input must not be a sink"
        );

        require(
            port.getRole().equals("DRIVER"),
            "Incorrect input role"
        );

        require(
            port.getSignalIds().equals(
                Set.of(2, 3, 4, 5)
            ),
            "Input signal IDs mismatch"
        );

        require(
            port.getDeclaredRange()
                .equals("[3:0]"),
            "Incorrect declared range"
        );

        require(
            port.getVerilogIndex(0) == 0,
            "Incorrect bit ordering"
        );

        require(
            port.getBitByVerilogIndex(3)
                .equals(BitRef.signal(5)),
            "Incorrect Verilog bit access"
        );

        System.out.println("TEST 1 PASSED");

    }

    // ========================================
    // TEST 2: OUTPUT PORT
    // ========================================

    private static void testOutputPort() {

        System.out.println();
        System.out.println(
            "TEST 2: OUTPUT PORT"
        );

        YosysPort port = new YosysPort(
            "carry",
            "output",
            List.of(
                BitRef.signal(17)
            )
        );

        port.displayDetails();

        require(
            port.getWidth() == 1,
            "Expected one output bit"
        );

        require(
            port.isOutput(),
            "Expected output direction"
        );

        require(
            port.isPotentialSink(),
            "External output must be a sink"
        );

        require(
            !port.isPotentialDriver(),
            "Output must not be a driver"
        );

        require(
            port.getRole().equals("SINK"),
            "Incorrect output role"
        );

        require(
            port.getBit(0).equals(
                BitRef.signal(17)
            ),
            "Incorrect carry signal ID"
        );

        System.out.println("TEST 2 PASSED");

    }

    // ========================================
    // TEST 3: INOUT PORT
    // ========================================

    private static void testInoutPort() {

        System.out.println();
        System.out.println(
            "TEST 3: INOUT PORT"
        );

        YosysPort port = new YosysPort(
            "data_bus",
            "inout",
            List.of(
                BitRef.signal(100),
                BitRef.signal(101),
                BitRef.signal(102),
                BitRef.signal(103),
                BitRef.signal(104),
                BitRef.signal(105),
                BitRef.signal(106),
                BitRef.signal(107)
            )
        );

        port.displayDetails();

        require(
            port.getWidth() == 8,
            "Expected eight-bit bus"
        );

        require(
            port.isInout(),
            "Expected inout direction"
        );

        require(
            port.isPotentialDriver()
            && port.isPotentialSink(),
            "Inout must support both roles"
        );

        require(
            port.getRole()
                .equals("BIDIRECTIONAL"),
            "Incorrect inout role"
        );

        System.out.println("TEST 3 PASSED");

    }

    // ========================================
    // TEST 4: CONSTANT CONNECTIONS
    // ========================================

    private static void testConstantPort() {

        System.out.println();
        System.out.println(
            "TEST 4: CONSTANT CONNECTIONS"
        );

        YosysPort port = new YosysPort(
            "constant_output",
            "output",
            List.of(
                BitRef.constant("0"),
                BitRef.constant("1"),
                BitRef.constant("x"),
                BitRef.constant("z"),
                BitRef.signal(30),
                BitRef.signal(30)
            )
        );

        port.displayDetails();

        require(
            port.getWidth() == 6,
            "Expected six connection bits"
        );

        require(
            port.getSignalIds().equals(
                Set.of(30)
            ),
            "Expected one unique signal"
        );

        require(
            port.getConstantConnectionCount() == 4,
            "Expected four constant bits"
        );

        require(
            port.getConstantDistribution()
                .equals(
                    Map.of(
                        "0", 1,
                        "1", 1,
                        "x", 1,
                        "z", 1
                    )
                ),
            "Constant distribution mismatch"
        );

        require(
            port.getBit(1).isConstant(),
            "Expected constant bit"
        );

        require(
            port.getBit(4).isSignal(),
            "Expected numeric signal"
        );

        System.out.println("TEST 4 PASSED");

    }

    // ========================================
    // TEST 5: BIT ORDERING AND OFFSET
    // ========================================

    private static void testBitOrdering() {

        System.out.println();
        System.out.println(
            "TEST 5: BIT ORDERING AND OFFSET"
        );

        List<BitRef> bits = List.of(
            BitRef.signal(40),
            BitRef.signal(41),
            BitRef.signal(42),
            BitRef.signal(43)
        );

        // Verilog declaration: [7:4]

        YosysPort descending = new YosysPort(
            "descending_bus",
            "input",
            bits,
            4,
            false,
            false
        );

        descending.displayDetails();

        require(
            descending.getDeclaredRange()
                .equals("[7:4]"),
            "Descending range mismatch"
        );

        require(
            descending.getVerilogIndex(0) == 4,
            "Expected index 4"
        );

        require(
            descending.getVerilogIndex(3) == 7,
            "Expected index 7"
        );

        require(
            descending.getBitByVerilogIndex(7)
                .equals(BitRef.signal(43)),
            "Descending bit access mismatch"
        );

        // Verilog declaration: [0:3]

        YosysPort ascending = new YosysPort(
            "ascending_bus",
            "input",
            bits,
            0,
            true,
            true
        );

        ascending.displayDetails();

        require(
            ascending.getDeclaredRange()
                .equals("[0:3]"),
            "Ascending range mismatch"
        );

        require(
            ascending.getVerilogIndex(0) == 3,
            "Expected index 3"
        );

        require(
            ascending.getVerilogIndex(3) == 0,
            "Expected index 0"
        );

        require(
            ascending.getBitByVerilogIndex(0)
                .equals(BitRef.signal(43)),
            "Ascending bit access mismatch"
        );

        require(
            ascending.isSigned(),
            "Signed property not preserved"
        );

        // Verify original JSON array order

        require(
            ascending.getBits().equals(bits),
            "Original bit order was modified"
        );

        // Support negative Verilog indices

        YosysPort negativeRange = new YosysPort(
            "negative_bus",
            "input",
            bits,
            -2,
            false,
            false
        );

        require(
            negativeRange.getDeclaredRange()
                .equals("[1:-2]"),
            "Negative offset mismatch"
        );

        require(
            negativeRange.getVerilogIndex(0) == -2,
            "Negative index mismatch"
        );

        System.out.println(
            "Descending bit ordering verified"
        );

        System.out.println(
            "Ascending bit ordering verified"
        );

        System.out.println(
            "Signed property verified"
        );

        System.out.println(
            "Negative offset verified"
        );

        System.out.println("TEST 5 PASSED");

    }

    // ========================================
    // TEST 6: ENCAPSULATION
    // ========================================

    private static void testEncapsulation() {

        System.out.println();
        System.out.println(
            "TEST 6: ENCAPSULATION"
        );

        List<BitRef> originalBits =
                new ArrayList<>();

        originalBits.add(
            BitRef.signal(60)
        );

        originalBits.add(
            BitRef.signal(61)
        );

        YosysPort port = new YosysPort(
            "protected_port",
            "input",
            originalBits
        );

        // Modify original collection

        originalBits.clear();

        require(
            port.getWidth() == 2,
            "Stored port bits were modified"
        );

        boolean modificationBlocked = false;

        try {

            port.getBits().add(
                BitRef.signal(99)
            );

        } catch (
                UnsupportedOperationException e) {

            modificationBlocked = true;

        }

        require(
            modificationBlocked,
            "Port bits must be protected"
        );

        modificationBlocked = false;

        try {

            port.getSignalIds().clear();

        } catch (
                UnsupportedOperationException e) {

            modificationBlocked = true;

        }

        require(
            modificationBlocked,
            "Signal ID set must be protected"
        );

        System.out.println(
            "Original list changes blocked"
        );

        System.out.println(
            "Direct bit modifications blocked"
        );

        System.out.println(
            "Signal ID set modifications blocked"
        );

        System.out.println("TEST 6 PASSED");

    }

    // ========================================
    // TEST 7: INPUT VALIDATION
    // ========================================

    private static void testInputValidation() {

        System.out.println();
        System.out.println(
            "TEST 7: INPUT VALIDATION"
        );

        boolean invalidNameRejected = false;

        try {

            new YosysPort(
                "",
                "input",
                List.of(BitRef.signal(1))
            );

        } catch (IllegalArgumentException e) {

            invalidNameRejected = true;

        }

        require(
            invalidNameRejected,
            "Empty port name accepted"
        );

        boolean invalidDirectionRejected = false;

        try {

            new YosysPort(
                "invalid_port",
                "invalid_direction",
                List.of(BitRef.signal(1))
            );

        } catch (IllegalArgumentException e) {

            invalidDirectionRejected = true;

        }

        require(
            invalidDirectionRejected,
            "Invalid direction accepted"
        );

        boolean emptyBitsRejected = false;

        try {

            new YosysPort(
                "empty_port",
                "input",
                List.of()
            );

        } catch (IllegalArgumentException e) {

            emptyBitsRejected = true;

        }

        require(
            emptyBitsRejected,
            "Empty bit list accepted"
        );

        YosysPort port = new YosysPort(
            "valid_port",
            "input",
            List.of(BitRef.signal(70))
        );

        boolean invalidIndexRejected = false;

        try {

            port.getBitByVerilogIndex(5);

        } catch (IndexOutOfBoundsException e) {

            invalidIndexRejected = true;

        }

        require(
            invalidIndexRejected,
            "Invalid bit index accepted"
        );

        YosysPort unknownPort = new YosysPort(
            "unknown_port",
            "unknown",
            List.of(BitRef.signal(71))
        );

        require(
            unknownPort.isUnknown()
            && !unknownPort.isPotentialDriver()
            && !unknownPort.isPotentialSink(),
            "Unknown direction handling failed"
        );

        System.out.println(
            "Empty port name rejected"
        );

        System.out.println(
            "Invalid direction rejected"
        );

        System.out.println(
            "Empty bit list rejected"
        );

        System.out.println(
            "Invalid bit index rejected"
        );

        System.out.println(
            "Unknown direction handled"
        );

        System.out.println("TEST 7 PASSED");

    }

    // ========================================
    // TEST 8: ACTUAL ALU PORT MODEL
    // ========================================

    private static void testAluPorts() {

        System.out.println();
        System.out.println(
            "TEST 8: ALU PORT MODEL"
        );

        List<YosysPort> ports =
                new ArrayList<>();

        ports.add(
            new YosysPort(
                "a",
                "input",
                List.of(
                    BitRef.signal(2),
                    BitRef.signal(3),
                    BitRef.signal(4),
                    BitRef.signal(5)
                )
            )
        );

        ports.add(
            new YosysPort(
                "b",
                "input",
                List.of(
                    BitRef.signal(6),
                    BitRef.signal(7),
                    BitRef.signal(8),
                    BitRef.signal(9)
                )
            )
        );

        ports.add(
            new YosysPort(
                "opcode",
                "input",
                List.of(
                    BitRef.signal(10),
                    BitRef.signal(11),
                    BitRef.signal(12)
                )
            )
        );

        ports.add(
            new YosysPort(
                "result",
                "output",
                List.of(
                    BitRef.signal(13),
                    BitRef.signal(14),
                    BitRef.signal(15),
                    BitRef.signal(16)
                )
            )
        );

        ports.add(
            new YosysPort(
                "carry",
                "output",
                List.of(
                    BitRef.signal(17)
                )
            )
        );

        ports.add(
            new YosysPort(
                "zero",
                "output",
                List.of(
                    BitRef.signal(18)
                )
            )
        );

        ports.add(
            new YosysPort(
                "overflow",
                "output",
                List.of(
                    BitRef.signal(19)
                )
            )
        );

        int inputPorts = 0;

        int outputPorts = 0;

        int inoutPorts = 0;

        int inputBits = 0;

        int outputBits = 0;

        int inoutBits = 0;

        int constantBits = 0;

        Set<Integer> signalIds =
                new LinkedHashSet<>();

        System.out.println();
        System.out.println(
            "ALU EXTERNAL PORTS"
        );

        System.out.println(
            "----------------------------------------"
        );

        for (YosysPort port : ports) {

            System.out.println(
                port.getName()
                + " | "
                + port.getDirection()
                + " | Width: "
                + port.getWidth()
                + " | Role: "
                + port.getRole()
                + " | Signals: "
                + port.getSignalIds()
            );

            if (port.isInput()) {

                inputPorts++;

                inputBits += port.getWidth();

            } else if (port.isOutput()) {

                outputPorts++;

                outputBits += port.getWidth();

            } else if (port.isInout()) {

                inoutPorts++;

                inoutBits += port.getWidth();

            }

            signalIds.addAll(
                port.getSignalIds()
            );

            constantBits +=
                port.getConstantConnectionCount();

        }

        System.out.println();
        System.out.println(
            "ALU PORT SUMMARY"
        );

        System.out.println(
            "========================================"
        );

        System.out.println(
            "Total external ports: "
            + ports.size()
        );

        System.out.println(
            "Input ports: " + inputPorts
        );

        System.out.println(
            "Output ports: " + outputPorts
        );

        System.out.println(
            "Inout ports: " + inoutPorts
        );

        System.out.println(
            "Input bits: " + inputBits
        );

        System.out.println(
            "Output bits: " + outputBits
        );

        System.out.println(
            "Inout bits: " + inoutBits
        );

        System.out.println(
            "Total port bits: "
            + (inputBits + outputBits + inoutBits)
        );

        System.out.println(
            "Unique external signal IDs: "
            + signalIds.size()
        );

        System.out.println(
            "Constant port bits: "
            + constantBits
        );

        require(
            ports.size() == 7,
            "Expected seven ALU ports"
        );

        require(
            inputPorts == 3
            && outputPorts == 4
            && inoutPorts == 0,
            "ALU port direction counts mismatch"
        );

        require(
            inputBits == 11,
            "Expected eleven input bits"
        );

        require(
            outputBits == 7,
            "Expected seven output bits"
        );

        require(
            inoutBits == 0,
            "Unexpected inout bits"
        );

        require(
            signalIds.size() == 18,
            "Expected eighteen external signals"
        );

        require(
            constantBits == 0,
            "Unexpected constant port bits"
        );

        System.out.println();

        System.out.println(
            "ALU reference statistics: MATCHED"
        );

        System.out.println("TEST 8 PASSED");

    }

    // ========================================
    // MAIN TEST PROGRAM
    // ========================================

    public static void main(String[] args) {

        System.out.println(
            "========================================"
        );

        System.out.println(
            "SILICONROUTE V12 - YOSYS PORT MODEL"
        );

        System.out.println(
            "========================================"
        );

        testInputPort();

        testOutputPort();

        testInoutPort();

        testConstantPort();

        testBitOrdering();

        testEncapsulation();

        testInputValidation();

        testAluPorts();

        System.out.println();

        System.out.println(
            "========================================"
        );

        System.out.println(
            "ALL 8 YOSYS PORT TESTS PASSED!"
        );

        System.out.println(
            "YOSYS PORT MODEL READY"
        );

        System.out.println(
            "========================================"
        );

    }

}