package com.siliconroute.eda;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

public class YosysCell {

	// ========================================
	// NESTED CLASS: BIT REFERENCE
	// ========================================

	public static final class BitRef {

		private final Integer signalId;

		private final String constant;

		private BitRef(Integer signalId, String constant) {

			this.signalId = signalId;
			this.constant = constant;

		}

		// Create a numeric signal reference

		public static BitRef signal(int id) {

			if (id < 0) {

				throw new IllegalArgumentException("Signal ID cannot be negative");

			}

			return new BitRef(id, null);

		}

		// Create a constant reference

		public static BitRef constant(String value) {

			if (!Set.of("0", "1", "x", "z").contains(Objects.requireNonNull(value))) {

				throw new IllegalArgumentException("Invalid constant: " + value);

			}

			return new BitRef(null, value);

		}

		public boolean isSignal() {

			return signalId != null;

		}

		public boolean isConstant() {

			return constant != null;

		}

		public Integer getSignalId() {

			return signalId;

		}

		public String getConstant() {

			return constant;

		}

		@Override
		public String toString() {

			if (isSignal()) {

				return "SIGNAL(" + signalId + ")";

			}

			return "CONST(" + constant + ")";

		}

		@Override
		public boolean equals(Object obj) {

			if (this == obj) {

				return true;

			}

			if (!(obj instanceof BitRef other)) {

				return false;

			}

			return Objects.equals(signalId, other.signalId) && Objects.equals(constant, other.constant);

		}

		@Override
		public int hashCode() {

			return Objects.hash(signalId, constant);

		}

	}

	// ========================================
	// CELL ATTRIBUTES
	// ========================================

	private final String name;

	private final String type;

	private final Map<String, String> pinDirections;

	private final Map<String, List<BitRef>> connections;

	// ========================================
	// CONSTRUCTOR
	// ========================================

	public YosysCell(String name, String type, Map<String, String> pinDirections,
			Map<String, List<BitRef>> connections) {

		this.name = requireText(name, "Cell name");

		this.type = requireText(type, "Cell type");

		Objects.requireNonNull(pinDirections, "Pin directions cannot be null");

		Objects.requireNonNull(connections, "Connections cannot be null");

		Map<String, String> directionCopy = new LinkedHashMap<>();

		for (Map.Entry<String, String> entry : pinDirections.entrySet()) {

			String pin = requireText(entry.getKey(), "Pin name");

			String direction = entry.getValue();

			if (direction == null || !Set.of("input", "output", "inout", "unknown").contains(direction)) {

				direction = "unknown";

			}

			directionCopy.put(pin, direction);

		}

		Map<String, List<BitRef>> connectionCopy = new LinkedHashMap<>();

		for (Map.Entry<String, List<BitRef>> entry : connections.entrySet()) {

			String pin = requireText(entry.getKey(), "Connection pin name");

			List<BitRef> bits = List.copyOf(entry.getValue());

			connectionCopy.put(pin, bits);

			directionCopy.putIfAbsent(pin, "unknown");

		}

		this.pinDirections = Collections.unmodifiableMap(directionCopy);

		this.connections = Collections.unmodifiableMap(connectionCopy);

	}

	// ========================================
	// BASIC GETTERS
	// ========================================

	public String getName() {

		return name;

	}

	public String getType() {

		return type;

	}

	public Map<String, String> getPinDirections() {

		return pinDirections;

	}

	public Map<String, List<BitRef>> getConnections() {

		return connections;

	}

	// ========================================
	// PIN INFORMATION
	// ========================================

	public String getPinDirection(String pin) {

		return pinDirections.getOrDefault(pin, "unknown");

	}

	public List<BitRef> getPinConnection(String pin) {

		return connections.getOrDefault(pin, List.of());

	}

	public List<String> getInputPins() {

		return getPinsByDirection("input");

	}

	public List<String> getOutputPins() {

		return getPinsByDirection("output");

	}

