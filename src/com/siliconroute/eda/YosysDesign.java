package com.siliconroute.eda;

import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.TreeMap;

import com.siliconroute.eda.YosysCell.BitRef;
import com.siliconroute.eda.YosysNet.NetStatus;

public class YosysDesign {

	// ========================================
	// DESIGN ATTRIBUTES
	// ========================================

	private final String moduleName;

	private final Map<String, YosysCell> cells = new LinkedHashMap<>();

	private final Map<String, YosysCell> metadataCells = new LinkedHashMap<>();

	private final Map<String, YosysPort> ports = new LinkedHashMap<>();

	private final Map<Integer, YosysNet> signalNets = new LinkedHashMap<>();

	private final Map<String, YosysNet> constantNets = new LinkedHashMap<>();

	private final Map<String, List<BitRef>> namedSignals = new LinkedHashMap<>();

	private final Map<String, BitRef> explicitAliases = new LinkedHashMap<>();

	private boolean connectivityBuilt = false;

	// ========================================
	// VALIDATION REPORT
	// ========================================

	public record ValidationReport(

			List<String> errors,

			List<String> warnings

	) {

		public ValidationReport {

			errors = List.copyOf(errors);

			warnings = List.copyOf(warnings);

		}

		public boolean isValid() {

			return errors.isEmpty();

		}

		public int getErrorCount() {

			return errors.size();

		}

		public int getWarningCount() {

			return warnings.size();

		}

		public String getStatus() {

			if (!isValid()) {

				return "FAILED";

			}

			if (!warnings.isEmpty()) {

				return "PASSED WITH WARNINGS";

			}

			return "PASSED";

		}

		public void displayDetails() {

			System.out.println();

			System.out.println("DESIGN VALIDATION REPORT");

			System.out.println("----------------------------------------");

			System.out.println("Errors: " + getErrorCount());

			System.out.println("Warnings: " + getWarningCount());

			for (String error : errors) {

				System.out.println("ERROR: " + error);

			}

			for (String warning : warnings) {

				System.out.println("WARNING: " + warning);

			}

			System.out.println("Validation status: " + getStatus());

		}

	}

	// ========================================
	// CONSTRUCTOR
	// ========================================

	public YosysDesign(String moduleName) {

		if (moduleName == null || moduleName.isBlank()) {

			throw new IllegalArgumentException("Module name cannot be empty");

		}

		this.moduleName = moduleName;

	}

	// ========================================
	// MODULE NAME
	// ========================================

	public String getModuleName() {

		return moduleName;

	}

	// ========================================
	// INVALIDATE OLD CONNECTIVITY
	// ========================================

	private void invalidateConnectivity() {

		connectivityBuilt = false;

		signalNets.clear();

		constantNets.clear();

	}

	public boolean isConnectivityBuilt() {

		return connectivityBuilt;

	}

	// ========================================
	// ADD CELL
	// ========================================

	public void addCell(YosysCell cell) {

		Objects.requireNonNull(cell, "Cell cannot be null");

		String name = cell.getName();

		if (cells.containsKey(name) || metadataCells.containsKey(name)) {

			throw new IllegalArgumentException("Duplicate cell name: " + name);

		}

		// Filter known Yosys metadata

		if ("$scopeinfo".equals(cell.getType())) {

			metadataCells.put(name, cell);

		} else {

			cells.put(name, cell);

		}

		invalidateConnectivity();

	}

	// ========================================
	// ADD EXTERNAL PORT
	// ========================================

	public void addPort(YosysPort port) {

		Objects.requireNonNull(port, "Port cannot be null");

		String name = port.getName();

		if (ports.containsKey(name)) {

			throw new IllegalArgumentException("Duplicate port name: " + name);

		}

		ports.put(name, port);

		invalidateConnectivity();

	}

	// ========================================
	// REGISTER NAMED SIGNAL
	// ========================================

	public void addNamedSignal(String name, List<BitRef> bits) {

		if (name == null || name.isBlank()) {

			throw new IllegalArgumentException("Signal name cannot be empty");

		}

		Objects.requireNonNull(bits);

		if (bits.isEmpty()) {

			throw new IllegalArgumentException("Named signal cannot be empty");

		}

		if (namedSignals.containsKey(name)) {

			throw new IllegalArgumentException("Duplicate named signal: " + name);

		}

		namedSignals.put(name, List.copyOf(bits));

		invalidateConnectivity();

	}

	// ========================================
	// REGISTER EXPLICIT NET ALIAS
	// ========================================

	public void addNetAlias(String alias, BitRef bit) {

		if (alias == null || alias.isBlank()) {

			throw new IllegalArgumentException("Alias cannot be empty");

		}

		Objects.requireNonNull(bit);

		BitRef existing = explicitAliases.get(alias);

		if (existing != null) {

			if (!existing.equals(bit)) {

				throw new IllegalArgumentException("Conflicting alias: " + alias);

			}

			return;

		}

		explicitAliases.put(alias, bit);

		invalidateConnectivity();

	}

