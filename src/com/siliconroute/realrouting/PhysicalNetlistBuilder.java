package com.siliconroute.realrouting;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

import com.siliconroute.eda.YosysCell;
import com.siliconroute.eda.YosysCell.BitRef;
import com.siliconroute.eda.YosysDesign;
import com.siliconroute.eda.YosysNet;
import com.siliconroute.eda.YosysNetlistImporter;
import com.siliconroute.floorplan.DynamicFloorplanner;
import com.siliconroute.floorplan.ExternalPortPlacer;
import com.siliconroute.floorplan.ExternalPortPlacer.Terminal;
import com.siliconroute.floorplan.ExternalPortPlacer.TerminalPlacementResult;
import com.siliconroute.floorplan.FloorplanConfig;
import com.siliconroute.floorplan.RealGatePlacer;
import com.siliconroute.floorplan.RealGatePlacer.GatePlacementResult;
import com.siliconroute.floorplan.RealGatePlacer.PlacedGate;
import com.siliconroute.realrouting.RoutingNet.NetStatus;
import com.siliconroute.realrouting.RoutingPin.GridPoint;
import com.siliconroute.realrouting.RoutingPin.PinKey;

public final class PhysicalNetlistBuilder {

	private PhysicalNetlistBuilder() {
	}

	// =========================================
	// PHYSICAL NETLIST RESULT
	// =========================================

	public static final class PhysicalNetlist {

		private final String moduleName;

		private final RoutingConfig config;

		private final List<PlacedGate> placedGates;

		private final List<Terminal> terminals;

		private final List<RoutingPin> pins;

		private final List<RoutingNet> nets;

		private final Map<BitRef, RoutingNet> netIndex;

		private final Map<PinKey, RoutingPin> pinIndex;

		private final Map<GridPoint, RoutingPin> locationIndex;

		private final List<String> errors;

		private final List<String> warnings;

		private PhysicalNetlist(String moduleName, RoutingConfig config, List<PlacedGate> placedGates,
				List<Terminal> terminals, List<RoutingPin> pins, List<RoutingNet> nets, List<String> errors,
				List<String> warnings) {

			this.moduleName = moduleName;

			this.config = config;

			this.placedGates = List.copyOf(placedGates);

			this.terminals = List.copyOf(terminals);

			this.pins = List.copyOf(pins);

			this.nets = List.copyOf(nets);

			this.errors = List.copyOf(errors);

			this.warnings = List.copyOf(warnings);

			Map<BitRef, RoutingNet> netMap = new LinkedHashMap<>();

			Map<PinKey, RoutingPin> pinMap = new LinkedHashMap<>();

			Map<GridPoint, RoutingPin> pointMap = new LinkedHashMap<>();

			for (RoutingNet net : nets) {

				netMap.put(net.getBit(), net);
			}

			for (RoutingPin pin : pins) {

				pinMap.put(pin.getKey(), pin);

				pointMap.put(pin.getLocation(), pin);
			}

			this.netIndex = Collections.unmodifiableMap(netMap);

			this.pinIndex = Collections.unmodifiableMap(pinMap);

			this.locationIndex = Collections.unmodifiableMap(pointMap);
		}

		public String getModuleName() {
			return moduleName;
		}

		public RoutingConfig getConfig() {
			return config;
		}

		public List<PlacedGate> getPlacedGates() {
			return placedGates;
		}

		public List<Terminal> getTerminals() {
			return terminals;
		}

		public List<RoutingPin> getPins() {
			return pins;
		}

		public List<RoutingNet> getNets() {
			return nets;
		}

		public Map<BitRef, RoutingNet> getNetIndex() {
			return netIndex;
		}

		public Map<PinKey, RoutingPin> getPinIndex() {
			return pinIndex;
		}

		public Map<GridPoint, RoutingPin> getLocationIndex() {
			return locationIndex;
		}

		public int getGateCount() {
			return placedGates.size();
		}

		public int getTerminalCount() {
			return terminals.size();
		}

		public int getPinCount() {
			return pins.size();
		}

		public int getNetCount() {
			return nets.size();
		}

		public int getExternalPinCount() {

			return (int) pins.stream().filter(RoutingPin::isExternal).count();
		}

		public int getGatePinCount() {

			return getPinCount() - getExternalPinCount();
		}

		public int getSignalNetCount() {

			return (int) nets.stream().filter(RoutingNet::isSignal).count();
		}

		public int getConstantNetCount() {

			return (int) nets.stream().filter(RoutingNet::isConstant).count();
		}

		public int getRoutableNetCount() {

			return (int) nets.stream().filter(RoutingNet::isRoutable).count();
		}

		public int getNonRoutableNetCount() {

			return getNetCount() - getRoutableNetCount();
		}

		public int getMultiPinNetCount() {

			return (int) nets.stream().filter(RoutingNet::isRoutable).filter(RoutingNet::isMultiPinNet).count();
		}

		public int getPointToPointNetCount() {

			return (int) nets.stream().filter(RoutingNet::isPointToPointNet).count();
		}

		public int getMaximumFanOut() {

			return nets.stream().mapToInt(RoutingNet::getFanOut).max().orElse(0);
		}

		public long getTotalHPWL() {

			return nets.stream().filter(RoutingNet::isRoutable).mapToLong(RoutingNet::calculateHPWL).sum();
		}

