package com.siliconroute.eda;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import com.siliconroute.eda.YosysCell.BitRef;

public class YosysNet {

	// ========================================
	// ENDPOINT TYPES
	// ========================================

	public enum EndpointType {

		PORT, CELL

	}

	// ========================================
	// ELECTRICAL ROLES
	// ========================================

	public enum Role {

		DRIVER, SINK, BIDIRECTIONAL, UNKNOWN

	}

	// ========================================
	// NET CONNECTIVITY STATUS
	// ========================================

	public enum NetStatus {

		NORMAL, MULTIPLE_DRIVERS, UNDRIVEN, UNUSED, EMPTY, BIDIRECTIONAL, UNKNOWN_DIRECTION, CONSTANT, UNKNOWN_CONSTANT,
		HIGH_IMPEDANCE, CONSTANT_DRIVER_CONFLICT

	}

	// ========================================
	// ENDPOINT RECORD
	// ========================================

	public record Endpoint(

			EndpointType type, String ownerName, String pinName, int bitPosition, int declaredIndex, String direction,
			BitRef bit

	) {

		// Compact record constructor

		public Endpoint {

			Objects.requireNonNull(type, "Endpoint type cannot be null");

			Objects.requireNonNull(bit, "Endpoint bit cannot be null");

			if (ownerName == null || ownerName.isBlank()) {

				throw new IllegalArgumentException("Endpoint owner cannot be empty");

			}

			if (pinName == null || pinName.isBlank()) {

				throw new IllegalArgumentException("Pin name cannot be empty");

			}

			if (bitPosition < 0) {

				throw new IllegalArgumentException("Bit position cannot be negative");

			}

			if (direction == null || !Set.of("input", "output", "inout", "unknown").contains(direction)) {

				throw new IllegalArgumentException("Invalid endpoint direction");

			}

		}

		// ====================================
		// CREATE ENDPOINT FROM YOSYS PORT
		// ====================================

		public static Endpoint fromPort(YosysPort port, int position) {

			Objects.requireNonNull(port);

			return new Endpoint(

					EndpointType.PORT,

					port.getName(),

					port.getName(),

					position,

					port.getVerilogIndex(position),

					port.getDirection(),

					port.getBit(position)

			);

		}

		// ====================================
		// CREATE ENDPOINT FROM YOSYS CELL
		// ====================================

		public static Endpoint fromCell(YosysCell cell, String pinName, int position) {

			Objects.requireNonNull(cell);

			List<BitRef> connection = cell.getConnections().get(pinName);

			if (connection == null) {

				throw new IllegalArgumentException("Pin not found: " + pinName);

			}

			String direction = cell.getPinDirection(pinName);

			if (direction == null) {

				direction = "unknown";

			}

			return new Endpoint(

					EndpointType.CELL,

					cell.getName(),

					pinName,

					position,

					position,

					direction,

					connection.get(position)

			);

		}

		// ====================================
		// DETERMINE ELECTRICAL ROLE
		// ====================================

		public Role getRole() {

			if (direction.equals("inout")) {

				return Role.BIDIRECTIONAL;

			}

			if (direction.equals("unknown")) {

				return Role.UNKNOWN;

			}

			if (type == EndpointType.PORT) {

				if (direction.equals("input")) {

					return Role.DRIVER;

				}

				return Role.SINK;

			}

			if (direction.equals("output")) {

				return Role.DRIVER;

			}

			return Role.SINK;

		}

		// ====================================
		// POTENTIAL ELECTRICAL ROLES
		// ====================================

		public boolean isPotentialDriver() {

			return getRole() == Role.DRIVER || getRole() == Role.BIDIRECTIONAL;

		}

		public boolean isPotentialSink() {

			return getRole() == Role.SINK || getRole() == Role.BIDIRECTIONAL;

		}

		// ====================================
		// ENDPOINT DISPLAY NAME
		// ====================================

		public String getDisplayName() {

			if (type == EndpointType.PORT) {

				return "PORT " + ownerName + "[" + declaredIndex + "]";

			}

			return "CELL " + ownerName + "." + pinName + "[" + bitPosition + "]";

		}

	}

	// ========================================
	// NET ATTRIBUTES
	// ========================================

	private final BitRef bit;

	private final Set<String> aliases;

	private final Set<Endpoint> endpoints;

