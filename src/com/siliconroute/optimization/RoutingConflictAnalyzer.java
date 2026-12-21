package com.siliconroute.optimization;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.PriorityQueue;
import java.util.Set;

import com.siliconroute.eda.YosysCell.BitRef;
import com.siliconroute.eda.YosysDesign;
import com.siliconroute.eda.YosysNetlistImporter;
import com.siliconroute.realrouting.MultiLayerRouter;
import com.siliconroute.realrouting.MultiLayerRouter.DesignRoutingResult;
import com.siliconroute.realrouting.MultiLayerRouter.NetRouteResult;
import com.siliconroute.realrouting.MultiLayerRouter.RouterOptions;
import com.siliconroute.realrouting.PhysicalNetlistBuilder;
import com.siliconroute.realrouting.PhysicalNetlistBuilder.PhysicalNetlist;
import com.siliconroute.realrouting.RoutingConfig;
import com.siliconroute.realrouting.RoutingGrid;
import com.siliconroute.realrouting.RoutingNet;
import com.siliconroute.realrouting.RoutingPin;
import com.siliconroute.realrouting.RoutingPin.GridPoint;

public final class RoutingConflictAnalyzer {

	public static final String VERSION = "V14";

	private static final Path EDA_DIRECTORY = Path.of(System.getProperty("user.home"), "Documents", "SiliconRoute_EDA");

	private static final Path REPORT_DIRECTORY = EDA_DIRECTORY.resolve("conflict_reports");

	private static int passedTests;
	private static int failedTests;

	private RoutingConflictAnalyzer() {
	}

	// =========================================
	// CONFLICT CLASSIFICATION
	// =========================================

	public enum ConflictType {

		OCCUPANCY_CONFLICT,

		STATIC_TOPOLOGY_DISCONNECTED,

		NO_OCCUPANCY_CONFLICT,

		SEARCH_LIMIT_REACHED
	}

	public enum Severity {

		NONE,

		LOW,

		MEDIUM,

		HIGH,

		CRITICAL
	}

	// =========================================
	// ANALYSIS OPTIONS
	// =========================================

	public record AnalysisOptions(int maxSearchNodes, int hotspotLimit) {

		public AnalysisOptions {

			if (maxSearchNodes < 1) {

				throw new IllegalArgumentException("Invalid search limit");
			}

			if (hotspotLimit < 1) {

				throw new IllegalArgumentException("Invalid hotspot limit");
			}
		}

		public static AnalysisOptions createDefault() {

			return new AnalysisOptions(250000, 25);
		}
	}

	// =========================================
	// ELECTRICAL IDENTIFICATION
	// =========================================

	private static String bitName(BitRef bit) {

		return bit.isSignal() ? "SIGNAL(" + bit.getSignalId() + ")" : "CONSTANT(" + bit.getConstant() + ")";
	}

	// =========================================
	// SEARCH COST
	// =========================================

	private record SearchCost(int blockedNodes, long movementCost) implements Comparable<SearchCost> {

		@Override
		public int compareTo(SearchCost other) {

			int comparison = Integer.compare(blockedNodes, other.blockedNodes);

			if (comparison != 0) {
				return comparison;
			}

			return Long.compare(movementCost, other.movementCost);
		}
	}

	private record SearchNode(GridPoint point, SearchCost cost, long sequence) {
	}

	// =========================================
	// DIAGNOSTIC PATH RESULT
	// =========================================

	public record ConflictPath(boolean found, boolean searchLimitReached, List<GridPoint> path,
			Map<BitRef, Integer> blockingNets, int blockedNodeCount, long movementCost, int expandedNodes) {

		public ConflictPath {

			path = List.copyOf(path);

			blockingNets = Collections.unmodifiableMap(new LinkedHashMap<>(blockingNets));
		}

		public int getBlockingNetCount() {

			return blockingNets.size();
		}

		public long getWireLength() {

			return RoutingGrid.calculatePathWireLength(path);
		}

		public int getViaCount() {

			return RoutingGrid.calculatePathViaCount(path);
		}

		public boolean requiresRipUp() {

			return found && blockedNodeCount > 0;
		}
	}

	// =========================================
	// FAILED SINK CONFLICT
	// =========================================

	public record SinkConflict(String netName, BitRef netBit, String sinkName, GridPoint driverLocation,
			GridPoint sinkLocation, ConflictType type, Severity severity, ConflictPath diagnosticPath) {

		public int getBlockingNetCount() {

			return diagnosticPath.getBlockingNetCount();
		}

		public int getBlockedNodeCount() {

			return diagnosticPath.blockedNodeCount();
		}

		public Map<BitRef, Integer> getBlockingNets() {

			return diagnosticPath.blockingNets();
		}

		public boolean isRecoverableCandidate() {

			return type == ConflictType.OCCUPANCY_CONFLICT;
		}
	}

	// =========================================
	// BLOCKING NET RANKING
	// =========================================

	public record BlockingNetMetrics(BitRef bit, String netName, int affectedSinkCount, int affectedNetCount,
			long totalBlockedNodeHits, int criticalConflictCount, int fanOut, long existingWireLength,
			boolean fullyRouted) {

		public long getConflictScore() {

			return affectedSinkCount * 10L + affectedNetCount * 5L + totalBlockedNodeHits + criticalConflictCount * 15L;
		}

		public double getConflictDensity() {

			return existingWireLength == 0 ? 0.0 : totalBlockedNodeHits * 1.0 / existingWireLength;
		}

		public String getElectricalName() {

			return bitName(bit);
		}
	}

	// =========================================
	// CONFLICT HOTSPOT
	// =========================================

	public record ConflictHotspot(GridPoint location, BitRef blockingBit, String blockingNetName,
			int affectedSinkCount) {

		public String getLayerName() {

			return "M" + (location.layer() + 1);
		}
	}

	// =========================================
	// INTERNAL ACCUMULATOR
	// =========================================

	private static final class BlockingAccumulator {

		private final BitRef bit;

		private final Set<BitRef> affectedNets = new LinkedHashSet<>();

		private int affectedSinks;

		private long blockedNodeHits;

		private int criticalConflicts;

		private BlockingAccumulator(BitRef bit) {

			this.bit = bit;
		}

		private void add(SinkConflict conflict, int nodeHits) {

			affectedSinks++;

			affectedNets.add(conflict.netBit());

			blockedNodeHits += nodeHits;

			if (conflict.severity() == Severity.CRITICAL) {

				criticalConflicts++;
			}
		}
	}

	// =========================================
	// COMPLETE CONFLICT REPORT
	// =========================================

	public static final class ConflictReport {

		private final String moduleName;

		private final int layerCount;

		private final int totalNets;

		private final int routedNets;

		private final int connectedSinks;

		private final int failedSinks;

		private final List<SinkConflict> conflicts;

		private final List<BlockingNetMetrics> blockingNets;

		private final List<ConflictHotspot> hotspots;

		private final double elapsedMilliseconds;