		public long getTotalMSTLength() {

			return nets.stream().filter(RoutingNet::isRoutable).mapToLong(RoutingNet::calculateManhattanMSTLength)
					.sum();
		}

		public long getTotalManhattanDistance() {

			return nets.stream().filter(RoutingNet::isRoutable).mapToLong(RoutingNet::calculateTotalManhattanDistance)
					.sum();
		}

		public int getPinCollisionCount() {

			return getPinCount() - locationIndex.size();
		}

		public List<RoutingNet> getRoutableNets() {

			return nets.stream().filter(RoutingNet::isRoutable).sorted(RoutingNet::compareRoutingPriority).toList();
		}

		public List<RoutingNet> getNonRoutableNets() {

			return nets.stream().filter(net -> !net.isRoutable()).toList();
		}

		public Optional<RoutingNet> findNet(BitRef bit) {

			return Optional.ofNullable(netIndex.get(bit));
		}

		public Optional<RoutingNet> findSignalNet(int signalId) {

			return findNet(BitRef.signal(signalId));
		}

		public Optional<RoutingPin> findPin(PinKey key) {

			return Optional.ofNullable(pinIndex.get(key));
		}

		public Optional<RoutingPin> findPinAt(GridPoint point) {

			return Optional.ofNullable(locationIndex.get(point));
		}

		public List<RoutingPin> getPinsForGate(String instanceName) {

			return pins.stream().filter(RoutingPin::isGatePin).filter(pin -> pin.getOwnerName().equals(instanceName))
					.toList();
		}

		public List<RoutingPin> getPinsForPort(String portName) {

			return pins.stream().filter(RoutingPin::isExternal).filter(pin -> pin.getOwnerName().equals(portName))
					.toList();
		}

		public Map<NetStatus, Integer> getNetStatusDistribution() {

			Map<NetStatus, Integer> result = new LinkedHashMap<>();

			for (RoutingNet net : nets) {

				result.merge(net.getStatus(), 1, Integer::sum);
			}

			return Collections.unmodifiableMap(result);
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

		public boolean isValid() {
			return errors.isEmpty();
		}

		public boolean isReadyForRouting() {

			return isValid()

					&& getRoutableNets().stream().allMatch(net -> net.isReadyForRouting(config));
		}

		public boolean isRoutingPerformed() {
			return false;
		}

		public void displaySummary() {

			System.out.println();

			System.out.println("==========================================");

			System.out.println("PHYSICAL NETLIST: " + moduleName);

			System.out.println("==========================================");

			System.out.println("Die: " + config.getGridWidth() + " x " + config.getGridHeight());

			System.out.println("Metal layers: " + config.getLayerCount());

			System.out.println("Placed gates: " + getGateCount());

			System.out.println("External terminals: " + getTerminalCount());

			System.out.println("Gate pins: " + getGatePinCount());

			System.out.println("External pins: " + getExternalPinCount());

			System.out.println("Total physical pins: " + getPinCount());

			System.out.println("Signal nets: " + getSignalNetCount());

			System.out.println("Constant nets: " + getConstantNetCount());

			System.out.println("Total nets: " + getNetCount());

			System.out.println("Routable nets: " + getRoutableNetCount());

			System.out.println("Non-routable nets: " + getNonRoutableNetCount());

			System.out.println("Multi-pin routable nets: " + getMultiPinNetCount());

			System.out.println("Point-to-point nets: " + getPointToPointNetCount());

			System.out.println("Maximum fanout: " + getMaximumFanOut());

			System.out.println("Total HPWL: " + getTotalHPWL());

			System.out.println("Total Manhattan MST: " + getTotalMSTLength());

			System.out.println("Driver-to-sink distance: " + getTotalManhattanDistance());

			System.out.println("Pin collisions: " + getPinCollisionCount());

			System.out.println();

			System.out.println("NET STATUS DISTRIBUTION");

			getNetStatusDistribution().forEach((status, count) -> System.out.println(status + ": " + count));

			System.out.println();

			System.out.println("Errors: " + getErrorCount());

			System.out.println("Warnings: " + getWarningCount());

			for (String error : errors) {

				System.out.println("ERROR: " + error);
			}

			for (String warning : warnings) {

				System.out.println("WARNING: " + warning);
			}

			System.out.println("Physical netlist status: " + (isValid() ? "VALID" : "INVALID"));

			System.out.println("Ready for supported signal routing: " + (isReadyForRouting() ? "YES" : "NO"));

			System.out.println("Actual routing: NOT PERFORMED");
		}
	}

	// =========================================
	// LOGICAL GATE PIN MODEL
	// =========================================

	private record GatePinSpec(String pinName, int bitPosition, String direction, BitRef bit) {
	}

	// =========================================
	// AUTOMATIC BUILD
	// =========================================

	public static PhysicalNetlist build(YosysDesign design) {

		Objects.requireNonNull(design);

		DynamicFloorplanner.OptimizationResult optimization = DynamicFloorplanner.optimize(design);

		FloorplanConfig floorplan = optimization.getSelectedConfig()
				.orElseThrow(() -> new IllegalStateException("No feasible floorplan for " + design.getModuleName()));

		return build(design, RoutingConfig.createDefault(floorplan));
	}