	// ========================================
	// CONSTRUCTOR
	// ========================================

	public YosysNet(BitRef bit) {

		this.bit = Objects.requireNonNull(bit, "Net bit cannot be null");

		this.aliases = new LinkedHashSet<>();

		this.endpoints = new LinkedHashSet<>();

	}

	// ========================================
	// BASIC GETTERS
	// ========================================

	public BitRef getBit() {

		return bit;

	}

	public boolean isSignalNet() {

		return bit.isSignal();

	}

	public boolean isConstantNet() {

		return bit.isConstant();

	}

	public int getSignalId() {

		if (!isSignalNet()) {

			throw new IllegalStateException("Constant net has no numeric signal ID");

		}

		return bit.getSignalId();

	}

	public String getConstantValue() {

		if (!isConstantNet()) {

			throw new IllegalStateException("Numeric signal is not a constant");

		}

		return bit.getConstant();

	}

	// ========================================
	// NET NAME
	// ========================================

	public String getName() {

		if (!aliases.isEmpty()) {

			return aliases.iterator().next();

		}

		if (isSignalNet()) {

			return "NET_" + getSignalId();

		}

		return "CONST_" + getConstantValue();

	}

	// ========================================
	// NET ALIASES
	// ========================================

	public boolean addAlias(String alias) {

		if (alias == null || alias.isBlank()) {

			throw new IllegalArgumentException("Net alias cannot be empty");

		}

		return aliases.add(alias);

	}

	public Set<String> getAliases() {

		return Collections.unmodifiableSet(

				new LinkedHashSet<>(aliases)

		);

	}

	public int getAliasCount() {

		return aliases.size();

	}

	// ========================================
	// ADD ENDPOINT
	// ========================================

	public boolean addEndpoint(Endpoint endpoint) {

		Objects.requireNonNull(endpoint);

		// Endpoint must belong to this signal

		if (!bit.equals(endpoint.bit())) {

			throw new IllegalArgumentException("Endpoint signal does not match net");

		}

		// Detect repeated or conflicting
		// definitions of the same endpoint

		for (Endpoint existing : endpoints) {

			boolean sameLocation =

					existing.type() == endpoint.type()

							&& existing.ownerName().equals(endpoint.ownerName())

							&& existing.pinName().equals(endpoint.pinName())

							&& existing.bitPosition() == endpoint.bitPosition();

			if (sameLocation) {

				if (existing.equals(endpoint)) {

					return false;

				}

				throw new IllegalArgumentException("Conflicting endpoint definition: " + endpoint.getDisplayName());

			}

		}

		return endpoints.add(endpoint);

	}

	// ========================================
	// ADD PORT ENDPOINT
	// ========================================

	public boolean addPortEndpoint(YosysPort port, int position) {

		return addEndpoint(

				Endpoint.fromPort(port, position)

		);

	}

	// ========================================
	// ADD CELL ENDPOINT
	// ========================================

	public boolean addCellEndpoint(YosysCell cell, String pinName, int position) {

		return addEndpoint(

				Endpoint.fromCell(cell, pinName, position)

		);

	}

	// ========================================
	// GET ALL ENDPOINTS
	// ========================================

	public Set<Endpoint> getEndpoints() {

		return Collections.unmodifiableSet(

				new LinkedHashSet<>(endpoints)

		);

	}

	public int getEndpointCount() {

		return endpoints.size();

	}

	// ========================================
	// FILTER ENDPOINTS BY ROLE
	// ========================================

	private List<Endpoint> getEndpointsByRole(Role role) {

		List<Endpoint> result = new ArrayList<>();

		for (Endpoint endpoint : endpoints) {

			if (endpoint.getRole() == role) {

				result.add(endpoint);

			}

		}

		return List.copyOf(result);

	}

	// ========================================
	// DRIVER ENDPOINTS
	// ========================================

	public List<Endpoint> getDrivers() {

		return getEndpointsByRole(Role.DRIVER);

	}

	// ========================================
	// SINK ENDPOINTS
	// ========================================

	public List<Endpoint> getSinks() {

		return getEndpointsByRole(Role.SINK);

	}

	// ========================================
	// BIDIRECTIONAL ENDPOINTS
	// ========================================

	public List<Endpoint> getBidirectionalEndpoints() {

		return getEndpointsByRole(Role.BIDIRECTIONAL);

	}