	public List<String> getInoutPins() {

		return getPinsByDirection("inout");

	}

	public List<String> getUnknownPins() {

		return getPinsByDirection("unknown");

	}

	private List<String> getPinsByDirection(String direction) {

		List<String> pins = new ArrayList<>();

		for (Map.Entry<String, String> entry : pinDirections.entrySet()) {

			if (entry.getValue().equals(direction)) {

				pins.add(entry.getKey());

			}

		}

		return List.copyOf(pins);

	}

	public int getPinCount() {

		return pinDirections.size();

	}

	// ========================================
	// SIGNAL INFORMATION
	// ========================================

	public Set<Integer> getSignalIds() {

		Set<Integer> signalIds = new LinkedHashSet<>();

		for (List<BitRef> bits : connections.values()) {

			for (BitRef bit : bits) {

				if (bit.isSignal()) {

					signalIds.add(bit.getSignalId());

				}

			}

		}

		return Collections.unmodifiableSet(signalIds);

	}

	public int getTotalConnectionBits() {

		int total = 0;

		for (List<BitRef> bits : connections.values()) {

			total += bits.size();

		}

		return total;

	}

	// ========================================
	// CONSTANT INFORMATION
	// ========================================

	public int getConstantConnectionCount() {

		int count = 0;

		for (List<BitRef> bits : connections.values()) {

			for (BitRef bit : bits) {

				if (bit.isConstant()) {

					count++;

				}

			}

		}

		return count;

	}

	public Map<String, Integer> getConstantDistribution() {

		Map<String, Integer> counts = new LinkedHashMap<>();

		for (List<BitRef> bits : connections.values()) {

			for (BitRef bit : bits) {

				if (bit.isConstant()) {

					counts.merge(bit.getConstant(), 1, Integer::sum);

				}

			}

		}

		return Collections.unmodifiableMap(counts);

	}

	// ========================================
	// METADATA IDENTIFICATION
	// ========================================

	public boolean isMetadata() {

		return type.equals("$scopeinfo");

	}

	// ========================================
	// DISPLAY CELL DETAILS
	// ========================================

	public void displayDetails() {

		System.out.println();

		System.out.println("----------------------------------------");

		System.out.println("CELL NAME: " + name);

		System.out.println("CELL TYPE: " + type);

		System.out.println("----------------------------------------");

		System.out.println("Input pins: " + getInputPins());

		System.out.println("Output pins: " + getOutputPins());

		System.out.println("Inout pins: " + getInoutPins());

		System.out.println("Unknown pins: " + getUnknownPins());

		System.out.println();
		System.out.println("PIN CONNECTIONS");

		for (String pin : pinDirections.keySet()) {

			System.out.println(
					"  " + pin + " | Direction: " + getPinDirection(pin) + " | Bits: " + getPinConnection(pin));

		}

		System.out.println();

		System.out.println("Total pins: " + getPinCount());

		System.out.println("Total connection bits: " + getTotalConnectionBits());

		System.out.println("Unique signal IDs: " + getSignalIds());

		System.out.println("Constant connections: " + getConstantConnectionCount());

		System.out.println("Constant distribution: " + getConstantDistribution());

		System.out.println("Metadata cell: " + isMetadata());

	}

	// ========================================
	// VALIDATION HELPERS
	// ========================================

	private static String requireText(String value, String fieldName) {

		if (value == null || value.isBlank()) {

			throw new IllegalArgumentException(fieldName + " cannot be empty");

		}

		return value;

	}

	private static void require(boolean condition, String message) {

		if (!condition) {

			throw new IllegalStateException("TEST FAILED: " + message);

		}

	}

	// ========================================
	// TEST 1: NORMAL NAND CELL
	// ========================================