	// ========================================
	// PROTECTED COLLECTION GETTERS
	// ========================================

	public Map<String, YosysCell> getCells() {

		return Collections.unmodifiableMap(new LinkedHashMap<>(cells));

	}

	public Map<String, YosysCell> getMetadataCells() {

		return Collections.unmodifiableMap(new LinkedHashMap<>(metadataCells));

	}

	public Map<String, YosysPort> getPorts() {

		return Collections.unmodifiableMap(new LinkedHashMap<>(ports));

	}

	public Map<String, List<BitRef>> getNamedSignals() {

		return Collections.unmodifiableMap(new LinkedHashMap<>(namedSignals));

	}

	// ========================================
	// BASIC COUNTS
	// ========================================

	public int getCellCount() {

		return cells.size();

	}

	public int getMetadataCellCount() {

		return metadataCells.size();

	}

	public int getTotalReportedCellCount() {

		return getCellCount() + getMetadataCellCount();

	}

	public int getPortCount() {

		return ports.size();

	}

	public int getNamedSignalCount() {

		return namedSignals.size();

	}

	// ========================================
	// PORT COUNTS
	// ========================================

	public int getPortCountByDirection(String direction) {

		int count = 0;

		for (YosysPort port : ports.values()) {

			if (port.getDirection().equals(direction)) {

				count++;

			}

		}

		return count;

	}

	public int getPortBitsByDirection(String direction) {

		int count = 0;

		for (YosysPort port : ports.values()) {

			if (port.getDirection().equals(direction)) {

				count += port.getBits().size();

			}

		}

		return count;

	}

	public int getInputPortCount() {

		return getPortCountByDirection("input");

	}

	public int getOutputPortCount() {

		return getPortCountByDirection("output");

	}

	public int getInoutPortCount() {

		return getPortCountByDirection("inout");

	}

	public int getInputBitCount() {

		return getPortBitsByDirection("input");

	}

	public int getOutputBitCount() {

		return getPortBitsByDirection("output");

	}

	public int getInoutBitCount() {

		return getPortBitsByDirection("inout");

	}

	public int getTotalPortBits() {

		int count = 0;

		for (YosysPort port : ports.values()) {

			count += port.getBits().size();

		}

		return count;

	}

	// ========================================
	// GATE DISTRIBUTION
	// ========================================

	public Map<String, Integer> getGateDistribution() {

		Map<String, Integer> distribution = new TreeMap<>();

		for (YosysCell cell : cells.values()) {

			distribution.merge(cell.getType(), 1, Integer::sum);

		}

		return Collections.unmodifiableMap(distribution);

	}

	public int getUniqueCellTypeCount() {

		return getGateDistribution().size();

	}

	// ========================================
	// CREATE OR RETRIEVE MATCHING NET
	// ========================================

	private YosysNet getOrCreateNet(BitRef bit) {

		Objects.requireNonNull(bit);

		if (bit.isSignal()) {

			return signalNets.computeIfAbsent(

					bit.getSignalId(),

					id -> new YosysNet(bit)

			);

		}

		return constantNets.computeIfAbsent(

				bit.getConstant(),

				value -> new YosysNet(bit)

		);

	}

	// ========================================
	// AUTOMATIC CONNECTIVITY CONSTRUCTION
	// ========================================

	public void buildConnectivity() {

		// Clear previous graph

		invalidateConnectivity();

		// ------------------------------------
		// STEP 1: Process external ports
		// ------------------------------------

		for (YosysPort port : ports.values()) {

			List<BitRef> bits = port.getBits();

			for (int i = 0; i < bits.size(); i++) {

				BitRef bit = bits.get(i);

				YosysNet net = getOrCreateNet(bit);

				net.addPortEndpoint(port, i);

				String alias;

				if (bits.size() == 1) {

					alias = port.getName();

				} else {

					alias = port.getName() + "[" + port.getVerilogIndex(i) + "]";

				}

				net.addAlias(alias);

			}

		}

		// ------------------------------------
		// STEP 2: Process internal cell pins
		// ------------------------------------

		for (YosysCell cell : cells.values()) {

			for (Map.Entry<String, List<BitRef>> entry : cell.getConnections().entrySet()) {

				String pinName = entry.getKey();

				List<BitRef> bits = entry.getValue();

				for (int i = 0; i < bits.size(); i++) {

					BitRef bit = bits.get(i);

					YosysNet net = getOrCreateNet(bit);

					net.addCellEndpoint(cell, pinName, i);

				}

			}

		}

		// ------------------------------------
		// STEP 3: Process named signals
		// ------------------------------------

		for (Map.Entry<String, List<BitRef>> entry : namedSignals.entrySet()) {

			String name = entry.getKey();

			List<BitRef> bits = entry.getValue();

			for (int i = 0; i < bits.size(); i++) {

				YosysNet net = getOrCreateNet(bits.get(i));

				String alias;

				if (bits.size() == 1) {

					alias = name;

				} else {

					// Array position, not necessarily
					// the declared Verilog index

					alias = name + "{bit:" + i + "}";

				}

				net.addAlias(alias);

			}

		}

		// ------------------------------------
		// STEP 4: Process explicit aliases
		// ------------------------------------

		for (Map.Entry<String, BitRef> entry : explicitAliases.entrySet()) {

			YosysNet net = getOrCreateNet(entry.getValue());

			net.addAlias(entry.getKey());

		}

		connectivityBuilt = true;

	}