		private ConflictReport(DesignRoutingResult routing, List<SinkConflict> conflicts,
				List<BlockingNetMetrics> blockingNets, List<ConflictHotspot> hotspots, double elapsedMilliseconds) {

			this.moduleName = routing.getModuleName();

			this.layerCount = routing.getNetlist().getConfig().getLayerCount();

			this.totalNets = routing.getTotalNetCount();

			this.routedNets = routing.getRoutedNetCount();

			this.connectedSinks = routing.getConnectedSinkCount();

			this.failedSinks = routing.getFailedSinkCount();

			this.conflicts = List.copyOf(conflicts);

			this.blockingNets = List.copyOf(blockingNets);

			this.hotspots = List.copyOf(hotspots);

			this.elapsedMilliseconds = elapsedMilliseconds;
		}

		public String getModuleName() {

			return moduleName;
		}

		public int getLayerCount() {

			return layerCount;
		}

		public int getTotalNetCount() {

			return totalNets;
		}

		public int getRoutedNetCount() {

			return routedNets;
		}

		public int getConnectedSinkCount() {

			return connectedSinks;
		}

		public int getFailedSinkCount() {

			return failedSinks;
		}

		public List<SinkConflict> getConflicts() {

			return conflicts;
		}

		public List<BlockingNetMetrics> getBlockingNets() {

			return blockingNets;
		}

		public List<ConflictHotspot> getHotspots() {

			return hotspots;
		}

		public double getElapsedMilliseconds() {

			return elapsedMilliseconds;
		}

		public int getAnalyzedSinkCount() {

			return conflicts.size();
		}

		public int getUniqueBlockingNetCount() {

			return blockingNets.size();
		}

		public int getAffectedNetCount() {

			Set<BitRef> bits = new HashSet<>();

			for (SinkConflict conflict : conflicts) {

				if (conflict.isRecoverableCandidate()) {

					bits.add(conflict.netBit());
				}
			}

			return bits.size();
		}

		public int getConflictCount(ConflictType type) {

			return (int) conflicts.stream().filter(conflict -> conflict.type() == type).count();
		}

		public int getSeverityCount(Severity severity) {

			return (int) conflicts.stream().filter(conflict -> conflict.severity() == severity).count();
		}

		public int getOccupancyConflictCount() {

			return getConflictCount(ConflictType.OCCUPANCY_CONFLICT);
		}

		public int getCriticalConflictCount() {

			return getSeverityCount(Severity.CRITICAL);
		}

		public long getTotalBlockedNodeHits() {

			return conflicts.stream().mapToLong(SinkConflict::getBlockedNodeCount).sum();
		}

		public long getTotalExpandedNodes() {

			return conflicts.stream().mapToLong(conflict -> conflict.diagnosticPath().expandedNodes()).sum();
		}

		public double getSinkConnectivity() {

			int total = connectedSinks + failedSinks;

			return total == 0 ? 0.0 : connectedSinks * 100.0 / total;
		}

		public double getOccupancyConflictPercentage() {

			return failedSinks == 0 ? 0.0 : getOccupancyConflictCount() * 100.0 / failedSinks;
		}

		public double getAverageBlockingNetsPerConflict() {

			int count = getOccupancyConflictCount();

			return count == 0 ? 0.0
					: conflicts.stream().mapToInt(SinkConflict::getBlockingNetCount).sum() * 1.0 / count;
		}

		public Optional<BlockingNetMetrics> getHighestPriorityBlockingNet() {

			return blockingNets.stream().findFirst();
		}

		public List<BlockingNetMetrics> getTopBlockingNets(int limit) {

			if (limit < 0) {

				throw new IllegalArgumentException("Invalid ranking limit");
			}

			return blockingNets.stream().limit(limit).toList();
		}

		public List<SinkConflict> getConflictsBlockedBy(BitRef bit) {

			return conflicts.stream().filter(conflict -> conflict.getBlockingNets().containsKey(bit)).toList();
		}

		public Map<ConflictType, Integer> getConflictDistribution() {

			Map<ConflictType, Integer> result = new LinkedHashMap<>();

			for (ConflictType type : ConflictType.values()) {

				result.put(type, getConflictCount(type));
			}

			return Collections.unmodifiableMap(result);
		}

		public Map<Severity, Integer> getSeverityDistribution() {

			Map<Severity, Integer> result = new LinkedHashMap<>();

			for (Severity severity : Severity.values()) {

				result.put(severity, getSeverityCount(severity));
			}

			return Collections.unmodifiableMap(result);
		}

		public boolean isAnalysisComplete() {

			return conflicts.size() == failedSinks

					&& getConflictCount(ConflictType.SEARCH_LIMIT_REACHED) == 0;
		}

		public String createTextReport() {

			StringBuilder output = new StringBuilder();

			output.append("SILICONROUTE V14 - ROUTING CONFLICT REPORT\n");

			output.append("==========================================\n");

			output.append("Module: ").append(moduleName).append("\n");

			output.append("Metal layers: ").append(layerCount).append("\n");

			output.append("Total nets: ").append(totalNets).append("\n");

			output.append("Fully routed nets: ").append(routedNets).append("\n");

			output.append("Connected sinks: ").append(connectedSinks).append("\n");

			output.append("Failed sinks: ").append(failedSinks).append("\n");

			output.append(String.format(Locale.US, "Sink connectivity: %.2f%%%n", getSinkConnectivity()));

			output.append("Analyzed failed sinks: ").append(getAnalyzedSinkCount()).append("\n");

			output.append("Unique blocking nets: ").append(getUniqueBlockingNetCount()).append("\n");

			output.append("Affected electrical nets: ").append(getAffectedNetCount()).append("\n");

			output.append("Total blocked node hits: ").append(getTotalBlockedNodeHits()).append("\n");

			output.append(String.format(Locale.US, "Average blocking nets per conflict: %.2f%n",
					getAverageBlockingNetsPerConflict()));

			output.append("\nCONFLICT DISTRIBUTION\n");

			for (var entry : getConflictDistribution().entrySet()) {

				output.append(entry.getKey()).append(": ").append(entry.getValue()).append("\n");
			}

			output.append("\nSEVERITY DISTRIBUTION\n");

			for (var entry : getSeverityDistribution().entrySet()) {

				output.append(entry.getKey()).append(": ").append(entry.getValue()).append("\n");
			}

			output.append("\nTOP BLOCKING NETS\n");

			int rank = 1;

			for (BlockingNetMetrics metrics : getTopBlockingNets(10)) {

				output.append(String.format(Locale.US,
						"%d. %s | Affected sinks: %d" + " | Affected nets: %d" + " | Score: %d%n", rank++,
						metrics.netName(), metrics.affectedSinkCount(), metrics.affectedNetCount(),
						metrics.getConflictScore()));
			}

			output.append("\nAnalysis complete: ").append(isAnalysisComplete()).append("\n");

			output.append(String.format(Locale.US, "Analysis time: %.3f ms%n", elapsedMilliseconds));

			output.append("\nDiagnostic paths are hypothetical.\n");

			output.append("Foreign wires were not actually removed.\n");

			output.append("Blocking nets are path-specific candidates.\n");

			output.append("Conflict scores are heuristic priorities.\n");

			output.append("Routing modification: NOT PERFORMED\n");

			output.append("Manufacturing sign-off: NOT PERFORMED\n");

			return output.toString();
		}