	// ========================================
	// UNKNOWN ENDPOINTS
	// ========================================

	public List<Endpoint> getUnknownEndpoints() {

		return getEndpointsByRole(Role.UNKNOWN);

	}

	// ========================================
	// ENDPOINT COUNTS
	// ========================================

	public int getDriverCount() {

		return getDrivers().size();

	}

	public int getSinkCount() {

		return getSinks().size();

	}

	public int getBidirectionalCount() {

		return getBidirectionalEndpoints().size();

	}

	public int getUnknownCount() {

		return getUnknownEndpoints().size();

	}

	// ========================================
	// FAN-OUT
	// ========================================

	public int getFanOut() {

		return getSinkCount();

	}

	public int getPotentialFanOut() {

		return getSinkCount() + getBidirectionalCount();

	}

	// ========================================
	// CONSTANT SOURCE IDENTIFICATION
	// ========================================

	public boolean hasConstantSource() {

		if (!isConstantNet()) {

			return false;

		}

		String value = getConstantValue();

		return value.equals("0") || value.equals("1");

	}

	// ========================================
	// EFFECTIVE KNOWN SOURCE COUNT
	// ========================================

	public int getKnownSourceCount() {

		int count = getDriverCount();

		if (hasConstantSource()) {

			count++;

		}

		return count;

	}

	// ========================================
	// MULTIPLE DRIVER DETECTION
	// ========================================

	public boolean hasMultipleDrivers() {

		return getKnownSourceCount() > 1;

	}

	// ========================================
	// UNDRIVEN SIGNAL DETECTION
	// ========================================

	public boolean isUndriven() {

		return isSignalNet()

				&& getDriverCount() == 0

				&& getSinkCount() > 0

				&& getBidirectionalCount() == 0

				&& getUnknownCount() == 0;

	}

	// ========================================
	// UNUSED DRIVEN SIGNAL DETECTION
	// ========================================

	public boolean isUnused() {

		return isSignalNet()

				&& getDriverCount() > 0

				&& getSinkCount() == 0

				&& getBidirectionalCount() == 0

				&& getUnknownCount() == 0;

	}

	// ========================================
	// NET STATUS ANALYSIS
	// ========================================

	public NetStatus getStatus() {

		if (isConstantNet()) {

			if (getDriverCount() > 0) {

				return NetStatus.CONSTANT_DRIVER_CONFLICT;

			}

			if (getUnknownCount() > 0) {

				return NetStatus.UNKNOWN_DIRECTION;

			}

			if (getBidirectionalCount() > 0) {

				return NetStatus.BIDIRECTIONAL;

			}

			String value = getConstantValue();

			if (value.equals("x")) {

				return NetStatus.UNKNOWN_CONSTANT;

			}

			if (value.equals("z")) {

				return NetStatus.HIGH_IMPEDANCE;

			}

			return NetStatus.CONSTANT;

		}

		if (endpoints.isEmpty()) {

			return NetStatus.EMPTY;

		}

		if (hasMultipleDrivers()) {

			return NetStatus.MULTIPLE_DRIVERS;

		}

		if (getUnknownCount() > 0) {

			return NetStatus.UNKNOWN_DIRECTION;

		}

		if (getBidirectionalCount() > 0) {

			return NetStatus.BIDIRECTIONAL;

		}

		if (isUndriven()) {

			return NetStatus.UNDRIVEN;

		}

		if (isUnused()) {

			return NetStatus.UNUSED;

		}

		return NetStatus.NORMAL;

	}

	// ========================================
	// DISPLAY NET DETAILS
	// ========================================

	public void displayDetails() {

		System.out.println();

		System.out.println("----------------------------------------");

		System.out.println("NET NAME: " + getName());

		System.out.println("----------------------------------------");

		System.out.println("Bit reference: " + bit);

		System.out.println("Aliases: " + aliases);

		System.out.println("Alias count: " + getAliasCount());

		System.out.println("Total endpoints: " + getEndpointCount());

		System.out.println("Driver endpoints: " + getDriverCount());

		System.out.println("Sink endpoints: " + getSinkCount());

		System.out.println("Bidirectional endpoints: " + getBidirectionalCount());

		System.out.println("Unknown endpoints: " + getUnknownCount());

		System.out.println("Constant source: " + hasConstantSource());

		System.out.println("Known source count: " + getKnownSourceCount());

		System.out.println("Fan-out: " + getFanOut());

		System.out.println("Potential fan-out: " + getPotentialFanOut());

		System.out.println();

		System.out.println("CONNECTED ENDPOINTS");

		for (Endpoint endpoint : endpoints) {

			System.out.println(

					"  -> " + endpoint.getDisplayName() + " | " + endpoint.direction() + " | " + endpoint.getRole()

			);

		}

		System.out.println();

		System.out.println("Multiple drivers: " + hasMultipleDrivers());

		System.out.println("Undriven: " + isUndriven());

		System.out.println("Unused: " + isUnused());

		System.out.println("Net status: " + getStatus());

	}