	// ========================================
	// ENSURE GRAPH IS CURRENT
	// ========================================

	private void ensureConnectivity() {

		if (!connectivityBuilt) {

			buildConnectivity();

		}

	}

	// ========================================
	// COPY A NET FOR SAFE PUBLIC ACCESS
	// ========================================

	private static YosysNet copyNet(YosysNet original) {

		YosysNet copy = new YosysNet(original.getBit());

		for (String alias : original.getAliases()) {

			copy.addAlias(alias);

		}

		for (YosysNet.Endpoint endpoint : original.getEndpoints()) {

			copy.addEndpoint(endpoint);

		}

		return copy;

	}

	// ========================================
	// SIGNAL NET GETTERS
	// ========================================

	public Map<Integer, YosysNet> getSignalNets() {

		ensureConnectivity();

		Map<Integer, YosysNet> result = new LinkedHashMap<>();

		for (Map.Entry<Integer, YosysNet> entry : signalNets.entrySet()) {

			result.put(entry.getKey(), copyNet(entry.getValue()));

		}

		return Collections.unmodifiableMap(result);

	}

	public Map<String, YosysNet> getConstantNets() {

		ensureConnectivity();

		Map<String, YosysNet> result = new LinkedHashMap<>();

		for (Map.Entry<String, YosysNet> entry : constantNets.entrySet()) {

			result.put(entry.getKey(), copyNet(entry.getValue()));

		}

		return Collections.unmodifiableMap(result);

	}

	// ========================================
	// FIND A NUMERIC SIGNAL NET
	// ========================================

	public Optional<YosysNet> findSignalNet(int signalId) {

		ensureConnectivity();

		YosysNet net = signalNets.get(signalId);

		if (net == null) {

			return Optional.empty();

		}

		return Optional.of(copyNet(net));

	}

	// ========================================
	// FIND NETS USING AN ALIAS
	// ========================================

	public List<YosysNet> findNetsByAlias(String alias) {

		ensureConnectivity();

		List<YosysNet> result = new ArrayList<>();

		for (YosysNet net : allInternalNets()) {

			if (net.getAliases().contains(alias)) {

				result.add(copyNet(net));

			}

		}

		return List.copyOf(result);

	}

	// ========================================
	// NET COUNTS
	// ========================================

	public int getSignalNetCount() {

		ensureConnectivity();

		return signalNets.size();

	}

	public int getConstantNetCount() {

		ensureConnectivity();

		return constantNets.size();

	}

	public int getTotalNetCount() {

		return getSignalNetCount() + getConstantNetCount();

	}

	// ========================================
	// CONNECTED NUMERIC SIGNAL COUNT
	// ========================================

	public int getConnectedSignalCount() {

		ensureConnectivity();

		int count = 0;

		for (YosysNet net : signalNets.values()) {

			if (net.getEndpointCount() > 0) {

				count++;

			}

		}

		return count;

	}

	public int getAliasOnlySignalCount() {

		return getSignalNetCount() - getConnectedSignalCount();

	}

	// ========================================
	// ALL INTERNAL NETS
	// ========================================

	private List<YosysNet> allInternalNets() {

		ensureConnectivity();

		List<YosysNet> result = new ArrayList<>();

		result.addAll(signalNets.values());

		result.addAll(constantNets.values());

		return result;

	}

	// ========================================
	// ENDPOINT STATISTICS
	// ========================================

	public int getTotalEndpointCount() {

		int count = 0;

		for (YosysNet net : allInternalNets()) {

			count += net.getEndpointCount();

		}

		return count;

	}

	public int getTotalDriverCount() {

		int count = 0;

		for (YosysNet net : allInternalNets()) {

			count += net.getDriverCount();

		}

		return count;

	}

	public int getTotalSinkCount() {

		int count = 0;

		for (YosysNet net : allInternalNets()) {

			count += net.getSinkCount();

		}

		return count;

	}

	public int getTotalBidirectionalCount() {

		int count = 0;

		for (YosysNet net : allInternalNets()) {

			count += net.getBidirectionalCount();

		}

		return count;

	}

	public int getTotalUnknownCount() {

		int count = 0;

		for (YosysNet net : allInternalNets()) {

			count += net.getUnknownCount();

		}

		return count;

	}

	// ========================================
	// TOTAL NUMERIC NET FAN-OUT
	// ========================================