		public void displaySummary() {

			System.out.println(createTextReport());
		}
	}

	// =========================================
	// LEGAL DIAGNOSTIC TRAVERSAL
	// =========================================

	private static boolean canDiagnoseThrough(RoutingGrid staticGrid, GridPoint point, BitRef bit) {

		return staticGrid.canTraverse(point, bit);
	}

	private static int occupancyPenalty(RoutingGrid occupiedGrid, GridPoint point, BitRef bit) {

		Optional<BitRef> owner = occupiedGrid.getWireOwner(point);

		if (owner.isEmpty() || owner.get().equals(bit)) {

			return 0;
		}

		return 1;
	}

	// =========================================
	// PATH RECONSTRUCTION
	// =========================================

	private static List<GridPoint> reconstructPath(Map<GridPoint, GridPoint> parents, GridPoint target) {

		List<GridPoint> path = new ArrayList<>();

		GridPoint current = target;

		while (current != null) {

			path.add(current);

			current = parents.get(current);
		}

		Collections.reverse(path);

		return path;
	}

	private static ConflictPath emptyPath(boolean searchLimitReached, int expandedNodes) {

		return new ConflictPath(false, searchLimitReached, List.of(), Map.of(), 0, 0, expandedNodes);
	}

	// =========================================
	// OCCUPANCY-AWARE DIJKSTRA SEARCH
	// =========================================

	public static ConflictPath findConflictPath(RoutingGrid staticGrid, RoutingGrid occupiedGrid, BitRef bit,
			GridPoint source, GridPoint target, AnalysisOptions options) {

		Objects.requireNonNull(staticGrid);
		Objects.requireNonNull(occupiedGrid);
		Objects.requireNonNull(bit);
		Objects.requireNonNull(source);
		Objects.requireNonNull(target);
		Objects.requireNonNull(options);

		RoutingConfig config = occupiedGrid.getConfig();

		if (staticGrid.getConfig() != config) {

			throw new IllegalArgumentException("Diagnostic grids must share routing configuration");
		}

		if (!canDiagnoseThrough(staticGrid, source, bit)

				|| !canDiagnoseThrough(staticGrid, target, bit)) {

			return emptyPath(false, 0);
		}

		Comparator<SearchNode> comparator = Comparator.comparing(SearchNode::cost)

				.thenComparingLong(SearchNode::sequence);

		PriorityQueue<SearchNode> queue = new PriorityQueue<>(comparator);

		Map<GridPoint, SearchCost> bestCosts = new HashMap<>();

		Map<GridPoint, GridPoint> parents = new HashMap<>();

		long sequence = 0;

		SearchCost initialCost = new SearchCost(occupancyPenalty(occupiedGrid, source, bit), 0);

		bestCosts.put(source, initialCost);

		queue.add(new SearchNode(source, initialCost, sequence++));

		int expanded = 0;

		while (!queue.isEmpty()) {

			SearchNode current = queue.poll();

			if (!current.cost().equals(bestCosts.get(current.point()))) {

				continue;
			}

			if (expanded >= options.maxSearchNodes()) {

				return emptyPath(true, expanded);
			}

			expanded++;

			if (current.point().equals(target)) {

				List<GridPoint> path = reconstructPath(parents, target);

				Map<BitRef, Integer> blockers = new LinkedHashMap<>();

				int blockedNodes = 0;

				for (GridPoint point : path) {

					Optional<BitRef> owner = occupiedGrid.getWireOwner(point);

					if (owner.isPresent()

							&& !owner.get().equals(bit)) {

						blockers.merge(owner.get(), 1, Integer::sum);

						blockedNodes++;
					}
				}

				return new ConflictPath(true, false, path, blockers, blockedNodes, current.cost().movementCost(),
						expanded);
			}

			for (GridPoint neighbor : staticGrid.getNeighbors(current.point())) {

				if (!canDiagnoseThrough(staticGrid, neighbor, bit)) {

					continue;
				}

				GridPoint from = current.point();

				if (!config.canMove(from.x(), from.y(), from.layer(), neighbor.x(), neighbor.y(), neighbor.layer())) {

					continue;
				}

				int additionalBlock = occupancyPenalty(occupiedGrid, neighbor, bit);

				long moveCost = config.calculateBaseMoveCost(from.x(), from.y(), from.layer(), neighbor.x(),
						neighbor.y(), neighbor.layer());

				SearchCost candidate = new SearchCost(

						current.cost().blockedNodes() + additionalBlock,

						current.cost().movementCost() + moveCost);

				SearchCost previous = bestCosts.get(neighbor);

				if (previous == null

						|| candidate.compareTo(previous) < 0) {

					bestCosts.put(neighbor, candidate);

					parents.put(neighbor, current.point());

					queue.add(new SearchNode(neighbor, candidate, sequence++));
				}
			}
		}

		return emptyPath(false, expanded);
	}

	// =========================================
	// CONFLICT CLASSIFICATION
	// =========================================

	public static ConflictType classifyConflict(ConflictPath path) {

		if (path.searchLimitReached()) {

			return ConflictType.SEARCH_LIMIT_REACHED;
		}

		if (!path.found()) {

			return ConflictType.STATIC_TOPOLOGY_DISCONNECTED;
		}

		if (path.blockedNodeCount() > 0) {

			return ConflictType.OCCUPANCY_CONFLICT;
		}

		return ConflictType.NO_OCCUPANCY_CONFLICT;
	}

	// =========================================
	// CONFLICT SEVERITY
	// =========================================

	public static Severity calculateSeverity(int blockingNets, int blockedNodes) {

		if (blockingNets < 0 || blockedNodes < 0) {

			throw new IllegalArgumentException("Negative conflict count");
		}

		if (blockingNets == 0 && blockedNodes == 0) {

			return Severity.NONE;
		}

		if (blockingNets >= 5 || blockedNodes >= 15) {

			return Severity.CRITICAL;
		}

		if (blockingNets >= 3 || blockedNodes >= 8) {

			return Severity.HIGH;
		}

		if (blockingNets >= 2 || blockedNodes >= 4) {

			return Severity.MEDIUM;
		}

		return Severity.LOW;
	}

	// =========================================
	// ANALYZE COMPLETE ROUTING DESIGN
	// =========================================

	public static ConflictReport analyze(DesignRoutingResult routing) {

		return analyze(routing, AnalysisOptions.createDefault());
	}