	private static void testNormalCell() {

		System.out.println();
		System.out.println("TEST 1: NORMAL NAND CELL");

		Map<String, String> directions = new LinkedHashMap<>();

		directions.put("A", "input");
		directions.put("B", "input");
		directions.put("Y", "output");

		Map<String, List<BitRef>> connections = new LinkedHashMap<>();

		connections.put("A", List.of(BitRef.signal(20)));

		connections.put("B", List.of(BitRef.signal(21)));

		connections.put("Y", List.of(BitRef.signal(22)));

		YosysCell cell = new YosysCell("NAND_1", "$_NAND_", directions, connections);

		cell.displayDetails();

		require(cell.getInputPins().size() == 2, "Expected two input pins");

		require(cell.getOutputPins().size() == 1, "Expected one output pin");

		require(cell.getPinCount() == 3, "Expected three pins");

		require(cell.getSignalIds().equals(Set.of(20, 21, 22)), "Signal IDs do not match");

		require(cell.getConstantConnectionCount() == 0, "Unexpected constant connection");

		require(!cell.isMetadata(), "NAND must not be metadata");

		System.out.println("TEST 1 PASSED");

	}

	// ========================================
	// TEST 2: CONSTANT CONNECTION
	// ========================================

	private static void testConstantCell() {

		System.out.println();
		System.out.println("TEST 2: CONSTANT CONNECTION");

		Map<String, String> directions = new LinkedHashMap<>();

		directions.put("A", "input");
		directions.put("B", "input");
		directions.put("Y", "output");

		Map<String, List<BitRef>> connections = new LinkedHashMap<>();

		connections.put("A", List.of(BitRef.signal(30)));

		connections.put("B", List.of(BitRef.constant("1")));

		connections.put("Y", List.of(BitRef.signal(31)));

		YosysCell cell = new YosysCell("AND_1", "$_AND_", directions, connections);

		cell.displayDetails();

		require(cell.getSignalIds().equals(Set.of(30, 31)), "Expected two unique signal IDs");

		require(cell.getConstantConnectionCount() == 1, "Expected one constant connection");

		require(cell.getConstantDistribution().equals(Map.of("1", 1)), "Constant distribution mismatch");

		require(cell.getPinConnection("B").get(0).isConstant(), "Pin B must be a constant");

		require(!BitRef.signal(1).equals(BitRef.constant("1")), "Signal and constant must differ");

		System.out.println("TEST 2 PASSED");

	}

	// ========================================
	// TEST 3: MULTI-BIT CONNECTIONS
	// ========================================

	private static void testMultiBitCell() {

		System.out.println();
		System.out.println("TEST 3: MULTI-BIT CONNECTIONS");

		Map<String, String> directions = new LinkedHashMap<>();

		directions.put("A", "input");
		directions.put("B", "input");
		directions.put("Y", "output");

		Map<String, List<BitRef>> connections = new LinkedHashMap<>();

		connections.put("A", List.of(BitRef.signal(40), BitRef.signal(41), BitRef.signal(42), BitRef.signal(43)));

		connections.put("B",
				List.of(BitRef.signal(40), BitRef.constant("0"), BitRef.constant("x"), BitRef.constant("z")));

		connections.put("Y", List.of(BitRef.signal(50), BitRef.signal(51), BitRef.signal(52), BitRef.signal(53)));

		YosysCell cell = new YosysCell("MULTIBIT_AND_1", "$and", directions, connections);

		cell.displayDetails();

		require(cell.getTotalConnectionBits() == 12, "Expected 12 connection bits");

		require(cell.getSignalIds().size() == 8, "Expected eight unique signal IDs");

		require(cell.getConstantConnectionCount() == 3, "Expected three constant connections");

		require(cell.getConstantDistribution().equals(Map.of("0", 1, "x", 1, "z", 1)),
				"Constant distribution mismatch");

		require(cell.getPinConnection("A").size() == 4, "Expected four-bit input A");

		System.out.println("TEST 3 PASSED");

	}

	// ========================================
	// TEST 4: METADATA FILTERING
	// ========================================