	// =========================================
	// BUILD WITH FLOORPLAN CONFIGURATION
	// =========================================

	public static PhysicalNetlist build(YosysDesign design, FloorplanConfig floorplan) {

		return build(design, RoutingConfig.createDefault(floorplan));
	}

	// =========================================
	// BUILD WITH ROUTING CONFIGURATION
	// =========================================

	public static PhysicalNetlist build(YosysDesign design, RoutingConfig config) {

		Objects.requireNonNull(design);

		Objects.requireNonNull(config);

		FloorplanConfig floorplan = config.getFloorplan();

		GatePlacementResult gates = RealGatePlacer.place(design, floorplan);

		TerminalPlacementResult terminals = ExternalPortPlacer.place(design, floorplan);

		return build(design, gates, terminals, config);
	}

	// =========================================
	// BUILD FROM EXISTING PLACEMENT
	// =========================================

	public static PhysicalNetlist build(YosysDesign design, GatePlacementResult gatePlacement,
			TerminalPlacementResult terminalPlacement, RoutingConfig config) {

		Objects.requireNonNull(design);

		Objects.requireNonNull(gatePlacement);

		Objects.requireNonNull(terminalPlacement);

		Objects.requireNonNull(config);

		if (!design.isConnectivityBuilt()) {

			throw new IllegalArgumentException("Logical connectivity has not been built");
		}

		if (!design.getModuleName().equals(gatePlacement.getModuleName())
				|| !design.getModuleName().equals(terminalPlacement.getModuleName())) {

			throw new IllegalArgumentException("Placement module mismatch");
		}

		FloorplanConfig floorplan = config.getFloorplan();

		requireMatchingGeometry(floorplan, gatePlacement.getConfig());

		requireMatchingGeometry(floorplan, terminalPlacement.getConfig());

		List<String> errors = new ArrayList<>();

		List<String> warnings = new ArrayList<>();

		errors.addAll(design.validateDesign().errors());

		warnings.addAll(design.validateDesign().warnings());

		errors.addAll(gatePlacement.getErrors());

		errors.addAll(terminalPlacement.getErrors());

		warnings.addAll(gatePlacement.getWarnings());

		warnings.addAll(terminalPlacement.getWarnings());

		if (!gatePlacement.isSuccessful()) {

			errors.add("Gate placement is incomplete");
		}

		if (!terminalPlacement.isSuccessful()) {

			errors.add("External terminal placement is incomplete");
		}

		List<PlacedGate> gates = gatePlacement.getPlacedGates();

		List<Terminal> terminals = terminalPlacement.getTerminals();

		return assemblePhysicalNetlist(design, config, gates, terminals, errors, warnings);
	}

	// ==========================================
	// V15: REBUILD FROM CUSTOM GATE PLACEMENT
	// ==========================================

	public static PhysicalNetlist rebuildFromPlacement(YosysDesign design, PhysicalNetlist reference,
			List<PlacedGate> placedGates) {

		Objects.requireNonNull(design);
		Objects.requireNonNull(reference);
		Objects.requireNonNull(placedGates);

		if (!design.isConnectivityBuilt()) {

			throw new IllegalArgumentException("Logical connectivity has not been built");
		}

		if (!reference.isValid()) {

			throw new IllegalArgumentException("Reference physical netlist is invalid");
		}

		if (!design.getModuleName().equals(reference.getModuleName())) {

			throw new IllegalArgumentException("Reference module mismatch");
		}

		RoutingConfig config = reference.getConfig();

		FloorplanConfig floorplan = config.getFloorplan();

		List<PlacedGate> gates = List.copyOf(placedGates);

		List<String> placementErrors = RealGatePlacer.validatePlacement(design, floorplan, gates);

		if (!placementErrors.isEmpty()) {

			throw new IllegalArgumentException("Custom placement is illegal: " + placementErrors);
		}

		List<Terminal> terminals = List.copyOf(reference.getTerminals());

		List<String> errors = new ArrayList<>(design.validateDesign().errors());

		List<String> warnings = new ArrayList<>(design.validateDesign().warnings());

		return assemblePhysicalNetlist(design, config, gates, terminals, errors, warnings);
	}

	// ==========================================
	// SHARED PHYSICAL NETLIST ASSEMBLY
	// ==========================================