	public static ConflictReport analyze(DesignRoutingResult routing, AnalysisOptions options) {

		Objects.requireNonNull(routing);
		Objects.requireNonNull(options);

		long start = System.nanoTime();

		PhysicalNetlist netlist = routing.getNetlist();

		RoutingGrid occupiedGrid = routing.getGrid();

		if (!occupiedGrid.isValid()) {

			throw new IllegalArgumentException("Invalid routing grid");
		}

		RoutingGrid staticGrid = RoutingGrid.fromPhysicalNetlist(netlist);

		List<SinkConflict> conflicts = new ArrayList<>();

		Map<BitRef, BlockingAccumulator> accumulators = new LinkedHashMap<>();

		Map<GridPoint, Integer> hotspotCounts = new LinkedHashMap<>();

		Map<BitRef, NetRouteResult> routeIndex = new LinkedHashMap<>();

		for (NetRouteResult result : routing.getResults()) {

			routeIndex.put(result.net().getBit(), result);
		}

		for (NetRouteResult result : routing.getResults()) {

			RoutingNet net = result.net();

			if (!net.isRoutable() || result.getFailedSinkCount() == 0) {

				continue;
			}

			RoutingPin driver = net.getPrimaryDriver().orElseThrow();

			for (RoutingPin sink : result.failedSinks()) {

				ConflictPath path = findConflictPath(staticGrid, occupiedGrid, net.getBit(), driver.getLocation(),
						sink.getLocation(), options);

				ConflictType type = classifyConflict(path);

				Severity severity = calculateSeverity(path.getBlockingNetCount(), path.blockedNodeCount());

				SinkConflict conflict = new SinkConflict(net.getName(), net.getBit(), sink.getDisplayName(),
						driver.getLocation(), sink.getLocation(), type, severity, path);

				conflicts.add(conflict);

				for (var entry : path.blockingNets().entrySet()) {

					BlockingAccumulator accumulator = accumulators.computeIfAbsent(entry.getKey(),
							BlockingAccumulator::new);

					accumulator.add(conflict, entry.getValue());
				}

				for (GridPoint point : path.path()) {

					Optional<BitRef> owner = occupiedGrid.getWireOwner(point);

					if (owner.isPresent()

							&& !owner.get().equals(net.getBit())) {

						hotspotCounts.merge(point, 1, Integer::sum);
					}
				}
			}
		}

		List<BlockingNetMetrics> blockingNets = new ArrayList<>();

		for (BlockingAccumulator accumulator : accumulators.values()) {

			NetRouteResult existing = routeIndex.get(accumulator.bit);

			String name = existing == null

					? bitName(accumulator.bit)

					: existing.net().getName();

			int fanOut = existing == null

					? 0

					: existing.net().getFanOut();

			long wireLength = existing == null

					? 0

					: existing.getWireLength();

			boolean fullyRouted = existing != null

					&& existing.isFullyRouted();

			blockingNets.add(new BlockingNetMetrics(accumulator.bit, name, accumulator.affectedSinks,
					accumulator.affectedNets.size(), accumulator.blockedNodeHits, accumulator.criticalConflicts, fanOut,
					wireLength, fullyRouted));
		}

		blockingNets.sort(Comparator.comparingLong(BlockingNetMetrics::getConflictScore).reversed()

				.thenComparing(Comparator.comparingInt(BlockingNetMetrics::affectedSinkCount).reversed())

				.thenComparing(BlockingNetMetrics::netName)

				.thenComparing(BlockingNetMetrics::getElectricalName));

		List<ConflictHotspot> hotspots = new ArrayList<>();

		for (var entry : hotspotCounts.entrySet()) {

			BitRef owner = occupiedGrid.getWireOwner(entry.getKey()).orElseThrow();

			NetRouteResult existing = routeIndex.get(owner);

			String name = existing == null

					? bitName(owner)

					: existing.net().getName();

			hotspots.add(new ConflictHotspot(entry.getKey(), owner, name, entry.getValue()));
		}

		hotspots.sort(Comparator.comparingInt(ConflictHotspot::affectedSinkCount).reversed()

				.thenComparingInt(hotspot -> hotspot.location().layer())

				.thenComparingInt(hotspot -> hotspot.location().y())

				.thenComparingInt(hotspot -> hotspot.location().x()));

		hotspots = new ArrayList<>(hotspots.stream().limit(options.hotspotLimit()).toList());

		double elapsed = (System.nanoTime() - start) / 1_000_000.0;

		return new ConflictReport(routing, conflicts, blockingNets, hotspots, elapsed);
	}

	// =========================================
	// CSV UTILITIES
	// =========================================

	private static String csv(String value) {

		return "\"" + value.replace("\"", "\"\"") + "\"";
	}

	public static String createConflictCSV(ConflictReport report) {

		StringBuilder output = new StringBuilder();

		output.append("Net,Electrical_Bit,Sink," + "Driver_Location,Sink_Location," + "Conflict_Type,Severity,"
				+ "Blocking_Net_Count,Blocked_Node_Count," + "Blocking_Nets,Diagnostic_Wire_Length,"
				+ "Diagnostic_Vias,Expanded_Nodes\n");

		for (SinkConflict conflict : report.getConflicts()) {

			List<String> blockers = new ArrayList<>();

			for (var entry : conflict.getBlockingNets().entrySet()) {

				blockers.add(bitName(entry.getKey()) + ":" + entry.getValue());
			}

			output.append(csv(conflict.netName())).append(",");

			output.append(csv(bitName(conflict.netBit()))).append(",");

			output.append(csv(conflict.sinkName())).append(",");

			output.append(csv(conflict.driverLocation().toString())).append(",");

			output.append(csv(conflict.sinkLocation().toString())).append(",");

			output.append(conflict.type()).append(",");

			output.append(conflict.severity()).append(",");

			output.append(conflict.getBlockingNetCount()).append(",");

			output.append(conflict.getBlockedNodeCount()).append(",");

			output.append(csv(String.join(";", blockers))).append(",");

			output.append(conflict.diagnosticPath().getWireLength()).append(",");

			output.append(conflict.diagnosticPath().getViaCount()).append(",");

			output.append(conflict.diagnosticPath().expandedNodes()).append("\n");
		}

		return output.toString();
	}

	public static String createBlockingNetCSV(ConflictReport report) {

		StringBuilder output = new StringBuilder();

		output.append(
				"Rank,Net,Electrical_Bit," + "Affected_Sinks,Affected_Nets," + "Blocked_Node_Hits,Critical_Conflicts,"
						+ "Fanout,Existing_Wire_Length," + "Fully_Routed,Conflict_Score," + "Conflict_Density\n");

		int rank = 1;

		for (BlockingNetMetrics metrics : report.getBlockingNets()) {

			output.append(rank++).append(",");

			output.append(csv(metrics.netName())).append(",");

			output.append(csv(metrics.getElectricalName())).append(",");

			output.append(metrics.affectedSinkCount()).append(",");

			output.append(metrics.affectedNetCount()).append(",");

			output.append(metrics.totalBlockedNodeHits()).append(",");

			output.append(metrics.criticalConflictCount()).append(",");

			output.append(metrics.fanOut()).append(",");

			output.append(metrics.existingWireLength()).append(",");

			output.append(metrics.fullyRouted()).append(",");

			output.append(metrics.getConflictScore()).append(",");

			output.append(String.format(Locale.US, "%.4f%n", metrics.getConflictDensity()));
		}

		return output.toString();
	}