	// ========================================
	// TEST VALIDATION HELPER
	// ========================================

	private static void require(boolean condition, String message) {

		if (!condition) {

			throw new IllegalStateException("TEST FAILED: " + message);

		}

	}

	// ========================================
	// TEST ENDPOINT HELPER
	// ========================================

	private static Endpoint cellEndpoint(String cellName, String pinName, String direction, BitRef bit) {

		return new Endpoint(

				EndpointType.CELL,

				cellName,

				pinName,

				0,

				0,

				direction,

				bit

		);

	}

	// ========================================
	// TEST 1: NORMAL NET
	// ========================================

	private static void testNormalNet() {

		System.out.println();

		System.out.println("TEST 1: NORMAL NET");

		BitRef signal = BitRef.signal(20);

		YosysNet net = new YosysNet(signal);

		net.addAlias("internal_sum");

		net.addEndpoint(

				cellEndpoint("AND_1", "Y", "output", signal)

		);

		net.addEndpoint(

				cellEndpoint("NAND_2", "A", "input", signal)

		);

		net.displayDetails();

		require(net.getDriverCount() == 1, "Expected one driver");

		require(net.getSinkCount() == 1, "Expected one sink");

		require(net.getEndpointCount() == 2, "Expected two endpoints");

		require(net.getStatus() == NetStatus.NORMAL, "Expected normal net");

		System.out.println("TEST 1 PASSED");

	}

	// ========================================
	// TEST 2: FAN-OUT
	// ========================================

	private static void testFanOut() {

		System.out.println();

		System.out.println("TEST 2: FAN-OUT");

		BitRef signal = BitRef.signal(21);

		YosysNet net = new YosysNet(signal);

		net.addEndpoint(

				cellEndpoint("AND_1", "Y", "output", signal)

		);

		net.addEndpoint(

				cellEndpoint("NAND_2", "A", "input", signal)

		);

		net.addEndpoint(

				cellEndpoint("XOR_3", "B", "input", signal)

		);

		net.addEndpoint(

				cellEndpoint("OR_4", "A", "input", signal)

		);

		net.displayDetails();

		require(net.getDriverCount() == 1, "Expected one driver");

		require(net.getFanOut() == 3, "Expected fan-out of three");

		require(net.getEndpointCount() == 4, "Expected four endpoints");

		require(net.getStatus() == NetStatus.NORMAL, "Fan-out net must be normal");

		System.out.println("TEST 2 PASSED");

	}

	// ========================================
	// TEST 3: MULTIPLE DRIVERS
	// ========================================

	private static void testMultipleDrivers() {

		System.out.println();

		System.out.println("TEST 3: MULTIPLE DRIVERS");

		BitRef signal = BitRef.signal(22);

		YosysNet net = new YosysNet(signal);

		net.addEndpoint(

				cellEndpoint("AND_1", "Y", "output", signal)

		);

		net.addEndpoint(

				cellEndpoint("OR_2", "Y", "output", signal)

		);

		net.addEndpoint(

				cellEndpoint("XOR_3", "A", "input", signal)

		);

		net.displayDetails();

		require(net.getDriverCount() == 2, "Expected two drivers");

		require(net.hasMultipleDrivers(), "Multiple drivers not detected");

		require(net.getStatus() == NetStatus.MULTIPLE_DRIVERS, "Incorrect multiple driver status");

		System.out.println("TEST 3 PASSED");

	}

	// ========================================
	// TEST 4: UNDRIVEN NET
	// ========================================