	private static PhysicalNetlist assemblePhysicalNetlist(YosysDesign design, RoutingConfig config,
			List<PlacedGate> gates, List<Terminal> terminals, List<String> errors, List<String> warnings) {

		FloorplanConfig floorplan = config.getFloorplan();

		errors.addAll(RealGatePlacer.validatePlacement(design, floorplan, gates));

		List<RoutingPin> pins = new ArrayList<>();

		Set<PinKey> usedKeys = new HashSet<>();

		Set<GridPoint> usedLocations = new HashSet<>();

		// =====================================
		// CREATE EXTERNAL ROUTING PINS
		// =====================================

		for (Terminal terminal : terminals) {

			RoutingPin pin = RoutingPin.createExternalPin(

					terminal.portName(),

					terminal.bitPosition(),

					terminal.verilogIndex(),

					terminal.direction(),

					terminal.bit(),

					terminal.x(),

					terminal.y(),

					0);

			addPin(pin, config, pins, usedKeys, usedLocations, errors);
		}

		// =====================================
		// CREATE INTERNAL GATE ROUTING PINS
		// =====================================

		List<PlacedGate> orderedGates = new ArrayList<>(gates);

		orderedGates.sort(Comparator.comparing(PlacedGate::instanceName));

		for (PlacedGate gate : orderedGates) {

			YosysCell cell = design.getCells().get(gate.instanceName());

			if (cell == null) {

				errors.add("Missing logical gate: " + gate.instanceName());

				continue;
			}

			List<GatePinSpec> specifications = collectGatePins(cell, errors);

			List<GridPoint> candidates = createGatePinLocations(gate, config);

			for (GatePinSpec specification : specifications) {

				GridPoint point = selectPinLocation(

						specification,

						gate,

						candidates,

						usedLocations);

				if (point == null) {

					errors.add("Insufficient pin locations: " + gate.instanceName() + "." + specification.pinName());

					continue;
				}

				RoutingPin pin = RoutingPin.createGatePin(

						gate.instanceName(),

						specification.pinName(),

						specification.bitPosition(),

						specification.direction(),

						specification.bit(),

						point.x(),

						point.y(),

						point.layer());

				addPin(pin, config, pins, usedKeys, usedLocations, errors);
			}
		}

		// =====================================
		// GROUP PINS BY ELECTRICAL BIT
		// =====================================

		Map<BitRef, List<RoutingPin>> groupedPins = new LinkedHashMap<>();

		for (RoutingPin pin : pins) {

			groupedPins.computeIfAbsent(

					pin.getBit(),

					ignored -> new ArrayList<>()

			).add(pin);
		}

		// =====================================
		// COLLECT ORIGINAL YOSYS NETS
		// =====================================

		List<YosysNet> logicalNets = new ArrayList<>();

		logicalNets.addAll(design.getSignalNets().values());

		logicalNets.addAll(design.getConstantNets().values());

		List<RoutingNet> routingNets = new ArrayList<>();

		Set<BitRef> processedBits = new HashSet<>();

		// =====================================
		// BUILD MULTI-PIN ROUTING NETS
		// =====================================

		for (YosysNet logicalNet : logicalNets) {

			BitRef bit = logicalNet.getBit();

			processedBits.add(bit);

			List<RoutingPin> connectedPins = groupedPins.getOrDefault(bit, List.of());

			// Alias-only nets have no physical endpoints.

			if (logicalNet.getEndpointCount() == 0 && connectedPins.isEmpty()) {

				continue;
			}

			RoutingNet routingNet = new RoutingNet(

					logicalNet.getName(),

					bit,

					connectedPins,

					logicalNet.getAliases());

			routingNets.add(routingNet);

			if (connectedPins.size() != logicalNet.getEndpointCount()) {

				errors.add("Endpoint count mismatch: " + logicalNet.getName());
			}

			if (routingNet.getDriverCount() != logicalNet.getDriverCount()) {

				errors.add("Driver count mismatch: " + logicalNet.getName());
			}

			if (routingNet.getSinkCount() != logicalNet.getSinkCount()) {

				errors.add("Sink count mismatch: " + logicalNet.getName());
			}

			if (routingNet.getBidirectionalCount() != logicalNet.getBidirectionalCount()) {

				errors.add("Bidirectional count mismatch: " + logicalNet.getName());
			}

			// Verify exact logical endpoint identities.

			Set<PinKey> expectedKeys = new HashSet<>();

			for (YosysNet.Endpoint endpoint : logicalNet.getEndpoints()) {

				boolean external = design.getPorts().containsKey(endpoint.ownerName())
						&& !design.getCells().containsKey(endpoint.ownerName());

				String pinName = external

						? endpoint.ownerName()

						: endpoint.pinName();

				expectedKeys.add(new PinKey(

						external,

						endpoint.ownerName(),

						pinName,

						endpoint.bitPosition()));
			}

			Set<PinKey> actualKeys = new HashSet<>();

			for (RoutingPin pin : connectedPins) {

				actualKeys.add(pin.getKey());
			}

			if (!expectedKeys.equals(actualKeys)) {

				errors.add("Logical endpoint identity mismatch: " + logicalNet.getName());
			}

			switch (routingNet.getStatus()) {

			case ROUTABLE, SINGLE_PIN, NO_SINKS -> {
			}

			case CONSTANT -> warnings.add("Constant routing deferred: " + routingNet.getName());

			case BIDIRECTIONAL -> warnings.add("Bidirectional routing deferred: " + routingNet.getName());

			default ->
				errors.add("Unsupported or invalid net: " + routingNet.getName() + " | " + routingNet.getStatus());
			}
		}

		// =====================================
		// CHECK FOR UNRECOGNIZED ELECTRICAL BITS
		// =====================================

		for (BitRef bit : groupedPins.keySet()) {

			if (!processedBits.contains(bit)) {

				errors.add("Physical pin has no logical net: " + bit);
			}
		}

		// =====================================
		// FINAL CONNECTIVITY CHECKS
		// =====================================

		if (pins.size() != design.getTotalEndpointCount()) {

			errors.add("Total physical pin count mismatch");
		}

		if (gates.size() != design.getCellCount()) {

			errors.add("Total gate count mismatch");
		}

		if (terminals.size() != design.getTotalPortBits()) {

			errors.add("Total external terminal count mismatch");
		}

		if (usedLocations.size() != pins.size()) {

			errors.add("Global physical pin collision detected");
		}

		routingNets.sort(RoutingNet::compareRoutingPriority);

		return new PhysicalNetlist(

				design.getModuleName(),

				config,

				gates,

				terminals,

				pins,

				routingNets,

				errors.stream().distinct().toList(),

				warnings.stream().distinct().toList());
	}