	public static String createHotspotCSV(ConflictReport report) {

		StringBuilder output = new StringBuilder();

		output.append("Rank,X,Y,Layer,Blocking_Net," + "Electrical_Bit,Affected_Sinks\n");

		int rank = 1;

		for (ConflictHotspot hotspot : report.getHotspots()) {

			output.append(rank++).append(",");

			output.append(hotspot.location().x()).append(",");

			output.append(hotspot.location().y()).append(",");

			output.append(hotspot.getLayerName()).append(",");

			output.append(csv(hotspot.blockingNetName())).append(",");

			output.append(csv(bitName(hotspot.blockingBit()))).append(",");

			output.append(hotspot.affectedSinkCount()).append("\n");
		}

		return output.toString();
	}

	public static String createCombinedCSV(List<ConflictReport> reports) {

		StringBuilder output = new StringBuilder();

		output.append("Module,Layers,Total_Nets,Routed_Nets," + "Connected_Sinks,Failed_Sinks,"
				+ "Sink_Connectivity,Analyzed_Sinks," + "Occupancy_Conflicts,Static_Disconnections,"
				+ "No_Occupancy_Conflict,Search_Limits," + "Unique_Blocking_Nets,Affected_Nets,"
				+ "Low,Medium,High,Critical," + "Blocked_Node_Hits," + "Average_Blocking_Nets,"
				+ "Expanded_Nodes,Analysis_ms\n");

		for (ConflictReport report : reports) {

			output.append(csv(report.getModuleName())).append(",");

			output.append(report.getLayerCount()).append(",");

			output.append(report.getTotalNetCount()).append(",");

			output.append(report.getRoutedNetCount()).append(",");

			output.append(report.getConnectedSinkCount()).append(",");

			output.append(report.getFailedSinkCount()).append(",");

			output.append(String.format(Locale.US, "%.4f,", report.getSinkConnectivity()));

			output.append(report.getAnalyzedSinkCount()).append(",");

			output.append(report.getOccupancyConflictCount()).append(",");

			output.append(report.getConflictCount(ConflictType.STATIC_TOPOLOGY_DISCONNECTED)).append(",");

			output.append(report.getConflictCount(ConflictType.NO_OCCUPANCY_CONFLICT)).append(",");

			output.append(report.getConflictCount(ConflictType.SEARCH_LIMIT_REACHED)).append(",");

			output.append(report.getUniqueBlockingNetCount()).append(",");

			output.append(report.getAffectedNetCount()).append(",");

			output.append(report.getSeverityCount(Severity.LOW)).append(",");

			output.append(report.getSeverityCount(Severity.MEDIUM)).append(",");

			output.append(report.getSeverityCount(Severity.HIGH)).append(",");

			output.append(report.getCriticalConflictCount()).append(",");

			output.append(report.getTotalBlockedNodeHits()).append(",");

			output.append(String.format(Locale.US, "%.4f,", report.getAverageBlockingNetsPerConflict()));

			output.append(report.getTotalExpandedNodes()).append(",");

			output.append(String.format(Locale.US, "%.3f%n", report.getElapsedMilliseconds()));
		}

		return output.toString();
	}

	// =========================================
	// EXPORT REPORTS
	// =========================================

	private static Path writeReport(String fileName, String content) throws IOException {

		Files.createDirectories(REPORT_DIRECTORY);

		Path path = REPORT_DIRECTORY.resolve(fileName);

		Files.writeString(path, content, StandardCharsets.UTF_8);

		return path;
	}

	public static List<Path> exportReports(ConflictReport report, String prefix) throws IOException {

		List<Path> files = new ArrayList<>();

		files.add(writeReport(prefix + "_conflict_report.txt", report.createTextReport()));

		files.add(writeReport(prefix + "_sink_conflicts.csv", createConflictCSV(report)));

		files.add(writeReport(prefix + "_blocking_nets.csv", createBlockingNetCSV(report)));

		files.add(writeReport(prefix + "_conflict_hotspots.csv", createHotspotCSV(report)));

		return List.copyOf(files);
	}