	private static void testUndrivenNet() {

		System.out.println();

		System.out.println("TEST 4: UNDRIVEN NET");

		BitRef signal = BitRef.signal(23);

		YosysNet net = new YosysNet(signal);

		net.addEndpoint(

				cellEndpoint("NAND_1", "A", "input", signal)

		);

		net.addEndpoint(

				cellEndpoint("XOR_2", "B", "input", signal)

		);

		net.displayDetails();

		require(net.getDriverCount() == 0, "Expected zero drivers");

		require(net.getSinkCount() == 2, "Expected two sinks");

		require(net.isUndriven(), "Undriven net not detected");

		require(net.getStatus() == NetStatus.UNDRIVEN, "Incorrect undriven status");

		System.out.println("TEST 4 PASSED");

	}

	// ========================================
	// TEST 5: UNUSED AND EMPTY NETS
	// ========================================

	private static void testUnusedAndEmpty() {

		System.out.println();

		System.out.println("TEST 5: UNUSED AND EMPTY NETS");

		BitRef signal = BitRef.signal(24);

		YosysNet unused = new YosysNet(signal);

		unused.addEndpoint(

				cellEndpoint("AND_1", "Y", "output", signal)

		);

		unused.displayDetails();

		require(unused.isUnused(), "Unused signal not detected");

		require(unused.getStatus() == NetStatus.UNUSED, "Incorrect unused status");

		YosysNet empty = new YosysNet(

				BitRef.signal(25)

		);

		require(empty.getEndpointCount() == 0, "Expected empty net");

		require(empty.getStatus() == NetStatus.EMPTY, "Incorrect empty status");

		System.out.println("Unused net verified");

		System.out.println("Empty net verified");

		System.out.println("TEST 5 PASSED");

	}

	// ========================================
	// TEST 6: CONSTANT CONNECTIONS
	// ========================================

	private static void testConstants() {

		System.out.println();

		System.out.println("TEST 6: CONSTANT CONNECTIONS");

		for (String value : List.of("0", "1", "x", "z")) {

			BitRef constant = BitRef.constant(value);

			YosysNet net = new YosysNet(constant);

			net.addEndpoint(

					cellEndpoint("NAND_1", "B", "input", constant)

			);

			net.displayDetails();

			require(net.isConstantNet(), "Expected constant net");

			require(net.getFanOut() == 1, "Expected one sink");

			require(!net.isUndriven(), "Constant is not a numeric undriven net");

			if (value.equals("0") || value.equals("1")) {

				require(net.hasConstantSource(), "Missing binary constant source");

				require(net.getKnownSourceCount() == 1, "Expected one logical source");

				require(net.getStatus() == NetStatus.CONSTANT, "Incorrect constant status");

			} else if (value.equals("x")) {

				require(!net.hasConstantSource(), "X is not a binary source");

				require(net.getStatus() == NetStatus.UNKNOWN_CONSTANT, "Incorrect X status");

			} else {

				require(!net.hasConstantSource(), "Z is not a binary source");

				require(net.getStatus() == NetStatus.HIGH_IMPEDANCE, "Incorrect Z status");

			}

		}

		BitRef one = BitRef.constant("1");

		YosysNet conflict = new YosysNet(one);

		conflict.addEndpoint(

				cellEndpoint("AND_1", "Y", "output", one)

		);

		require(conflict.getStatus() == NetStatus.CONSTANT_DRIVER_CONFLICT, "Constant driver conflict not detected");

		System.out.println("Constant driver conflict verified");

		System.out.println("TEST 6 PASSED");

	}

	// ========================================
	// TEST 7: ALIASES AND DUPLICATES
	// ========================================

	private static void testAliases() {

		System.out.println();

		System.out.println("TEST 7: ALIASES AND DUPLICATES");

		BitRef signal = BitRef.signal(30);

		YosysNet net = new YosysNet(signal);

		net.addAlias("internal_sum");

		net.addAlias("temporary_result");

		net.addAlias("result");

		boolean duplicateAliasAdded = net.addAlias("result");

		require(!duplicateAliasAdded, "Duplicate alias accepted");

		require(net.getAliasCount() == 3, "Expected three unique aliases");

		Endpoint endpoint = cellEndpoint(

				"AND_1", "Y", "output", signal

		);

		net.addEndpoint(endpoint);

		boolean duplicateEndpointAdded = net.addEndpoint(endpoint);

		require(!duplicateEndpointAdded, "Duplicate endpoint accepted");

		require(net.getEndpointCount() == 1, "Expected one unique endpoint");

		net.displayDetails();

		System.out.println("Duplicate aliases prevented");

		System.out.println("Duplicate endpoints prevented");

		System.out.println("TEST 7 PASSED");

	}