	private static void testMetadataCell() {

		System.out.println();
		System.out.println("TEST 4: METADATA IDENTIFICATION");

		YosysCell cell = new YosysCell("FA0", "$scopeinfo", Map.of(), Map.of());

		cell.displayDetails();

		require(cell.isMetadata(), "Expected metadata cell");

		require(cell.getPinCount() == 0, "Metadata test cell has no pins");

		System.out.println("TEST 4 PASSED");

	}

	// ========================================
	// TEST 5: ENCAPSULATION
	// ========================================

	private static void testEncapsulation() {

		System.out.println();
		System.out.println("TEST 5: ENCAPSULATION");

		Map<String, String> directions = new LinkedHashMap<>();

		directions.put("A", "input");

		List<BitRef> bits = new ArrayList<>();

		bits.add(BitRef.signal(60));

		Map<String, List<BitRef>> connections = new LinkedHashMap<>();

		connections.put("A", bits);

		YosysCell cell = new YosysCell("PROTECTED_CELL", "$_NOT_", directions, connections);

		// Modify the original collections

		directions.put("A", "output");

		bits.add(BitRef.signal(61));

		connections.clear();

		// The stored cell must remain unchanged

		require(cell.getPinDirection("A").equals("input"), "Pin direction was modified");

		require(cell.getPinConnection("A").size() == 1, "Stored connection was modified");

		boolean modificationBlocked = false;

		try {

			cell.getConnections().clear();

		} catch (UnsupportedOperationException e) {

			modificationBlocked = true;

		}

		require(modificationBlocked, "Connection map must be protected");

		modificationBlocked = false;

		try {

			cell.getPinConnection("A").add(BitRef.signal(99));

		} catch (UnsupportedOperationException e) {

			modificationBlocked = true;

		}

		require(modificationBlocked, "Connection list must be protected");

		System.out.println("Original collection changes blocked");

		System.out.println("Direct connection changes blocked");

		System.out.println("TEST 5 PASSED");

	}

	// ========================================
	// TEST 6: INPUT VALIDATION
	// ========================================

	private static void testInputValidation() {

		System.out.println();
		System.out.println("TEST 6: INPUT VALIDATION");

		boolean invalidSignalRejected = false;

		try {

			BitRef.signal(-5);

		} catch (IllegalArgumentException e) {

			invalidSignalRejected = true;

		}

		require(invalidSignalRejected, "Negative signal ID was accepted");

		boolean invalidConstantRejected = false;

		try {

			BitRef.constant("2");

		} catch (IllegalArgumentException e) {

			invalidConstantRejected = true;

		}

		require(invalidConstantRejected, "Invalid constant was accepted");

		boolean invalidNameRejected = false;

		try {

			new YosysCell("", "$_AND_", Map.of(), Map.of());

		} catch (IllegalArgumentException e) {

			invalidNameRejected = true;

		}

		require(invalidNameRejected, "Empty cell name was accepted");

		YosysCell unknownDirectionCell = new YosysCell("UNKNOWN_PIN_CELL", "CUSTOM_CELL", Map.of(),
				Map.of("P", List.of(BitRef.signal(70))));

		require(unknownDirectionCell.getUnknownPins().equals(List.of("P")), "Missing direction was not detected");

		System.out.println("Invalid signal ID rejected");

		System.out.println("Invalid constant rejected");

		System.out.println("Empty cell name rejected");

		System.out.println("Unknown pin direction detected");

		System.out.println("TEST 6 PASSED");

	}

	// ========================================
	// MAIN TEST PROGRAM
	// ========================================

	public static void main(String[] args) {

		System.out.println("========================================");

		System.out.println("SILICONROUTE V12 - YOSYS CELL MODEL");

		System.out.println("========================================");

		testNormalCell();

		testConstantCell();

		testMultiBitCell();

		testMetadataCell();

		testEncapsulation();

		testInputValidation();

		System.out.println();

		System.out.println("========================================");

		System.out.println("ALL 6 YOSYS CELL TESTS PASSED!");

		System.out.println("YOSYS CELL MODEL READY");

		System.out.println("========================================");

	}

}