	public int getTotalFanOut() {

		ensureConnectivity();

		int total = 0;

		for (YosysNet net : signalNets.values()) {

			total += net.getFanOut();

		}

		return total;

	}

	// ========================================
	// AVERAGE FAN-OUT
	// ========================================

	public double getAverageFanOut() {

		int connected = getConnectedSignalCount();

		if (connected == 0) {

			return 0.0;

		}

		return (double) getTotalFanOut() / connected;

	}

	// ========================================
	// HIGHEST FAN-OUT NET
	// ========================================

	public Optional<YosysNet> getHighestFanOutNet() {

		ensureConnectivity();

		YosysNet best = null;

		for (YosysNet net : signalNets.values()) {

			if (net.getEndpointCount() == 0) {

				continue;

			}

			if (best == null || net.getFanOut() > best.getFanOut()) {

				best = net;

			}

		}

		if (best == null) {

			return Optional.empty();

		}

		return Optional.of(copyNet(best));

	}

	public int getMaxFanOut() {

		return getHighestFanOutNet()

				.map(YosysNet::getFanOut)

				.orElse(0);

	}

	// ========================================
	// HIGH FAN-OUT NET COUNT
	// ========================================

	public int getHighFanOutNetCount(int threshold) {

		if (threshold < 1) {

			throw new IllegalArgumentException("Threshold must be positive");

		}

		ensureConnectivity();

		int count = 0;

		for (YosysNet net : signalNets.values()) {

			if (net.getFanOut() >= threshold) {

				count++;

			}

		}

		return count;

	}

	// ========================================
	// NET STATUS DISTRIBUTION
	// ========================================

	public Map<NetStatus, Integer> getNetStatusDistribution() {

		Map<NetStatus, Integer> distribution = new EnumMap<>(NetStatus.class);

		for (YosysNet net : allInternalNets()) {

			distribution.merge(net.getStatus(), 1, Integer::sum);

		}

		return Collections.unmodifiableMap(distribution);

	}

	public int getNetCountByStatus(NetStatus status) {

		return getNetStatusDistribution()

				.getOrDefault(status, 0);

	}

	// ========================================
	// DESIGN VALIDATION
	// ========================================

	public ValidationReport validateDesign() {

		ensureConnectivity();

		List<String> errors = new ArrayList<>();

		List<String> warnings = new ArrayList<>();

		if (cells.isEmpty() && ports.isEmpty()) {

			warnings.add("Module contains no cells or ports");

		}

		for (YosysNet net : allInternalNets()) {

			NetStatus status = net.getStatus();

			String message = net.getName() + " (" + net.getBit() + ") : " + status;

			switch (status) {

			case MULTIPLE_DRIVERS:

			case UNDRIVEN:

			case CONSTANT_DRIVER_CONFLICT:

				errors.add(message);

				break;

			case UNUSED:

			case EMPTY:

			case BIDIRECTIONAL:

			case UNKNOWN_DIRECTION:

			case UNKNOWN_CONSTANT:

			case HIGH_IMPEDANCE:

				warnings.add(message);

				break;

			case NORMAL:

			case CONSTANT:

				break;

			}

		}

		return new ValidationReport(errors, warnings);

	}

	// ========================================
	// DISPLAY ALL NET DETAILS
	// ========================================

	public void displayAllNets() {

		for (YosysNet net : allInternalNets()) {

			net.displayDetails();

		}

	}

	// ========================================
	// COMPLETE DESIGN SUMMARY
	// ========================================