	// ========================================
	// TEST 8: BIDIRECTIONAL AND UNKNOWN
	// ========================================

	private static void testUncertainDirections() {

		System.out.println();

		System.out.println("TEST 8: BIDIRECTIONAL AND UNKNOWN");

		BitRef signal = BitRef.signal(40);

		YosysNet bidirectional = new YosysNet(signal);

		YosysPort dataPort = new YosysPort(

				"data_bus",

				"inout",

				List.of(signal)

		);

		bidirectional.addPortEndpoint(dataPort, 0);

		bidirectional.addEndpoint(

				cellEndpoint("AND_1", "A", "input", signal)

		);

		bidirectional.displayDetails();

		require(bidirectional.getBidirectionalCount() == 1, "Expected bidirectional endpoint");

		require(!bidirectional.isUndriven(), "Inout may provide a driver");

		require(bidirectional.getStatus() == NetStatus.BIDIRECTIONAL, "Incorrect bidirectional status");

		require(bidirectional.getPotentialFanOut() == 2, "Incorrect potential fan-out");

		YosysNet unknown = new YosysNet(signal);

		unknown.addEndpoint(

				cellEndpoint("UNKNOWN_CELL", "P", "unknown", signal)

		);

		unknown.addEndpoint(

				cellEndpoint("AND_2", "A", "input", signal)

		);

		require(unknown.getUnknownCount() == 1, "Expected unknown endpoint");

		require(unknown.getStatus() == NetStatus.UNKNOWN_DIRECTION, "Incorrect unknown status");

		require(!unknown.isUndriven(), "Unknown direction needs investigation");

		System.out.println("Bidirectional endpoint verified");

		System.out.println("Unknown endpoint verified");

		System.out.println("TEST 8 PASSED");

	}

	// ========================================
	// TEST 9: ENCAPSULATION AND VALIDATION
	// ========================================

	private static void testValidation() {

		System.out.println();

		System.out.println("TEST 9: ENCAPSULATION AND VALIDATION");

		BitRef signal = BitRef.signal(50);

		YosysNet net = new YosysNet(signal);

		net.addAlias("test_net");

		net.addEndpoint(

				cellEndpoint("AND_1", "Y", "output", signal)

		);

		boolean modificationBlocked = false;

		try {

			net.getEndpoints().clear();

		} catch (UnsupportedOperationException e) {

			modificationBlocked = true;

		}

		require(modificationBlocked, "Endpoint collection is not protected");

		modificationBlocked = false;

		try {

			net.getAliases().clear();

		} catch (UnsupportedOperationException e) {

			modificationBlocked = true;

		}

		require(modificationBlocked, "Alias collection is not protected");

		modificationBlocked = false;

		try {

			net.getDrivers().clear();

		} catch (UnsupportedOperationException e) {

			modificationBlocked = true;

		}

		require(modificationBlocked, "Driver collection is not protected");

		boolean mismatchRejected = false;

		try {

			net.addEndpoint(

					cellEndpoint("NAND_2", "A", "input", BitRef.signal(999))

			);

		} catch (IllegalArgumentException e) {

			mismatchRejected = true;

		}

		require(mismatchRejected, "Mismatched signal accepted");

		boolean invalidAliasRejected = false;

		try {

			net.addAlias("");

		} catch (IllegalArgumentException e) {

			invalidAliasRejected = true;

		}

		require(invalidAliasRejected, "Empty alias accepted");

		boolean conflictRejected = false;

		try {

			net.addEndpoint(

					cellEndpoint("AND_1", "Y", "input", signal)

			);

		} catch (IllegalArgumentException e) {

			conflictRejected = true;

		}

		require(conflictRejected, "Conflicting endpoint accepted");

		System.out.println("Endpoint collection protected");

		System.out.println("Alias collection protected");

		System.out.println("Driver collection protected");

		System.out.println("Mismatched signal rejected");

		System.out.println("Invalid alias rejected");

		System.out.println("Conflicting endpoint rejected");

		System.out.println("TEST 9 PASSED");

	}