	// =========================================
	// TEST UTILITIES
	// =========================================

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
		}
	}

	// =========================================
	// SYNTHETIC CONFLICT TESTS
	// =========================================

	private static void runSyntheticTests() {

		RoutingConfig config = RoutingConfig.createDefault().withLayerCount(1);

		RoutingGrid staticGrid = new RoutingGrid(config);

		RoutingGrid occupiedGrid = new RoutingGrid(config);

		BitRef requestedBit = BitRef.signal(9001);

		BitRef blockingBit = BitRef.signal(9002);

		GridPoint source = new GridPoint(1, 1, 0);

		GridPoint target = new GridPoint(5, 1, 0);

		AnalysisOptions options = AnalysisOptions.createDefault();

		// TEST 01

		runTest("Conflict-free diagnostic path", () -> {

			ConflictPath path = findConflictPath(staticGrid, occupiedGrid, requestedBit, source, target, options);

			require(path.found(), "Path missing");

			require(path.blockedNodeCount() == 0, "Unexpected occupancy");

			require(classifyConflict(path) == ConflictType.NO_OCCUPANCY_CONFLICT, "Incorrect classification");
		});

		// TEST 02

		runTest("Diagnostic search avoids foreign wires", () -> {

			GridPoint blocker = new GridPoint(3, 1, 0);

			require(occupiedGrid.reservePath(blockingBit, List.of(blocker)), "Cannot create synthetic wire");

			ConflictPath path = findConflictPath(staticGrid, occupiedGrid, requestedBit, source, target, options);

			require(path.found(), "Path missing");

			require(path.blockedNodeCount() == 0, "Free detour not selected");

			require(!path.path().contains(blocker), "Foreign wire not avoided");
		});

		// TEST 03

		runTest("Forced occupancy conflict detected", () -> {

			RoutingGrid corridorStatic = new RoutingGrid(config);

			RoutingGrid corridorOccupied = new RoutingGrid(config);

			for (int y = 0; y < config.getGridHeight(); y++) {

				if (y == 1) {
					continue;
				}

				for (int x = 0; x < config.getGridWidth(); x++) {

					GridPoint obstacle = new GridPoint(x, y, 0);

					corridorStatic.addObstacle(obstacle);

					corridorOccupied.addObstacle(obstacle);
				}
			}

			GridPoint blocker = new GridPoint(3, 1, 0);

			require(corridorOccupied.reservePath(blockingBit, List.of(blocker)), "Cannot reserve corridor wire");

			ConflictPath path = findConflictPath(corridorStatic, corridorOccupied, requestedBit, source, target,
					options);

			require(path.found(), "Path missing");

			require(path.blockedNodeCount() == 1, "Incorrect blocked node count");

			require(path.blockingNets().containsKey(blockingBit), "Blocking net not identified");

			require(classifyConflict(path) == ConflictType.OCCUPANCY_CONFLICT, "Incorrect conflict classification");
		});

		// TEST 04

		runTest("Static disconnection detected", () -> {

			RoutingGrid disconnected = new RoutingGrid(config);

			for (int y = 0; y < config.getGridHeight(); y++) {

				disconnected.addObstacle(new GridPoint(3, y, 0));
			}

			ConflictPath path = findConflictPath(disconnected, disconnected, requestedBit, source, target, options);

			require(!path.found(), "Obstacle barrier crossed");

			require(classifyConflict(path) == ConflictType.STATIC_TOPOLOGY_DISCONNECTED,
					"Incorrect topology classification");
		});

		// TEST 05

		runTest("Search limit respected", () -> {

			ConflictPath path = findConflictPath(staticGrid, occupiedGrid, requestedBit, source, target,
					new AnalysisOptions(1, 10));

			require(path.searchLimitReached(), "Search limit ignored");

			require(classifyConflict(path) == ConflictType.SEARCH_LIMIT_REACHED, "Incorrect search classification");
		});

		// TEST 06

		runTest("Same-net wires are not blockers", () -> {

			RoutingGrid ownGrid = new RoutingGrid(config);

			require(ownGrid.reservePath(requestedBit, List.of(new GridPoint(3, 1, 0))), "Cannot reserve same-net wire");

			ConflictPath path = findConflictPath(staticGrid, ownGrid, requestedBit, source, target, options);

			require(path.found() && path.blockedNodeCount() == 0, "Same-net wire treated as foreign");
		});

		// TEST 07

		runTest("Foreign pins remain protected", () -> {

			RoutingGrid pinGrid = new RoutingGrid(config);

			GridPoint testSource = new GridPoint(4, 5, 0);

			GridPoint testTarget = new GridPoint(8, 5, 0);

			GridPoint foreignLocation = new GridPoint(6, 5, 0);

			RoutingPin foreignPin = RoutingPin.createGatePin("foreign_gate", "A", 0, "input", blockingBit, 6, 5, 0);

			pinGrid.registerPin(foreignPin);

			ConflictPath path = findConflictPath(pinGrid, pinGrid, requestedBit, testSource, testTarget, options);

			require(path.found(), "Free detour missing");

			require(!path.path().contains(foreignLocation), "Foreign pin crossed");

			require(path.blockedNodeCount() == 0, "Unexpected occupancy conflict");
		});

		// TEST 08

		runTest("NONE severity", () -> require(calculateSeverity(0, 0) == Severity.NONE, "Incorrect NONE severity"));

		// TEST 09

		runTest("LOW severity", () -> require(calculateSeverity(1, 1) == Severity.LOW, "Incorrect LOW severity"));

		// TEST 10

		runTest("MEDIUM severity",
				() -> require(calculateSeverity(2, 4) == Severity.MEDIUM, "Incorrect MEDIUM severity"));

		// TEST 11

		runTest("HIGH severity", () -> require(calculateSeverity(3, 8) == Severity.HIGH, "Incorrect HIGH severity"));

		// TEST 12

		runTest("CRITICAL severity",
				() -> require(calculateSeverity(5, 15) == Severity.CRITICAL, "Incorrect CRITICAL severity"));

		// TEST 13

		runTest("Conflict search is read-only", () -> {

			Map<GridPoint, BitRef> before = new LinkedHashMap<>(occupiedGrid.getWireOwners());

			findConflictPath(staticGrid, occupiedGrid, requestedBit, source, target, options);

			require(before.equals(occupiedGrid.getWireOwners()), "Routing ownership changed");
		});
	}

	// =========================================
	// LOAD HARDWARE
	// =========================================

	private static YosysDesign loadDesign(String module) throws IOException {

		return new YosysNetlistImporter().importNetlist(EDA_DIRECTORY.resolve(module + ".json"));
	}

	// =========================================
	// HARDWARE ROUTING
	// =========================================

	private static DesignRoutingResult routeBaseline(YosysDesign design) {

		return new MultiLayerRouter().route(design);
	}

	private static DesignRoutingResult routeFourLayers(YosysDesign design, DesignRoutingResult baseline) {

		RoutingConfig config = baseline.getNetlist().getConfig().withLayerCount(4).withSearchLimits(250000, 4);

		PhysicalNetlist netlist = PhysicalNetlistBuilder.build(design, config);

		RouterOptions options = new RouterOptions(250000, 4, 1, 8, 3, 2, 5);

		return new MultiLayerRouter(options).route(netlist);
	}

	// =========================================
	// INDEPENDENT DIAGNOSTIC PATH AUDIT
	// =========================================

	private static boolean auditConflictPaths(DesignRoutingResult routing, ConflictReport report) {

		RoutingGrid staticGrid = RoutingGrid.fromPhysicalNetlist(routing.getNetlist());

		RoutingGrid occupiedGrid = routing.getGrid();

		RoutingConfig config = occupiedGrid.getConfig();

		for (SinkConflict conflict : report.getConflicts()) {

			ConflictPath diagnostic = conflict.diagnosticPath();

			if (!diagnostic.found()) {
				continue;
			}

			List<GridPoint> path = diagnostic.path();

			if (path.isEmpty()) {
				return false;
			}

			if (!path.get(0).equals(conflict.driverLocation())) {

				return false;
			}

			if (!path.get(path.size() - 1).equals(conflict.sinkLocation())) {

				return false;
			}

			if (new HashSet<>(path).size() != path.size()) {

				return false;
			}

			Map<BitRef, Integer> observed = new LinkedHashMap<>();

			for (int i = 0; i < path.size(); i++) {

				GridPoint point = path.get(i);

				if (!staticGrid.canTraverse(point, conflict.netBit())) {

					return false;
				}

				if (i > 0) {

					GridPoint previous = path.get(i - 1);

					if (!config.canMove(previous.x(), previous.y(), previous.layer(), point.x(), point.y(),
							point.layer())) {

						return false;
					}
				}

				Optional<BitRef> owner = occupiedGrid.getWireOwner(point);

				if (owner.isPresent()

						&& !owner.get().equals(conflict.netBit())) {

					observed.merge(owner.get(), 1, Integer::sum);
				}
			}

			if (!observed.equals(diagnostic.blockingNets())) {

				return false;
			}

			int total = observed.values().stream().mapToInt(Integer::intValue).sum();

			if (total != diagnostic.blockedNodeCount()) {

				return false;
			}
		}

		return true;
	}

	// =========================================
	// RANKING AUDIT
	// =========================================

	private static boolean auditRanking(ConflictReport report) {

		long previousScore = Long.MAX_VALUE;

		Set<BitRef> seen = new HashSet<>();

		for (BlockingNetMetrics metrics : report.getBlockingNets()) {

			if (metrics.getConflictScore() > previousScore) {

				return false;
			}

			if (!seen.add(metrics.bit())) {

				return false;
			}

			if (metrics.affectedSinkCount() != report.getConflictsBlockedBy(metrics.bit()).size()) {

				return false;
			}

			previousScore = metrics.getConflictScore();
		}

		return true;
	}

	// =========================================
	// CONFLICT ACCOUNTING AUDIT
	// =========================================

	private static boolean auditAccounting(ConflictReport report) {

		int classified = report.getConflictDistribution().values().stream().mapToInt(Integer::intValue).sum();

		int severityTotal = report.getSeverityDistribution().values().stream().mapToInt(Integer::intValue).sum();

		long blockerHits = report.getBlockingNets().stream().mapToLong(BlockingNetMetrics::totalBlockedNodeHits).sum();

		return classified == report.getFailedSinkCount()

				&& severityTotal == classified

				&& blockerHits == report.getTotalBlockedNodeHits();
	}

	// =========================================
	// HOTSPOT AUDIT
	// =========================================

	private static boolean auditHotspots(DesignRoutingResult routing, ConflictReport report) {

		RoutingGrid grid = routing.getGrid();

		int previousCount = Integer.MAX_VALUE;

		for (ConflictHotspot hotspot : report.getHotspots()) {

			if (hotspot.affectedSinkCount() > previousCount) {

				return false;
			}

			if (!grid.getWireOwner(hotspot.location()).filter(hotspot.blockingBit()::equals).isPresent()) {

				return false;
			}

			long count = report.getConflicts().stream()

					.filter(conflict -> !conflict.netBit().equals(hotspot.blockingBit()))

					.filter(conflict -> conflict.diagnosticPath().path().contains(hotspot.location()))

					.count();

			if (count != hotspot.affectedSinkCount()) {

				return false;
			}

			previousCount = hotspot.affectedSinkCount();
		}

		return true;
	}

	// =========================================
	// MAIN PROGRAM
	// =========================================

	public static void main(String[] args) throws IOException {

		passedTests = 0;

		failedTests = 0;

		long programStart = System.nanoTime();

		System.out.println("==========================================");

		System.out.println("SILICONROUTE V14 - ROUTING CONFLICT ANALYZER");

		System.out.println("DAY 15 - STEP 1");

		System.out.println("==========================================");

		System.out.println("\nPHASE 1: SYNTHETIC CONFLICT TESTS");

		runSyntheticTests();

		// =====================================
		// PHASE 2: ALU BASELINE
		// =====================================

		System.out.println("\nPHASE 2: ALU TWO-LAYER BASELINE");

		YosysDesign alu = loadDesign("alu_4bit");

		DesignRoutingResult baseline = routeBaseline(alu);

		Map<GridPoint, BitRef> baselineOwners = new LinkedHashMap<>(baseline.getGrid().getWireOwners());

		int baselineVias = baseline.getGrid().getViaCount();

		int baselinePaths = baseline.getGrid().getReservedPathCount();

		ConflictReport baselineReport = analyze(baseline);

		baselineReport.displaySummary();

		// =====================================
		// PHASE 3: FOUR-LAYER CONFIGURATION
		// =====================================

		System.out.println("\nPHASE 3: ALU FOUR-LAYER CONFIGURATION");

		DesignRoutingResult fourLayers = routeFourLayers(alu, baseline);

		Map<GridPoint, BitRef> fourLayerOwners = new LinkedHashMap<>(fourLayers.getGrid().getWireOwners());

		int fourLayerVias = fourLayers.getGrid().getViaCount();

		int fourLayerPaths = fourLayers.getGrid().getReservedPathCount();

		ConflictReport fourLayerReport = analyze(fourLayers);

		fourLayerReport.displaySummary();

		// =====================================
		// PHASE 4: INTEGRATION TESTS
		// =====================================

		System.out.println("\nPHASE 4: HARDWARE INTEGRATION TESTS");

		// TEST 14

		runTest("ALU 119 gates preserved", () -> require(baseline.getNetlist().getGateCount() == 119

				&& fourLayers.getNetlist().getGateCount() == 119,

				"Gate count changed"));

		// TEST 15

		runTest("ALU 130 nets preserved", () -> require(baseline.getTotalNetCount() == 130

				&& fourLayers.getTotalNetCount() == 130,

				"Net count changed"));

		// TEST 16

		runTest("ALU 375 pins preserved", () -> require(baseline.getNetlist().getPinCount() == 375

				&& fourLayers.getNetlist().getPinCount() == 375,

				"Pin count changed"));

		// TEST 17

		runTest("Two-layer configuration preserved",
				() -> require(baselineReport.getLayerCount() == 2, "Incorrect baseline layers"));

		// TEST 18

		runTest("Four-layer configuration verified",
				() -> require(fourLayerReport.getLayerCount() == 4, "Incorrect optimized layers"));

		// TEST 19

		runTest("Baseline failed sinks fully analyzed",
				() -> require(baselineReport.isAnalysisComplete(), "Incomplete baseline analysis"));

		// TEST 20

		runTest("Four-layer failed sinks fully analyzed",
				() -> require(fourLayerReport.isAnalysisComplete(), "Incomplete four-layer analysis"));

		// TEST 21

		runTest("Baseline conflict accounting",
				() -> require(auditAccounting(baselineReport), "Baseline accounting mismatch"));

		// TEST 22

		runTest("Four-layer conflict accounting",
				() -> require(auditAccounting(fourLayerReport), "Four-layer accounting mismatch"));

		// TEST 23

		runTest("Baseline diagnostic paths verified",
				() -> require(auditConflictPaths(baseline, baselineReport), "Invalid diagnostic path"));

		// TEST 24

		runTest("Four-layer diagnostic paths verified",
				() -> require(auditConflictPaths(fourLayers, fourLayerReport), "Invalid diagnostic path"));

		// TEST 25

		runTest("Baseline blocker ranking verified",
				() -> require(auditRanking(baselineReport), "Incorrect baseline ranking"));

		// TEST 26

		runTest("Four-layer blocker ranking verified",
				() -> require(auditRanking(fourLayerReport), "Incorrect four-layer ranking"));

		// TEST 27

		runTest("Baseline hotspots verified",
				() -> require(auditHotspots(baseline, baselineReport), "Incorrect baseline hotspot"));

		// TEST 28

		runTest("Four-layer hotspots verified",
				() -> require(auditHotspots(fourLayers, fourLayerReport), "Incorrect four-layer hotspot"));

		// TEST 29

		runTest("Baseline routing remains unchanged",
				() -> require(baselineOwners.equals(baseline.getGrid().getWireOwners())

						&& baselineVias == baseline.getGrid().getViaCount()

						&& baselinePaths == baseline.getGrid().getReservedPathCount(),

						"Baseline routing modified"));

		// TEST 30

		runTest("Four-layer routing remains unchanged",
				() -> require(fourLayerOwners.equals(fourLayers.getGrid().getWireOwners())

						&& fourLayerVias == fourLayers.getGrid().getViaCount()

						&& fourLayerPaths == fourLayers.getGrid().getReservedPathCount(),

						"Four-layer routing modified"));

		// TEST 31

		runTest("Both routing grids remain valid", () -> require(baseline.getGrid().isValid()

				&& fourLayers.getGrid().isValid(),

				"Routing grid corrupted"));

		// TEST 32

		runTest("No net blocks its own connection", () -> {

			for (ConflictReport report : List.of(baselineReport, fourLayerReport)) {

				for (SinkConflict conflict : report.getConflicts()) {

					require(!conflict.getBlockingNets().containsKey(conflict.netBit()),

							"Self-blocking net detected");
				}
			}
		});

		// TEST 33

		runTest("Previous baseline results reproduced", () -> {

			require(baseline.getRoutedNetCount() == 25, "Expected 25 fully routed baseline nets");

			require(baseline.getConnectedSinkCount() == 80, "Expected 80 connected baseline sinks");

			require(baseline.getFailedSinkCount() == 165, "Expected 165 failed baseline sinks");
		});

		// TEST 34

		runTest("Previous four-layer results reproduced", () -> {

			require(fourLayers.getRoutedNetCount() == 36, "Expected 36 fully routed nets");

			require(fourLayers.getConnectedSinkCount() == 98, "Expected 98 connected sinks");

			require(fourLayers.getFailedSinkCount() == 147, "Expected 147 failed sinks");
		});

		// TEST 35

		runTest("Occupancy conflict diagnosis reproduced", () -> {

			require(baselineReport.getOccupancyConflictCount() == 165, "Baseline diagnosis differs from V13");

			require(fourLayerReport.getOccupancyConflictCount() == 147, "Four-layer diagnosis differs from V13");
		});

		// TEST 36

		runTest("Blocking net candidates identified", () -> {

			require(baselineReport.getUniqueBlockingNetCount() > 0, "Baseline blockers missing");

			require(fourLayerReport.getUniqueBlockingNetCount() > 0, "Four-layer blockers missing");
		});

		// =====================================
		// PHASE 5: REPORT EXPORT
		// =====================================

		System.out.println("\nPHASE 5: CONFLICT REPORT EXPORT");

		List<Path> exported = new ArrayList<>();

		exported.addAll(exportReports(baselineReport, "alu_baseline"));

		exported.addAll(exportReports(fourLayerReport, "alu_four_layers"));

		exported.add(writeReport("combined_conflict_summary.csv",
				createCombinedCSV(List.of(baselineReport, fourLayerReport))));

		// TEST 37

		runTest("Nine conflict reports exported", () -> {

			require(exported.size() == 9, "Incorrect export count");

			for (Path path : exported) {

				require(Files.isRegularFile(path), "Missing report: " + path);

				try {

					require(Files.size(path) > 0, "Empty report: " + path);

				} catch (IOException exception) {

					throw new AssertionError(exception);
				}
			}
		});

		// TEST 38

		runTest("Previous export folders preserved", () -> {

			for (String folder : List.of("routing_reports", "validation_reports", "routing_images",
					"benchmark_reports")) {

				require(Files.isDirectory(EDA_DIRECTORY.resolve(folder)), "Missing previous folder: " + folder);
			}
		});

		// =====================================
		// FINAL COMPARISON
		// =====================================

		System.out.println("\n============================================================");

		System.out.println("ALU CONFLICT ANALYSIS COMPARISON");

		System.out.println("============================================================");

		System.out.printf("%-32s %12s %12s%n", "Metric", "Baseline", "Four Layers");

		System.out.printf("%-32s %12d %12d%n", "Failed sinks", baselineReport.getFailedSinkCount(),
				fourLayerReport.getFailedSinkCount());

		System.out.printf("%-32s %12d %12d%n", "Occupancy conflicts", baselineReport.getOccupancyConflictCount(),
				fourLayerReport.getOccupancyConflictCount());

		System.out.printf("%-32s %12d %12d%n", "Unique blocking nets", baselineReport.getUniqueBlockingNetCount(),
				fourLayerReport.getUniqueBlockingNetCount());

		System.out.printf("%-32s %12d %12d%n", "Affected electrical nets", baselineReport.getAffectedNetCount(),
				fourLayerReport.getAffectedNetCount());

		System.out.printf("%-32s %12d %12d%n", "Critical conflicts", baselineReport.getCriticalConflictCount(),
				fourLayerReport.getCriticalConflictCount());

		System.out.printf("%-32s %12d %12d%n", "Blocked node hits", baselineReport.getTotalBlockedNodeHits(),
				fourLayerReport.getTotalBlockedNodeHits());

		System.out.printf(Locale.US, "%-32s %12.2f %12.2f%n", "Average blockers per conflict",
				baselineReport.getAverageBlockingNetsPerConflict(),
				fourLayerReport.getAverageBlockingNetsPerConflict());

		System.out.println("\nHIGHEST PRIORITY FOUR-LAYER BLOCKING NETS");

		System.out.printf("%-5s %-28s %8s %8s %10s%n", "Rank", "Net", "Sinks", "Nets", "Score");

		int rank = 1;

		for (BlockingNetMetrics metrics : fourLayerReport.getTopBlockingNets(10)) {

			System.out.printf("%-5d %-28s %8d %8d %10d%n", rank++, metrics.netName(), metrics.affectedSinkCount(),
					metrics.affectedNetCount(), metrics.getConflictScore());
		}

		// =====================================
		// FINAL TEST SUMMARY
		// =====================================

		System.out.println("\n==========================================");

		System.out.println("FINAL CONFLICT ANALYZER TEST REPORT");

		System.out.println("==========================================");

		System.out.println("Total tests: " + (passedTests + failedTests));

		System.out.println("Passed tests: " + passedTests);

		System.out.println("Failed tests: " + failedTests);

		System.out.printf(Locale.US, "Pass rate: %.2f%%%n", passedTests * 100.0 / (passedTests + failedTests));

		System.out.println("\nConflict reports exported: " + exported.size());

		for (Path path : exported) {

			System.out.println("EXPORTED: " + path.getFileName());
		}

		System.out.println("\nReport directory: " + REPORT_DIRECTORY);

		double elapsed = (System.nanoTime() - programStart) / 1_000_000_000.0;

		System.out.printf(Locale.US, "Total execution time: %.3f seconds%n", elapsed);

		if (failedTests == 0) {

			System.out.println("\nALL 38 CONFLICT ANALYZER TESTS PASSED!");

			System.out.println("BLOCKING NET IDENTIFICATION: VERIFIED");

			System.out.println("OCCUPANCY CONFLICT ANALYSIS: VERIFIED");

			System.out.println("CONFLICT SEVERITY RANKING: VERIFIED");

			System.out.println("CONFLICT HOTSPOT DETECTION: VERIFIED");

			System.out.println("9 CONFLICT REPORTS: EXPORTED");

			System.out.println("PREVIOUS ROUTING STATE: PRESERVED");

			System.out.println("ROUTING MODIFICATION: NOT PERFORMED");

			System.out.println("\nDAY 15 STEP 1 COMPLETE!");

			System.out.println("NEXT: CongestionHistory.java");

		} else {

			System.out.println("CONFLICT ANALYZER TEST FAILURES");

			throw new AssertionError("Conflict analyzer verification failed");
		}

		System.out.println("==========================================");
	}
}