	public void displaySummary() {

		ensureConnectivity();

		System.out.println();

		System.out.println("========================================");

		System.out.println("HARDWARE DESIGN SUMMARY");

		System.out.println("========================================");

		System.out.println("Module: " + moduleName);

		System.out.println("Total reported cells: " + getTotalReportedCellCount());

		System.out.println("Non-metadata cells: " + getCellCount());

		System.out.println("Metadata cells: " + getMetadataCellCount());

		System.out.println("Unique cell types: " + getUniqueCellTypeCount());

		System.out.println("External ports: " + getPortCount());

		System.out.println("Input ports: " + getInputPortCount());

		System.out.println("Output ports: " + getOutputPortCount());

		System.out.println("Inout ports: " + getInoutPortCount());

		System.out.println("Input bits: " + getInputBitCount());

		System.out.println("Output bits: " + getOutputBitCount());

		System.out.println("Inout bits: " + getInoutBitCount());

		System.out.println("Total port bits: " + getTotalPortBits());

		System.out.println("Named signals: " + getNamedSignalCount());

		System.out.println("Numeric signal nets: " + getSignalNetCount());

		System.out.println("Connected signal IDs: " + getConnectedSignalCount());

		System.out.println("Alias-only signal IDs: " + getAliasOnlySignalCount());

		System.out.println("Constant groups: " + getConstantNetCount());

		System.out.println("Total net objects: " + getTotalNetCount());

		System.out.println("Total endpoints: " + getTotalEndpointCount());

		System.out.println("Total driver endpoints: " + getTotalDriverCount());

		System.out.println("Total sink endpoints: " + getTotalSinkCount());

		System.out.println("Bidirectional endpoints: " + getTotalBidirectionalCount());

		System.out.println("Unknown endpoints: " + getTotalUnknownCount());

		System.out.println("Total numeric net fan-out: " + getTotalFanOut());

		System.out.printf("Average fan-out: %.2f%n", getAverageFanOut());

		System.out.println("Maximum fan-out: " + getMaxFanOut());

		System.out.println("Highest fan-out net: "

				+ getHighestFanOutNet()

						.map(net -> net.getName() + " (" + net.getBit() + ")")

						.orElse("None"));

		System.out.println();

		System.out.println("GATE DISTRIBUTION");

		System.out.println("----------------------------------------");

		for (Map.Entry<String, Integer> entry : getGateDistribution().entrySet()) {

			System.out.println(entry.getKey() + " : " + entry.getValue());

		}

		System.out.println();

		System.out.println("NET STATUS DISTRIBUTION");

		System.out.println("----------------------------------------");

		for (Map.Entry<NetStatus, Integer> entry : getNetStatusDistribution().entrySet()) {

			System.out.println(entry.getKey() + " : " + entry.getValue());

		}

		validateDesign().displayDetails();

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
	// TWO-INPUT GATE TEST HELPER
	// ========================================

	private static YosysCell createGate(

			String name,

			String type,

			BitRef a,

			BitRef b,

			BitRef y) {

		return new YosysCell(

				name,

				type,

				Map.of(

						"A", "input",

						"B", "input",

						"Y", "output"

				),

				Map.of(

						"A", List.of(a),

						"B", List.of(b),

						"Y", List.of(y)

				)

		);

	}

	// ========================================
	// SIMPLE AND DESIGN TEST HELPER
	// ========================================

	private static YosysDesign createAndDesign() {

		YosysDesign design = new YosysDesign("simple_and");

		BitRef a = BitRef.signal(2);

		BitRef b = BitRef.signal(3);

		BitRef y = BitRef.signal(4);

		design.addPort(

				new YosysPort("a", "input", List.of(a))

		);

		design.addPort(

				new YosysPort("b", "input", List.of(b))

		);

		design.addPort(

				new YosysPort("y", "output", List.of(y))

		);

		design.addCell(

				createGate("AND_1", "$_AND_", a, b, y)

		);

		design.addNamedSignal("a", List.of(a));

		design.addNamedSignal("b", List.of(b));

		design.addNamedSignal("y", List.of(y));

		design.buildConnectivity();

		return design;

	}

	// ========================================
	// TEST 1: EMPTY DESIGN
	// ========================================

	private static void testEmptyDesign() {

		System.out.println();

		System.out.println("TEST 1: EMPTY DESIGN");

		YosysDesign design = new YosysDesign("empty_module");

		require(design.getCellCount() == 0, "Expected zero cells");

		require(design.getPortCount() == 0, "Expected zero ports");

		require(design.getTotalNetCount() == 0, "Expected zero nets");

		require(design.getAverageFanOut() == 0.0, "Empty design fan-out must be zero");

		require(design.getHighestFanOutNet().isEmpty(), "Empty design has no highest fan-out net");

		require(design.validateDesign().getWarningCount() == 1, "Expected empty design warning");

		System.out.println("Empty module handled correctly");

		System.out.println("TEST 1 PASSED");

	}

	// ========================================
	// TEST 2: AUTOMATIC AND CONNECTIVITY
	// ========================================

	private static void testAndDesign() {

		System.out.println();

		System.out.println("TEST 2: AUTOMATIC AND CONNECTIVITY");

		YosysDesign design = createAndDesign();

		design.displaySummary();

		require(design.getCellCount() == 1, "Expected one cell");

		require(design.getPortCount() == 3, "Expected three ports");

		require(design.getSignalNetCount() == 3, "Expected three signal nets");

		require(design.getConnectedSignalCount() == 3, "Expected three connected signals");

		require(design.getTotalEndpointCount() == 6, "Expected six endpoints");

		require(design.getTotalDriverCount() == 3, "Expected three drivers");

		require(design.getTotalSinkCount() == 3, "Expected three sinks");

		require(design.getNetCountByStatus(NetStatus.NORMAL) == 3, "Expected three normal nets");

		require(design.validateDesign().getStatus().equals("PASSED"), "AND design must pass validation");

		System.out.println("TEST 2 PASSED");

	}

	// ========================================
	// TEST 3: HALF ADDER DESIGN
	// ========================================

	private static void testHalfAdder() {

		System.out.println();

		System.out.println("TEST 3: HALF ADDER DESIGN");

		YosysDesign design = new YosysDesign("half_adder");

		BitRef a = BitRef.signal(2);

		BitRef b = BitRef.signal(3);

		BitRef sum = BitRef.signal(4);

		BitRef carry = BitRef.signal(5);

		design.addPort(new YosysPort("a", "input", List.of(a)));

		design.addPort(new YosysPort("b", "input", List.of(b)));

		design.addPort(new YosysPort("sum", "output", List.of(sum)));

		design.addPort(new YosysPort("carry", "output", List.of(carry)));

		design.addCell(

				createGate("XOR_1", "$_XOR_", a, b, sum)

		);

		design.addCell(

				createGate("AND_1", "$_AND_", a, b, carry)

		);

		design.buildConnectivity();

		design.displaySummary();

		require(design.getCellCount() == 2, "Expected two cells");

		require(design.getPortCount() == 4, "Expected four ports");

		require(design.getConnectedSignalCount() == 4, "Expected four connected signals");

		require(design.getTotalEndpointCount() == 10, "Expected ten endpoints");

		require(design.getTotalDriverCount() == 4, "Expected four drivers");

		require(design.getTotalSinkCount() == 6, "Expected six sinks");

		require(design.getMaxFanOut() == 2, "Maximum fan-out must be two");

		require(design.getAverageFanOut() == 1.5, "Average fan-out must be 1.5");

		require(design.getHighFanOutNetCount(2) == 2, "Expected two nets with fan-out >= 2");

		require(design.validateDesign().isValid(), "Half adder must pass validation");

		System.out.println("TEST 3 PASSED");

	}

	// ========================================
	// TEST 4: METADATA FILTERING
	// ========================================

	private static void testMetadata() {

		System.out.println();

		System.out.println("TEST 4: METADATA FILTERING");

		YosysDesign design = createAndDesign();

		YosysCell metadata = new YosysCell(

				"scope_1",

				"$scopeinfo",

				Map.of(),

				Map.of()

		);

		design.addCell(metadata);

		require(design.getTotalReportedCellCount() == 2, "Expected two reported cells");

		require(design.getCellCount() == 1, "Expected one non-metadata cell");

		require(design.getMetadataCellCount() == 1, "Expected one metadata cell");

		require(design.getGateDistribution().equals(Map.of("$_AND_", 1)), "Metadata must not appear in gate counts");

		require(design.getConnectedSignalCount() == 3, "Metadata must not affect connectivity");

		System.out.println("Total reported cells: " + design.getTotalReportedCellCount());

		System.out.println("Non-metadata cells: " + design.getCellCount());

		System.out.println("Metadata cells: " + design.getMetadataCellCount());

		System.out.println("Gate distribution: " + design.getGateDistribution());

		System.out.println("TEST 4 PASSED");

	}

	// ========================================
	// TEST 5: ALIASES AND SIGNAL INDEXING
	// ========================================

	private static void testAliases() {

		System.out.println();

		System.out.println("TEST 5: ALIASES AND SIGNAL INDEXING");

		YosysDesign design = createAndDesign();

		BitRef signal = BitRef.signal(2);

		design.addNamedSignal(

				"internal_a",

				List.of(signal)

		);

		design.addNetAlias("temporary_a", signal);

		design.addNetAlias("temporary_a", signal);

		design.addNamedSignal(

				"unused_named_signal",

				List.of(BitRef.signal(100))

		);

		YosysNet net = design

				.findSignalNet(2)

				.orElseThrow();

		require(net.getAliasCount() == 3, "Expected three unique aliases");

		require(design.getSignalNetCount() == 4, "Expected four numeric net objects");

		require(design.getConnectedSignalCount() == 3, "Expected three connected signals");

		require(design.getAliasOnlySignalCount() == 1, "Expected one alias-only signal");

		require(design.findNetsByAlias("internal_a").size() == 1, "Alias lookup failed");

		require(design.findSignalNet(999).isEmpty(), "Nonexistent signal must not be found");

		require(design.findSignalNet(100)

				.orElseThrow()

				.getStatus() == NetStatus.EMPTY,

				"Alias-only net must be empty");

		System.out.println("Signal 2 aliases: " + net.getAliases());

		System.out.println("Numeric net objects: " + design.getSignalNetCount());

		System.out.println("Connected signal IDs: " + design.getConnectedSignalCount());

		System.out.println("Alias-only signals: " + design.getAliasOnlySignalCount());

		System.out.println("TEST 5 PASSED");

	}

	// ========================================
	// TEST 6: CONSTANT CONNECTIONS
	// ========================================

	private static void testConstants() {

		System.out.println();

		System.out.println("TEST 6: CONSTANT CONNECTIONS");

		YosysDesign design = new YosysDesign("constant_design");

		BitRef a = BitRef.signal(2);

		BitRef y = BitRef.signal(3);

		BitRef one = BitRef.constant("1");

		design.addPort(

				new YosysPort("a", "input", List.of(a))

		);

		design.addPort(

				new YosysPort("y", "output", List.of(y))

		);

		design.addCell(

				createGate("AND_1", "$_AND_", a, one, y)

		);

		design.addPort(

				new YosysPort(

						"constant_bus",

						"output",

						List.of(

								BitRef.constant("0"),

								BitRef.constant("1"),

								BitRef.constant("x"),

								BitRef.constant("z")

						)

				)

		);

		design.buildConnectivity();

		require(design.getSignalNetCount() == 2, "Expected two numeric signals");

		require(design.getConstantNetCount() == 4, "Expected four constant groups");

		require(design.getConstantNets().get("1").getSinkCount() == 2, "Constant one must have two sinks");

		require(design.getNetCountByStatus(NetStatus.UNKNOWN_CONSTANT) == 1, "Expected unknown constant status");

		require(design.getNetCountByStatus(NetStatus.HIGH_IMPEDANCE) == 1, "Expected high impedance status");

		require(design.validateDesign().getErrorCount() == 0, "Constants must not cause numeric undriven errors");

		require(design.validateDesign().getWarningCount() == 2, "Expected X and Z warnings");

		design.displaySummary();

		System.out.println("TEST 6 PASSED");

	}

	// ========================================
	// TEST 7: DESIGN VALIDATION
	// ========================================

	private static void testValidation() {

		System.out.println();

		System.out.println("TEST 7: DESIGN VALIDATION");

		YosysDesign design = new YosysDesign("invalid_design");

		BitRef drivenTwice = BitRef.signal(20);

		BitRef undriven = BitRef.signal(21);

		BitRef unused = BitRef.signal(22);

		design.addPort(

				new YosysPort("input_a", "input", List.of(drivenTwice))

		);

		design.addPort(

				new YosysPort("input_b", "input", List.of(drivenTwice))

		);

		design.addPort(

				new YosysPort("output_y", "output", List.of(drivenTwice))

		);

		design.addPort(

				new YosysPort("undriven_output", "output", List.of(undriven))

		);

		design.addPort(

				new YosysPort("unused_input", "input", List.of(unused))

		);

		ValidationReport report = design.validateDesign();

		report.displayDetails();

		require(!report.isValid(), "Invalid design must fail");

		require(report.getErrorCount() == 2, "Expected two errors");

		require(report.getWarningCount() == 1, "Expected one warning");

		require(design.getNetCountByStatus(NetStatus.MULTIPLE_DRIVERS) == 1, "Multiple drivers not detected");

		require(design.getNetCountByStatus(NetStatus.UNDRIVEN) == 1, "Undriven net not detected");

		require(design.getNetCountByStatus(NetStatus.UNUSED) == 1, "Unused net not detected");

		System.out.println("TEST 7 PASSED");

	}

	// ========================================
	// TEST 8: MODULE SCOPE
	// ========================================

	private static void testModuleScope() {

		System.out.println();

		System.out.println("TEST 8: MODULE SCOPE");

		YosysDesign first = new YosysDesign("module_a");

		YosysDesign second = new YosysDesign("module_b");

		BitRef sharedId = BitRef.signal(2);

		first.addPort(

				new YosysPort("a", "input", List.of(sharedId))

		);

		second.addPort(

				new YosysPort("b", "output", List.of(sharedId))

		);

		YosysNet firstNet = first

				.findSignalNet(2)

				.orElseThrow();

		YosysNet secondNet = second

				.findSignalNet(2)

				.orElseThrow();

		require(firstNet.getDriverCount() == 1, "First module must have one driver");

		require(secondNet.getDriverCount() == 0, "Second module must have zero drivers");

		require(firstNet.getStatus() == NetStatus.UNUSED, "Incorrect first module status");

		require(secondNet.getStatus() == NetStatus.UNDRIVEN, "Incorrect second module status");

		require(!firstNet.getAliases().contains("b"), "Module aliases must remain separate");

		System.out.println("Module A signal 2: " + firstNet.getStatus());

		System.out.println("Module B signal 2: " + secondNet.getStatus());

		System.out.println("Module scope isolation verified");

		System.out.println("TEST 8 PASSED");

	}

	// ========================================
	// TEST 9: ENCAPSULATION AND REBUILDING
	// ========================================

	private static void testEncapsulation() {

		System.out.println();

		System.out.println("TEST 9: ENCAPSULATION AND REBUILDING");

		YosysDesign design = createAndDesign();

		boolean blocked = false;

		try {

			design.getCells().clear();

		} catch (UnsupportedOperationException e) {

			blocked = true;

		}

		require(blocked, "Cell map must be protected");

		blocked = false;

		try {

			design.getPorts().clear();

		} catch (UnsupportedOperationException e) {

			blocked = true;

		}

		require(blocked, "Port map must be protected");

		blocked = false;

		try {

			design.getSignalNets().clear();

		} catch (UnsupportedOperationException e) {

			blocked = true;

		}

		require(blocked, "Signal net map must be protected");

		// Modify a returned net snapshot

		YosysNet snapshot = design

				.findSignalNet(2)

				.orElseThrow();

		snapshot.addAlias("external_change");

		require(

				!design.findSignalNet(2)

						.orElseThrow()

						.getAliases()

						.contains("external_change"),

				"Snapshot must not modify internal graph"

		);

		// Add another output connected to net 4

		design.addPort(

				new YosysPort(

						"second_output",

						"output",

						List.of(BitRef.signal(4))

				)

		);

		require(!design.isConnectivityBuilt(), "Old connectivity must be invalidated");

		require(design.getTotalEndpointCount() == 7, "Rebuilt graph must have seven endpoints");

		require(design.isConnectivityBuilt(), "Connectivity must rebuild automatically");

		design.buildConnectivity();

		require(design.getTotalEndpointCount() == 7, "Repeated rebuilding must not duplicate endpoints");

		// Reject duplicate ports

		blocked = false;

		try {

			design.addPort(

					new YosysPort(

							"a",

							"input",

							List.of(BitRef.signal(2))

					)

			);

		} catch (IllegalArgumentException e) {

			blocked = true;

		}

		require(blocked, "Duplicate port must be rejected");

		System.out.println("Cell map protected");

		System.out.println("Port map protected");

		System.out.println("Signal net map protected");

		System.out.println("Net snapshot isolation verified");

		System.out.println("Automatic graph rebuilding verified");

		System.out.println("Duplicate port rejected");

		System.out.println("TEST 9 PASSED");

	}

	// ========================================
	// TEST 10: ALU PORT REFERENCE MODEL
	// ========================================

	private static void testAluPortModel() {

		System.out.println();

		System.out.println("TEST 10: ALU PORT REFERENCE MODEL");

		YosysDesign design = new YosysDesign("alu_4bit");

		design.addPort(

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

		design.addPort(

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

		design.addPort(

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

		design.addPort(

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

		design.addPort(

				new YosysPort(

						"carry",

						"output",

						List.of(BitRef.signal(17))

				)

		);

		design.addPort(

				new YosysPort(

						"zero",

						"output",

						List.of(BitRef.signal(18))

				)

		);

		design.addPort(

				new YosysPort(

						"overflow",

						"output",

						List.of(BitRef.signal(19))

				)

		);

		design.buildConnectivity();

		require(design.getPortCount() == 7, "Expected seven external ports");

		require(design.getInputPortCount() == 3, "Expected three input ports");

		require(design.getOutputPortCount() == 4, "Expected four output ports");

		require(design.getInputBitCount() == 11, "Expected eleven input bits");

		require(design.getOutputBitCount() == 7, "Expected seven output bits");

		require(design.getTotalPortBits() == 18, "Expected eighteen port bits");

		require(design.getConnectedSignalCount() == 18, "Expected eighteen external signal IDs");

		require(design.getTotalEndpointCount() == 18, "Expected eighteen endpoints");

		require(design.getCellCount() == 0, "This is a port-only reference model");

		require(design.getNetCountByStatus(NetStatus.UNUSED) == 11, "Expected eleven unused input signals");

		require(design.getNetCountByStatus(NetStatus.UNDRIVEN) == 7, "Expected seven undriven output signals");

		System.out.println();

		System.out.println("ALU PORT REFERENCE SUMMARY");

		System.out.println("========================================");

		System.out.println("Module: " + design.getModuleName());

		System.out.println("External ports: " + design.getPortCount());

		System.out.println("Input ports: " + design.getInputPortCount());

		System.out.println("Output ports: " + design.getOutputPortCount());

		System.out.println("Input bits: " + design.getInputBitCount());

		System.out.println("Output bits: " + design.getOutputBitCount());

		System.out.println("Total port bits: " + design.getTotalPortBits());

		System.out.println("External signal IDs: " + design.getConnectedSignalCount());

		System.out.println("Total endpoints: " + design.getTotalEndpointCount());

		System.out.println("Imported internal cells: " + design.getCellCount());

		System.out.println("Unused input signals: " + design.getNetCountByStatus(NetStatus.UNUSED));

		System.out.println("Undriven output signals: " + design.getNetCountByStatus(NetStatus.UNDRIVEN));

		System.out.println();

		System.out.println("ALU port reference statistics: MATCHED");

		System.out.println("Internal cells will be imported in Step 6");

		System.out.println("Port-only connectivity behavior: VERIFIED");

		System.out.println("TEST 10 PASSED");

	}

	// ========================================
	// MAIN TEST PROGRAM
	// ========================================

	public static void main(String[] args) {

		System.out.println("========================================");

		System.out.println("SILICONROUTE V12 - YOSYS DESIGN MODEL");

		System.out.println("========================================");

		testEmptyDesign();

		testAndDesign();

		testHalfAdder();

		testMetadata();

		testAliases();

		testConstants();

		testValidation();

		testModuleScope();

		testEncapsulation();

		testAluPortModel();

		System.out.println();

		System.out.println("========================================");

		System.out.println("ALL 10 YOSYS DESIGN TESTS PASSED!");

		System.out.println("YOSYS HARDWARE DESIGN MODEL READY");

		System.out.println("========================================");

	}

}