	// ========================================
	// TEST 10: COMPLETE AND GATE CONNECTIVITY
	// ========================================

	private static void testCompleteConnectivity() {

		System.out.println();

		System.out.println("TEST 10: COMPLETE AND GATE CONNECTIVITY");

		BitRef bitA = BitRef.signal(2);

		BitRef bitB = BitRef.signal(3);

		BitRef bitY = BitRef.signal(4);

		// Create external ports

		YosysPort portA = new YosysPort(

				"a", "input", List.of(bitA)

		);

		YosysPort portB = new YosysPort(

				"b", "input", List.of(bitB)

		);

		YosysPort portY = new YosysPort(

				"y", "output", List.of(bitY)

		);

		// Create internal AND cell

		YosysCell andCell = new YosysCell(

				"AND_1",

				"$_AND_",

				Map.of(

						"A", "input",

						"B", "input",

						"Y", "output"

				),

				Map.of(

						"A", List.of(bitA),

						"B", List.of(bitB),

						"Y", List.of(bitY)

				)

		);

		// Net 2: external a -> AND input A

		YosysNet netA = new YosysNet(bitA);

		netA.addAlias("a");

		netA.addPortEndpoint(portA, 0);

		netA.addCellEndpoint(andCell, "A", 0);

		// Net 3: external b -> AND input B

		YosysNet netB = new YosysNet(bitB);

		netB.addAlias("b");

		netB.addPortEndpoint(portB, 0);

		netB.addCellEndpoint(andCell, "B", 0);

		// Net 4: AND output Y -> external y

		YosysNet netY = new YosysNet(bitY);

		netY.addAlias("y");

		netY.addCellEndpoint(andCell, "Y", 0);

		netY.addPortEndpoint(portY, 0);

		List<YosysNet> nets = List.of(

				netA,

				netB,

				netY

		);

		int totalEndpoints = 0;

		int totalDrivers = 0;

		int totalSinks = 0;

		int normalNets = 0;

		for (YosysNet net : nets) {

			net.displayDetails();

			totalEndpoints += net.getEndpointCount();

			totalDrivers += net.getDriverCount();

			totalSinks += net.getSinkCount();

			if (net.getStatus() == NetStatus.NORMAL) {

				normalNets++;

			}

		}

		System.out.println();

		System.out.println("AND GATE CONNECTIVITY SUMMARY");

		System.out.println("========================================");

		System.out.println("Logic cells: 1");

		System.out.println("External ports: 3");

		System.out.println("Electrical nets: " + nets.size());

		System.out.println("Total endpoints: " + totalEndpoints);

		System.out.println("Total drivers: " + totalDrivers);

		System.out.println("Total sinks: " + totalSinks);

		System.out.println("Normal nets: " + normalNets);

		require(nets.size() == 3, "Expected three electrical nets");

		require(totalEndpoints == 6, "Expected six endpoints");

		require(totalDrivers == 3, "Expected three drivers");

		require(totalSinks == 3, "Expected three sinks");

		require(normalNets == 3, "All three nets must be normal");

		require(netA.getDrivers().get(0).type() == EndpointType.PORT, "External input must be driver");

		require(netY.getDrivers().get(0).type() == EndpointType.CELL, "Cell output must be driver");

		require(netY.getSinks().get(0).type() == EndpointType.PORT, "External output must be sink");

		System.out.println();

		System.out.println("YosysCell integration: PASSED");

		System.out.println("YosysPort integration: PASSED");

		System.out.println("Electrical connectivity: PASSED");

		System.out.println("TEST 10 PASSED");

	}

	// ========================================
	// MAIN TEST PROGRAM
	// ========================================

	public static void main(String[] args) {

		System.out.println("========================================");

		System.out.println("SILICONROUTE V12 - YOSYS NET MODEL");

		System.out.println("========================================");

		testNormalNet();

		testFanOut();

		testMultipleDrivers();

		testUndrivenNet();

		testUnusedAndEmpty();

		testConstants();

		testAliases();

		testUncertainDirections();

		testValidation();

		testCompleteConnectivity();

		System.out.println();

		System.out.println("========================================");

		System.out.println("ALL 10 YOSYS NET TESTS PASSED!");

		System.out.println("YOSYS CONNECTIVITY MODEL READY");

		System.out.println("========================================");

	}

}