	// =========================================
	// FLOORPLAN COMPATIBILITY
	// =========================================

	private static void requireMatchingGeometry(FloorplanConfig first, FloorplanConfig second) {

		if (first.getDieWidth() != second.getDieWidth()

				|| first.getDieHeight() != second.getDieHeight()

				|| first.getCoreX() != second.getCoreX()

				|| first.getCoreY() != second.getCoreY()

				|| first.getCoreWidth() != second.getCoreWidth()

				|| first.getCoreHeight() != second.getCoreHeight()

				|| first.getRowHeight() != second.getRowHeight()

				|| first.getRowSpacing() != second.getRowSpacing()

				|| first.getCellSpacing() != second.getCellSpacing()

				|| first.getTerminalSpacing() != second.getTerminalSpacing()) {

			throw new IllegalArgumentException("Incompatible floorplan configurations");
		}
	}

	// =========================================
	// COLLECT GATE PIN SPECIFICATIONS
	// =========================================

	private static List<GatePinSpec> collectGatePins(YosysCell cell, List<String> errors) {

		List<GatePinSpec> result = new ArrayList<>();

		List<String> pinNames = new ArrayList<>(cell.getConnections().keySet());

		Collections.sort(pinNames);

		for (String pinName : pinNames) {

			String direction = cell.getPinDirection(pinName);

			if (!"input".equals(direction)

					&& !"output".equals(direction)

					&& !"inout".equals(direction)) {

				errors.add("Unknown pin direction: " + cell.getName() + "." + pinName);

				continue;
			}

			List<BitRef> bits = cell.getConnections().get(pinName);

			for (int index = 0; index < bits.size(); index++) {

				result.add(new GatePinSpec(

						pinName,

						index,

						direction,

						bits.get(index)));
			}
		}

		return result;
	}

	// =========================================
	// GENERATE ABSTRACT GATE PIN LOCATIONS
	// =========================================

	private static List<GridPoint> createGatePinLocations(PlacedGate gate, RoutingConfig config) {

		List<GridPoint> points = new ArrayList<>();

		for (int layer = 0; layer < config.getLayerCount(); layer++) {

			for (int y = gate.y(); y < gate.getBottom(); y++) {

				for (int x = gate.x(); x < gate.getRight(); x++) {

					boolean boundary =

							x == gate.x()

									|| x == gate.getRight() - 1

									|| y == gate.y()

									|| y == gate.getBottom() - 1;

					if (boundary

							&& config.isValidNode(x, y, layer)) {

						points.add(new GridPoint(x, y, layer));
					}
				}
			}
		}

		return points;
	}

	// =========================================
	// SELECT PIN ACCESS POINT
	// =========================================

	private static GridPoint selectPinLocation(GatePinSpec specification, PlacedGate gate, List<GridPoint> candidates,
			Set<GridPoint> usedLocations) {

		GridPoint best = null;

		long bestScore = Long.MAX_VALUE;

		int preferredX;

		int preferredY = gate.y() + (gate.height() - 1) / 2;

		if ("output".equals(specification.direction())) {

			preferredX = gate.getRight() - 1;

		} else {

			preferredX = gate.x();
		}

		if ("inout".equals(specification.direction())) {

			preferredX = gate.x() + (gate.width() - 1) / 2;

			preferredY = gate.y();
		}

		for (GridPoint candidate : candidates) {

			if (usedLocations.contains(candidate)) {

				continue;
			}

			long distance =

					Math.abs((long) candidate.x() - preferredX)

							+ Math.abs((long) candidate.y() - preferredY);

			long score =

					distance * 10

							+ candidate.layer() * 100L;

			if (score < bestScore) {

				bestScore = score;

				best = candidate;
			}
		}

		return best;
	}

	// =========================================
	// REGISTER AND VALIDATE PIN
	// =========================================

	private static void addPin(RoutingPin pin, RoutingConfig config, List<RoutingPin> pins, Set<PinKey> usedKeys,
			Set<GridPoint> usedLocations, List<String> errors) {

		if (!pin.isValidPhysicalLocation(config)) {

			errors.add("Invalid pin location: " + pin.getDisplayName());

			return;
		}

		if (usedKeys.contains(pin.getKey())) {

			errors.add("Duplicate pin identity: " + pin.getDisplayName());

			return;
		}

		if (usedLocations.contains(pin.getLocation())) {

			errors.add("Pin location collision: " + pin.getDisplayName());

			return;
		}

		usedKeys.add(pin.getKey());

		usedLocations.add(pin.getLocation());

		pins.add(pin);
	}

	// =========================================
	// TEST UTILITIES
	// =========================================

	private static int passedTests;

	private static int failedTests;

	private static void require(boolean condition, String message) {

		if (!condition) {

			throw new AssertionError(message);
		}
	}

	private static void runTest(String name, Runnable action) {

		int number = passedTests + failedTests + 1;

		try {

			action.run();

			passedTests++;

			System.out.printf("TEST %02d PASSED | %s%n", number, name);

		} catch (Exception | AssertionError exception) {

			failedTests++;

			System.out.printf("TEST %02d FAILED | %s%n", number, name);

			System.out.println("Reason: " + exception.getMessage());

			exception.printStackTrace(System.out);
		}
	}

	private static void expectImmutable(Runnable action) {

		boolean rejected = false;

		try {

			action.run();

		} catch (UnsupportedOperationException exception) {

			rejected = true;
		}

		require(rejected, "Collection is mutable");
	}

	private static YosysDesign loadDesign(String moduleName) throws IOException {

		Path path = Path.of(

				System.getProperty("user.home"),

				"Documents",

				"SiliconRoute_EDA",

				moduleName + ".json");

		return new YosysNetlistImporter().importNetlist(path);
	}

	// =========================================
	// MAIN TEST PROGRAM
	// =========================================

	public static void main(String[] args) throws IOException {

		passedTests = 0;

		failedTests = 0;

		System.out.println("==========================================");

		System.out.println("SILICONROUTE V13 - PHYSICAL NETLIST BUILDER");

		System.out.println("Development: Day 14 - Step 4");

		System.out.println("==========================================");

		String[] modules = {

				"simple_and",

				"half_adder",

				"full_adder",

				"ripple_carry_adder",

				"alu_4bit" };

		int[] expectedGates = { 1, 2, 5, 20, 119 };

		int[] expectedNets = { 3, 4, 8, 29, 130 };

		int[] expectedPins = { 6, 10, 20, 74, 375 };

		int[] expectedTerminals = { 3, 4, 5, 14, 18 };

		Map<String, YosysDesign> logicalDesigns = new LinkedHashMap<>();

		Map<String, PhysicalNetlist> physicalDesigns = new LinkedHashMap<>();

		// =====================================
		// IMPORT AND BUILD ALL FIVE DESIGNS
		// =====================================

		for (String module : modules) {

			YosysDesign design = loadDesign(module);

			logicalDesigns.put(module, design);

			PhysicalNetlist physical = build(design);

			physicalDesigns.put(module, physical);

			physical.displaySummary();
		}

		PhysicalNetlist alu = physicalDesigns.get("alu_4bit");

		PhysicalNetlist and = physicalDesigns.get("simple_and");

		YosysDesign aluLogical = logicalDesigns.get("alu_4bit");

		System.out.println();

		System.out.println("RUNNING PHYSICAL NETLIST TESTS");

		System.out.println("------------------------------------------");

		// TESTS 1-5

		for (int i = 0; i < modules.length; i++) {

			final int index = i;

			runTest(modules[index] + " physical extraction", () -> {

				PhysicalNetlist result = physicalDesigns.get(modules[index]);

				require(result.isValid(), result.getErrors().toString());

				require(result.getGateCount() == expectedGates[index], "Gate count mismatch");

				require(result.getSignalNetCount() == expectedNets[index], "Signal net count mismatch");

				require(result.getPinCount() == expectedPins[index], "Physical pin count mismatch");

				require(result.getTerminalCount() == expectedTerminals[index], "Terminal count mismatch");
			});
		}

		// TEST 6

		runTest("ALU physical pin distribution", () -> {

			require(alu.getExternalPinCount() == 18, "External pin count mismatch");

			require(alu.getGatePinCount() == 357, "Gate pin count mismatch");

			require(alu.getPinCount() == 375, "Total pin count mismatch");
		});

		// TEST 7

		runTest("ALU optimized floorplan", () -> {

			require(alu.getConfig().getGridWidth() == 64, "Die width mismatch");

			require(alu.getConfig().getGridHeight() == 45, "Die height mismatch");
		});

		// TEST 8

		runTest("All physical pin locations valid", () -> {

			for (PhysicalNetlist result : physicalDesigns.values()) {

				for (RoutingPin pin : result.getPins()) {

					require(pin.isValidPhysicalLocation(result.getConfig()), pin.getDisplayName());
				}
			}
		});

		// TEST 9

		runTest("No global pin collisions", () -> {

			for (PhysicalNetlist result : physicalDesigns.values()) {

				require(result.getPinCollisionCount() == 0, "Pin collision detected");

				require(result.getLocationIndex().size() == result.getPinCount(), "Location index mismatch");
			}
		});

		// TEST 10

		runTest("Unique logical pin identities", () -> {

			for (PhysicalNetlist result : physicalDesigns.values()) {

				require(result.getPinIndex().size() == result.getPinCount(), "Duplicate pin identity");
			}
		});

		// TEST 11

		runTest("Gate pin ownership", () -> {

			for (PlacedGate gate : alu.getPlacedGates()) {

				List<RoutingPin> gatePins = alu.getPinsForGate(gate.instanceName());

				require(!gatePins.isEmpty(), "Gate has no physical pins");

				for (RoutingPin pin : gatePins) {

					require(

							pin.getX() >= gate.x()

									&& pin.getX() < gate.getRight()

									&& pin.getY() >= gate.y()

									&& pin.getY() < gate.getBottom(),

							"Pin outside its owning gate");
				}
			}
		});

		// TEST 12

		runTest("External terminal preservation", () -> {

			for (Terminal terminal : alu.getTerminals()) {

				PinKey key = new PinKey(

						true,

						terminal.portName(),

						terminal.portName(),

						terminal.bitPosition());

				RoutingPin pin = alu.findPin(key).orElseThrow();

				require(pin.getX() == terminal.x() && pin.getY() == terminal.y(), "Terminal coordinate mismatch");

				require(pin.getBit().equals(terminal.bit()), "Terminal electrical bit mismatch");

				require(pin.getVerilogIndex() == terminal.verilogIndex(), "Verilog index mismatch");
			}
		});

		// TEST 13

		runTest("Electrical bit preservation", () -> {

			for (RoutingNet net : alu.getNets()) {

				for (RoutingPin pin : net.getPins()) {

					require(pin.getBit().equals(net.getBit()), "Electrical connection mismatch");
				}
			}
		});

		// TEST 14

		runTest("All endpoints assigned to nets", () -> {

			for (PhysicalNetlist result : physicalDesigns.values()) {

				int count = result.getNets().stream()

						.mapToInt(RoutingNet::getPinCount)

						.sum();

				require(count == result.getPinCount(), "Missing or duplicated endpoint");
			}
		});

		// TEST 15

		runTest("ALU logical connectivity preserved", () -> {

			for (YosysNet logicalNet : aluLogical.getSignalNets().values()) {

				if (logicalNet.getEndpointCount() == 0) {

					continue;
				}

				RoutingNet physicalNet = alu.findNet(logicalNet.getBit()).orElseThrow();

				require(physicalNet.getPinCount() == logicalNet.getEndpointCount(), "Endpoint count mismatch");

				require(physicalNet.getDriverCount() == logicalNet.getDriverCount(), "Driver count mismatch");

				require(physicalNet.getSinkCount() == logicalNet.getSinkCount(), "Sink count mismatch");
			}
		});

		// TEST 16

		runTest("Net alias preservation", () -> {

			for (RoutingNet net : alu.getNets()) {

				if (!net.isSignal()) {

					continue;
				}

				YosysNet logicalNet = aluLogical.getSignalNets().get(net.getSignalId().orElseThrow());

				require(new HashSet<>(net.getAliases()).equals(new HashSet<>(logicalNet.getAliases())),
						"Alias mismatch");
			}
		});

		// TEST 17

		runTest("ALU maximum fanout", () -> {

			require(alu.getMaximumFanOut() == 9, "Maximum fanout mismatch");
		});

		// TEST 18

		runTest("Simple AND routing readiness", () -> {

			require(and.getRoutableNetCount() == 3, "AND routable net count mismatch");

			require(and.isReadyForRouting(), "AND design not ready");
		});

		// TEST 19

		runTest("Routing priority ordering", () -> {

			List<RoutingNet> ordered = alu.getRoutableNets();

			for (int i = 1; i < ordered.size(); i++) {

				require(

						RoutingNet.compareRoutingPriority(ordered.get(i - 1), ordered.get(i)) <= 0,

						"Incorrect routing priority");
			}
		});

		// TEST 20

		runTest("HPWL and MST estimates", () -> {

			for (PhysicalNetlist result : physicalDesigns.values()) {

				require(result.getTotalHPWL() > 0, "Invalid HPWL");

				require(result.getTotalMSTLength() >= result.getTotalHPWL(), "MST estimate below HPWL");
			}
		});

		// TEST 21

		runTest("Pin lookup indexes", () -> {

			for (RoutingPin pin : alu.getPins()) {

				require(alu.findPin(pin.getKey()).orElseThrow().equals(pin), "Pin key lookup failed");

				require(alu.findPinAt(pin.getLocation()).orElseThrow().equals(pin), "Pin location lookup failed");
			}
		});

		// TEST 22

		runTest("Immutable physical netlist", () -> {

			expectImmutable(() -> alu.getPins().clear());

			expectImmutable(() -> alu.getNets().clear());

			expectImmutable(() -> alu.getPlacedGates().clear());

			expectImmutable(() -> alu.getTerminals().clear());

			expectImmutable(() -> alu.getPinIndex().clear());

			expectImmutable(() -> alu.getNetIndex().clear());

			expectImmutable(() -> alu.getLocationIndex().clear());
		});

		// TEST 23

		runTest("Deterministic physical extraction", () -> {

			PhysicalNetlist repeated = build(aluLogical, alu.getConfig());

			require(repeated.isValid(), repeated.getErrors().toString());

			require(repeated.getPinIndex().equals(alu.getPinIndex()), "Pin locations are not deterministic");

			require(repeated.getTotalHPWL() == alu.getTotalHPWL(), "HPWL changed unexpectedly");
		});

		// TEST 24

		runTest("Configurable routing layers", () -> {

			RoutingConfig threeLayers = and.getConfig().withLayerCount(3);

			PhysicalNetlist result = build(logicalDesigns.get("simple_and"), threeLayers);

			require(result.isValid(), result.getErrors().toString());

			require(result.getConfig().getLayerCount() == 3, "Layer configuration mismatch");

			require(result.getPinCount() == 6, "Pin count changed");
		});

		// TEST 25

		runTest("Original logical design unchanged", () -> {

			require(aluLogical.getCellCount() == 119, "Logical gate count changed");

			require(aluLogical.getTotalEndpointCount() == 375, "Logical connectivity changed");

			require(aluLogical.validateDesign().isValid(), "Original design became invalid");
		});

		// TEST 26

		runTest("Routing readiness for all five designs", () -> {

			for (PhysicalNetlist result : physicalDesigns.values()) {

				require(result.isReadyForRouting(), result.getModuleName() + ": " + result.getErrors());

				require(result.getRoutableNetCount() > 0, "No routable nets found");
			}
		});

		// TEST 27

		runTest("Actual routing remains unperformed", () -> {

			for (PhysicalNetlist result : physicalDesigns.values()) {

				require(!result.isRoutingPerformed(), "Routing incorrectly marked complete");
			}
		});

		// TEST 28

		runTest("Combined hardware statistics", () -> {

			int totalGates = physicalDesigns.values().stream().mapToInt(PhysicalNetlist::getGateCount).sum();

			int totalNets = physicalDesigns.values().stream().mapToInt(PhysicalNetlist::getSignalNetCount).sum();

			int totalPins = physicalDesigns.values().stream().mapToInt(PhysicalNetlist::getPinCount).sum();

			int totalTerminals = physicalDesigns.values().stream().mapToInt(PhysicalNetlist::getTerminalCount).sum();

			require(totalGates == 147, "Combined gate count mismatch");

			require(totalNets == 174, "Combined signal net count mismatch");

			require(totalPins == 485, "Combined pin count mismatch");

			require(totalTerminals == 44, "Combined terminal count mismatch");
		});

		// =====================================
		// COMBINED HARDWARE SUMMARY
		// =====================================

		System.out.println();

		System.out.println("==============================================================");

		System.out.println("COMBINED REAL HARDWARE PHYSICAL NETLIST RESULTS");

		System.out.println("==============================================================");

		System.out.printf(

				"%-22s %6s %6s %6s %6s %8s%n",

				"Hardware",

				"Gates",

				"Nets",

				"Pins",

				"Ports",

				"Status");

		for (PhysicalNetlist result : physicalDesigns.values()) {

			System.out.printf(

					"%-22s %6d %6d %6d %6d %8s%n",

					result.getModuleName(),

					result.getGateCount(),

					result.getSignalNetCount(),

					result.getPinCount(),

					result.getTerminalCount(),

					result.isValid() ? "VALID" : "INVALID");
		}

		int combinedGates = 0;

		int combinedNets = 0;

		int combinedPins = 0;

		int combinedTerminals = 0;

		int combinedRoutableNets = 0;

		int combinedCollisions = 0;

		for (PhysicalNetlist result : physicalDesigns.values()) {

			combinedGates += result.getGateCount();

			combinedNets += result.getSignalNetCount();

			combinedPins += result.getPinCount();

			combinedTerminals += result.getTerminalCount();

			combinedRoutableNets += result.getRoutableNetCount();

			combinedCollisions += result.getPinCollisionCount();
		}

		System.out.println();

		System.out.println("Hardware designs: " + physicalDesigns.size());

		System.out.println("Total physical gates: " + combinedGates);

		System.out.println("Total signal nets: " + combinedNets);

		System.out.println("Total physical pins: " + combinedPins);

		System.out.println("Total external terminals: " + combinedTerminals);

		System.out.println("Total internal gate pins: " + (combinedPins - combinedTerminals));

		System.out.println("Total routable nets: " + combinedRoutableNets);

		System.out.println("Total pin collisions: " + combinedCollisions);

		// =====================================
		// FINAL TEST REPORT
		// =====================================

		System.out.println();

		System.out.println("==========================================");

		System.out.println("FINAL PHYSICAL NETLIST TEST REPORT");

		System.out.println("==========================================");

		int totalTests = passedTests + failedTests;

		System.out.println("Total tests: " + totalTests);

		System.out.println("Passed tests: " + passedTests);

		System.out.println("Failed tests: " + failedTests);

		System.out.printf(

				java.util.Locale.US,

				"Pass rate: %.2f%%%n",

				passedTests * 100.0 / totalTests);

		if (failedTests == 0) {

			System.out.println();

			System.out.println("ALL 28 PHYSICAL NETLIST TESTS PASSED!");

			System.out.println("REAL YOSYS NETLIST INTEGRATION: VERIFIED");

			System.out.println("PHYSICAL GATE PIN EXTRACTION: VERIFIED");

			System.out.println("EXTERNAL TERMINAL INTEGRATION: VERIFIED");

			System.out.println("MULTI-PIN NET GENERATION: VERIFIED");

			System.out.println("ELECTRICAL CONNECTIVITY: VERIFIED");

			System.out.println("PIN COLLISION CHECKING: VERIFIED");

			System.out.println("ALL FIVE HARDWARE DESIGNS: VERIFIED");

			System.out.println("ACTUAL ROUTING: NOT PERFORMED");

			System.out.println("DAY 14 STEP 4 COMPLETE!");

			System.out.println("NEXT: RoutingGrid.java");

		} else {

			throw new AssertionError("Physical netlist tests failed");
		}

		System.out.println("==========================================");
	}
}