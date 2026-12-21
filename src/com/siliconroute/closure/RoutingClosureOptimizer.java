package com.siliconroute.closure;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import com.siliconroute.closure.ClosureNegotiatedRouter.State;
import com.siliconroute.eda.YosysCell.BitRef;
import com.siliconroute.pinaccess.AccessAwareNetlistBuilder;
import com.siliconroute.pinaccess.AccessAwareNetlistBuilder.AccessNetlist;
import com.siliconroute.pinaccess.AccessAwareNetlistBuilder.Audit;
import com.siliconroute.pinaccess.AccessAwareRouter;
import com.siliconroute.pinaccess.PinAccessVisualizer;
import com.siliconroute.realrouting.RoutingNet;
import com.siliconroute.realrouting.RoutingPin;
import com.siliconroute.realrouting.RoutingPin.GridPoint;
import com.siliconroute.realrouting.RoutingPin.PinKey;

public final class RoutingClosureOptimizer {

	public static final String VERSION = "V17";

	private static final Path EDA_DIRECTORY = Path.of(System.getProperty("user.home"), "Documents", "SiliconRoute_EDA");

	private static final Path REPORT_DIRECTORY = EDA_DIRECTORY.resolve("closure_optimizer_reports");

	private static int passedTests;

	private RoutingClosureOptimizer() {
	}

	// ==========================================
	// OPTIMIZATION CONFIGURATION
	// ==========================================

	public record Options(int negotiationRounds, int recoveryRoundsPerPhase, int recoveryAttempts, int maximumGroupSize,
			int maximumSearchNodes) {

		public Options {

			if (negotiationRounds < 1 || recoveryRoundsPerPhase < 1 || recoveryAttempts < 1 || maximumGroupSize < 2
					|| maximumSearchNodes < 1) {

				throw new IllegalArgumentException("Invalid closure optimizer options");
			}
		}

		public static Options defaults() {

			return new Options(6, 3, 18, 10, 12000);
		}
	}

	public enum CrossoverOrder {

		MOST_COMPLETE_FIRST,

		SHORT_NET_FIRST,

		HIGH_FANOUT_FIRST
	}

	// ==========================================
	// IMMUTABLE RESULT MODELS
	// ==========================================

	public record NamedState(String name, State state) {
	}

	public record Stage(int index, String name, int connectedSinks, int disconnectedSinks, int completeNets,
			int openNets, long wireLength, long vias, int shortCircuits, int integrityErrors, int originalSinksLost,
			long searches, long expandedNodes, long searchLimits, int reusedBranches, boolean valid, boolean selected,
			int bestConnected, int bestCompleteNets, long bestWireLength, long bestVias, double elapsedMilliseconds) {
	}

	public record Result(AccessNetlist access, Options options, State initial, State best, String selectedStrategy,
			List<NamedState> portfolio, List<Stage> stages, double elapsedMilliseconds) {

		public Result {

			portfolio = List.copyOf(portfolio);

			stages = List.copyOf(stages);
		}

		public Map<BitRef, List<List<GridPoint>>> bestPaths() {

			return best.paths();
		}

		public int recoveredSinks() {

			return best.audit().connectedSinks() - initial.audit().connectedSinks();
		}

		public int lostOriginalSinks() {

			return lost(initial.audit(), best.audit());
		}

		public int newlyConnectedSinks() {

			return gained(initial.audit(), best.audit());
		}

		public double connectivityGain() {

			return percent(recoveredSinks(), initial.audit().totalSinks());
		}

		public boolean isComplete() {

			return best.audit().isValid() && best.audit().isComplete();
		}
	}

	private record Crossover(State state, long searches, long expandedNodes, long searchLimits, int reusedBranches) {
	}

	private static final class Portfolio {

		private final State initial;

		private State best;

		private String selectedStrategy;

		private final List<NamedState> states = new ArrayList<>();

		private final List<Stage> stages = new ArrayList<>();

		private Portfolio(State initial) {

			this.initial = initial;

			this.best = initial;

			this.selectedStrategy = "MULTI_NET_REFERENCE";

			states.add(new NamedState(selectedStrategy, initial));
		}

		private void evaluate(String name, State candidate, long searches, long expandedNodes, long searchLimits,
				int reusedBranches, double elapsed) {

			Audit audit = candidate.audit();

			boolean selected = better(candidate, best, initial.audit());

			if (audit.isValid()) {

				boolean duplicate = states.stream().anyMatch(value -> value.state().paths().equals(candidate.paths()));

				if (!duplicate) {

					states.add(new NamedState(name, candidate));
				}
			}

			if (selected) {

				best = candidate;

				selectedStrategy = name;
			}

			stages.add(new Stage(stages.size() + 1, name, audit.connectedSinks(), audit.disconnectedSinks(),
					audit.fullyRoutedNets(), audit.openNets(), audit.wireLength(), audit.vias(), audit.shortCircuits(),
					audit.errors().size(), lost(initial.audit(), audit), searches, expandedNodes, searchLimits,
					reusedBranches, audit.isValid(), selected, best.audit().connectedSinks(),
					best.audit().fullyRoutedNets(), best.audit().wireLength(), best.audit().vias(), elapsed));

			System.out.printf(Locale.US, "%-36s | Sinks=%d/%d | Nets=%d | " + "Valid=%s | Selected=%s%n", name,
					audit.connectedSinks(), audit.totalSinks(), audit.fullyRoutedNets(), audit.isValid(), selected);
		}
	}

	// ==========================================
	// GENERAL UTILITIES
	// ==========================================

	private static State state(AccessNetlist access, Map<BitRef, List<List<GridPoint>>> paths) {

		return new State(paths, AccessAwareNetlistBuilder.audit(access, paths));
	}

	private static double percent(long numerator, long denominator) {

		return denominator == 0 ? 0.0 : 100.0 * numerator / denominator;
	}

	private static double connectivity(Audit audit) {

		return percent(audit.connectedSinks(), audit.totalSinks());
	}

	private static int lost(Audit before, Audit after) {

		Set<PinKey> difference = new LinkedHashSet<>(before.connectedPins());

		difference.removeAll(after.connectedPins());

		return difference.size();
	}

	private static int gained(Audit before, Audit after) {

		Set<PinKey> difference = new LinkedHashSet<>(after.connectedPins());

		difference.removeAll(before.connectedPins());

		return difference.size();
	}

	private static int connectedForNet(RoutingNet net, Audit audit) {

		int connected = 0;

		for (RoutingPin sink : net.getSinks()) {

			if (audit.connectedPins().contains(sink.getKey())) {

				connected++;
			}
		}

		return connected;
	}

	private static int distance(GridPoint first, GridPoint second) {

		return Math.abs(first.x() - second.x()) + Math.abs(first.y() - second.y())
				+ Math.abs(first.layer() - second.layer());
	}

	private static int distanceToTree(GridPoint point, Set<GridPoint> tree) {

		int minimum = Integer.MAX_VALUE;

		for (GridPoint node : tree) {

			minimum = Math.min(minimum, distance(point, node));
		}

		return minimum;
	}

	private static int netSpan(RoutingNet net) {

		int minX = Integer.MAX_VALUE;

		int minY = Integer.MAX_VALUE;

		int maxX = Integer.MIN_VALUE;

		int maxY = Integer.MIN_VALUE;

		for (RoutingPin pin : net.getPins()) {

			GridPoint point = pin.getLocation();

			minX = Math.min(minX, point.x());

			minY = Math.min(minY, point.y());

			maxX = Math.max(maxX, point.x());

			maxY = Math.max(maxY, point.y());
		}

		if (net.getPins().isEmpty()) {

			return 0;
		}

		return maxX - minX + maxY - minY;
	}

	private static long resourceSize(State state, BitRef bit) {

		Set<GridPoint> used = new LinkedHashSet<>();

		for (List<GridPoint> path : state.paths().getOrDefault(bit, List.of())) {

			used.addAll(path);
		}

		return used.size();
	}

	// ==========================================
	// BEST LEGAL STATE SELECTION
	// ==========================================

	private static boolean better(State candidate, State current, Audit original) {

		Audit first = candidate.audit();

		Audit second = current.audit();

		if (!first.isValid()) {

			return false;
		}

		if (first.connectedSinks() != second.connectedSinks()) {

			return first.connectedSinks() > second.connectedSinks();
		}

		if (first.fullyRoutedNets() != second.fullyRoutedNets()) {

			return first.fullyRoutedNets() > second.fullyRoutedNets();
		}

		int firstLost = lost(original, first);

		int secondLost = lost(original, second);

		if (firstLost != secondLost) {

			return firstLost < secondLost;
		}

		if (first.wireLength() != second.wireLength()) {

			return first.wireLength() < second.wireLength();
		}

		return first.vias() < second.vias();
	}

	// ==========================================
	// ROUTING HINT COMBINATION
	// ==========================================

	public static Map<BitRef, Set<GridPoint>> mergeHints(Map<BitRef, Set<GridPoint>> first,
			Map<BitRef, Set<GridPoint>> second) {

		Map<BitRef, Set<GridPoint>> combined = new LinkedHashMap<>();

		for (var entry : first.entrySet()) {

			combined.put(entry.getKey(), new LinkedHashSet<>(entry.getValue()));
		}

		for (var entry : second.entrySet()) {

			combined.computeIfAbsent(entry.getKey(), key -> new LinkedHashSet<>()).addAll(entry.getValue());
		}

		Map<BitRef, Set<GridPoint>> immutable = new LinkedHashMap<>();

		for (var entry : combined.entrySet()) {

			immutable.put(entry.getKey(), Collections.unmodifiableSet(new LinkedHashSet<>(entry.getValue())));
		}

		return Collections.unmodifiableMap(immutable);
	}

	// ==========================================
	// PORTFOLIO NET ORDERING
	// ==========================================

	private static int completeAppearances(RoutingNet net, List<NamedState> portfolio) {

		int count = 0;

		for (NamedState source : portfolio) {

			if (connectedForNet(net, source.state().audit()) == net.getSinks().size()) {

				count++;
			}
		}

		return count;
	}

	private static List<RoutingNet> orderNets(AccessNetlist access, List<NamedState> portfolio, CrossoverOrder order) {

		List<RoutingNet> nets = new ArrayList<>(access.getNetlist().getRoutableNets());

		Comparator<RoutingNet> comparator;

		switch (order) {

		case MOST_COMPLETE_FIRST:

			comparator = Comparator.<RoutingNet>comparingInt(net -> completeAppearances(net, portfolio)).reversed()
					.thenComparingInt(RoutingClosureOptimizer::netSpan);

			break;

		case HIGH_FANOUT_FIRST:

			comparator = Comparator.comparingInt(RoutingNet::getFanOut).reversed()
					.thenComparingInt(RoutingClosureOptimizer::netSpan);

			break;

		case SHORT_NET_FIRST:

			comparator = Comparator.comparingInt(RoutingClosureOptimizer::netSpan);

			break;

		default:

			throw new IllegalStateException("Unknown crossover order");
		}

		nets.sort(comparator.thenComparing(net -> net.getBit().toString()));

		return nets;
	}

	// ==========================================
	// STRICT BRANCH VALIDATION
	// ==========================================

	private static boolean canCommit(AccessNetlist access, BitRef bit, List<GridPoint> path, Set<GridPoint> tree,
			Map<GridPoint, BitRef> owners) {

		if (path.isEmpty()) {

			return false;
		}

		boolean attached = false;

		for (int index = 0; index < path.size(); index++) {

			GridPoint point = path.get(index);

			if (!access.canTraverse(point, bit, owners)) {

				return false;
			}

			BitRef owner = owners.get(point);

			if (owner != null && !owner.equals(bit)) {

				return false;
			}

			if (tree.contains(point)) {

				attached = true;
			}

			if (index > 0 && !access.isLegalStep(path.get(index - 1), point)) {

				return false;
			}
		}

		return attached;
	}

	private static boolean commit(AccessNetlist access, BitRef bit, List<GridPoint> path, Set<GridPoint> tree,
			Map<GridPoint, BitRef> owners, List<List<GridPoint>> committed) {

		if (!canCommit(access, bit, path, tree, owners)) {

			return false;
		}

		if (path.size() > 1 && !committed.contains(path)) {

			committed.add(new ArrayList<>(path));

			for (GridPoint point : path) {

				owners.put(point, bit);

				tree.add(point);
			}
		}

		return true;
	}

	private static boolean addsSink(List<GridPoint> path, Set<GridPoint> tree, RoutingNet net) {

		for (RoutingPin sink : net.getSinks()) {

			GridPoint location = sink.getLocation();

			if (!tree.contains(location) && path.contains(location)) {

				return true;
			}
		}

		return false;
	}

	private static boolean allSinksReached(RoutingNet net, Set<GridPoint> tree) {

		for (RoutingPin sink : net.getSinks()) {

			if (!tree.contains(sink.getLocation())) {

				return false;
			}
		}

		return true;
	}

	// ==========================================
	// LEGAL ROUTE PORTFOLIO CROSSOVER
	// ==========================================

	private static Crossover crossover(AccessNetlist access, List<NamedState> sources,
			Map<BitRef, Set<GridPoint>> hints, CrossoverOrder order, Options options) {

		Map<BitRef, List<List<GridPoint>>> candidate = new LinkedHashMap<>();

		Map<GridPoint, BitRef> owners = new LinkedHashMap<>();

		List<RoutingNet> nets = orderNets(access, sources, order);

		long searches = 0;

		long expanded = 0;

		long limits = 0;

		int reusedBranches = 0;

		AccessAwareRouter.Options searchOptions = new AccessAwareRouter.Options(options.maximumSearchNodes(), 10, 30, 2,
				2);

		for (RoutingNet net : nets) {

			BitRef bit = net.getBit();

			RoutingPin driver = net.getPrimaryDriver().orElseThrow();

			Set<GridPoint> tree = new LinkedHashSet<>();

			tree.add(driver.getLocation());

			List<List<GridPoint>> committed = new ArrayList<>();

			Set<GridPoint> localHints = new LinkedHashSet<>(hints.getOrDefault(bit, Set.of()));

			/*
			 * Rank available route states separately for each electrical net.
			 */

			List<NamedState> ranked = new ArrayList<>(sources);

			ranked.sort(Comparator.<NamedState>comparingInt(value -> connectedForNet(net, value.state().audit()))
					.reversed().thenComparingLong(value -> resourceSize(value.state(), bit))
					.thenComparing(NamedState::name));

			/*
			 * Reuse only branches which connect additional sinks and remain strictly legal.
			 */

			for (NamedState source : ranked) {

				List<List<GridPoint>> paths = source.state().paths().getOrDefault(bit, List.of());

				for (List<GridPoint> path : paths) {

					localHints.addAll(path);
				}

				List<List<GridPoint>> pending = new ArrayList<>(paths);

				boolean changed;

				do {

					changed = false;

					for (int index = 0; index < pending.size();) {

						List<GridPoint> path = pending.get(index);

						boolean useful = addsSink(path, tree, net);

						if (useful && commit(access, bit, path, tree, owners, committed)) {

							pending.remove(index);

							reusedBranches++;

							changed = true;

						} else {

							index++;
						}
					}

				} while (changed && !pending.isEmpty() && !allSinksReached(net, tree));

				if (allSinksReached(net, tree)) {

					break;
				}
			}

			/*
			 * Perform actual strict routing for every remaining disconnected sink.
			 */

			List<RoutingPin> remaining = new ArrayList<>(net.getSinks());

			while (!remaining.isEmpty()) {

				remaining.sort(Comparator.<RoutingPin>comparingInt(pin -> distanceToTree(pin.getLocation(), tree))
						.thenComparing(pin -> pin.getKey().toString()));

				RoutingPin sink = remaining.remove(0);

				if (tree.contains(sink.getLocation())) {

					continue;
				}

				var search = AccessAwareRouter.searchPath(access, bit, sink.getLocation(), tree, owners, localHints,
						searchOptions);

				searches++;

				expanded += search.expandedNodes();

				if (!search.found()) {

					if (search.status().toString().contains("LIMIT")) {

						limits++;
					}

					continue;
				}

				commit(access, bit, search.path(), tree, owners, committed);
			}

			if (!committed.isEmpty()) {

				candidate.put(bit, committed);
			}
		}

		return new Crossover(state(access, candidate), searches, expanded, limits, reusedBranches);
	}

	private static void evaluateCrossover(AccessNetlist access, Portfolio portfolio, Map<BitRef, Set<GridPoint>> hints,
			CrossoverOrder order, Options options, String prefix) {

		long started = System.nanoTime();

		Crossover candidate = crossover(access, List.copyOf(portfolio.states), hints, order, options);

		portfolio.evaluate(prefix + "_" + order.name(), candidate.state(), candidate.searches(),
				candidate.expandedNodes(), candidate.searchLimits(), candidate.reusedBranches(),
				(System.nanoTime() - started) / 1_000_000.0);
	}

	// ==========================================
	// COMPLETE HYBRID CLOSURE OPTIMIZER
	// ==========================================

	public static Result optimize(AccessNetlist access, Map<BitRef, List<List<GridPoint>>> seedPaths,
			List<NamedState> referenceStates, Map<BitRef, Set<GridPoint>> initialHints, Options options) {

		long started = System.nanoTime();

		State initial = state(access, seedPaths);

		if (!initial.audit().isValid()) {

			throw new IllegalArgumentException("Closure optimization requires valid seed");
		}

		Portfolio portfolio = new Portfolio(initial);

		Map<BitRef, Set<GridPoint>> hints = initialHints;

		System.out.println();
		System.out.println("STAGE A: HISTORICAL ROUTE PORTFOLIO");

		portfolio.evaluate("MULTI_NET_REFERENCE", initial, 0, 0, 0, 0, 0.0);

		for (NamedState reference : referenceStates) {

			State verified = state(access, reference.state().paths());

			portfolio.evaluate(reference.name(), verified, 0, 0, 0, 0, 0.0);
		}

		System.out.println();
		System.out.println("STAGE B: INITIAL PORTFOLIO CROSSOVER");

		if (!portfolio.best.audit().isComplete()) {

			evaluateCrossover(access, portfolio, hints, CrossoverOrder.MOST_COMPLETE_FIRST, options,
					"INITIAL_CROSSOVER");
		}

		System.out.println();
		System.out.println("STAGE C: RE-NEGOTIATED CONGESTION ROUTING");

		if (!portfolio.best.audit().isComplete()) {

			long phaseStarted = System.nanoTime();

			ClosureNegotiatedRouter.Options negotiationOptions = new ClosureNegotiatedRouter.Options(
					options.negotiationRounds(), options.maximumSearchNodes(), 3, true);

			ClosureNegotiatedRouter.Result negotiation = ClosureNegotiatedRouter.optimize(access,
					portfolio.best.paths(), negotiationOptions);

			long softSearches = negotiation.rounds().stream()
					.mapToLong(ClosureNegotiatedRouter.RoundResult::softSearches).sum();

			long legalSearches = negotiation.candidates().stream()
					.mapToLong(ClosureNegotiatedRouter.Candidate::searches).sum();

			long expanded = negotiation.rounds().stream().mapToLong(ClosureNegotiatedRouter.RoundResult::expandedNodes)
					.sum();

			long limits = negotiation.rounds().stream().mapToLong(ClosureNegotiatedRouter.RoundResult::searchLimits)
					.sum();

			portfolio.evaluate("RENEGOTIATED_CLOSURE", negotiation.best(), softSearches + legalSearches, expanded,
					limits, 0, (System.nanoTime() - phaseStarted) / 1_000_000.0);

			/*
			 * New provisional routes are used exclusively as routing guidance.
			 */

			hints = mergeHints(hints, MultiNetRecoveryEngine.createHints(negotiation.bestSoft().paths()));
		}

		System.out.println();
		System.out.println("STAGE D: EXPANDED MULTI-NET RECOVERY");

		if (!portfolio.best.audit().isComplete()) {

			long phaseStarted = System.nanoTime();

			MultiNetRecoveryEngine.Options recoveryOptions = new MultiNetRecoveryEngine.Options(
					options.recoveryRoundsPerPhase(), options.recoveryRoundsPerPhase(), options.recoveryAttempts(),
					options.maximumGroupSize(), options.maximumSearchNodes(), 3);

			MultiNetRecoveryEngine.Result recovery = MultiNetRecoveryEngine.optimize(access, portfolio.best.paths(),
					hints, recoveryOptions);

			long protectedSearches = recovery.protectedPhase().transactions().stream()
					.mapToLong(MultiNetRecoveryEngine.Transaction::searches).sum();

			long protectedExpanded = recovery.protectedPhase().transactions().stream()
					.mapToLong(MultiNetRecoveryEngine.Transaction::expandedNodes).sum();

			long protectedLimits = recovery.protectedPhase().transactions().stream()
					.mapToLong(MultiNetRecoveryEngine.Transaction::searchLimits).sum();

			int protectedReused = recovery.protectedPhase().transactions().stream()
					.mapToInt(MultiNetRecoveryEngine.Transaction::replayedPaths).sum();

			double protectedElapsed = recovery.protectedPhase().rounds().stream()
					.mapToDouble(MultiNetRecoveryEngine.RoundResult::elapsedMilliseconds).sum();

			portfolio.evaluate("EXPANDED_PROTECTED_RECOVERY", recovery.protectedPhase().best(), protectedSearches,
					protectedExpanded, protectedLimits, protectedReused, protectedElapsed);

			long aggregateSearches = recovery.aggregatePhase().transactions().stream()
					.mapToLong(MultiNetRecoveryEngine.Transaction::searches).sum();

			long aggregateExpanded = recovery.aggregatePhase().transactions().stream()
					.mapToLong(MultiNetRecoveryEngine.Transaction::expandedNodes).sum();

			long aggregateLimits = recovery.aggregatePhase().transactions().stream()
					.mapToLong(MultiNetRecoveryEngine.Transaction::searchLimits).sum();

			int aggregateReused = recovery.aggregatePhase().transactions().stream()
					.mapToInt(MultiNetRecoveryEngine.Transaction::replayedPaths).sum();

			double aggregateElapsed = recovery.aggregatePhase().rounds().stream()
					.mapToDouble(MultiNetRecoveryEngine.RoundResult::elapsedMilliseconds).sum();

			portfolio.evaluate("EXPANDED_AGGREGATE_RECOVERY", recovery.best(), aggregateSearches, aggregateExpanded,
					aggregateLimits, aggregateReused, aggregateElapsed);

			System.out.printf(Locale.US, "Combined recovery execution: %.4f ms%n",
					(System.nanoTime() - phaseStarted) / 1_000_000.0);
		}

		System.out.println();
		System.out.println("STAGE E: FINAL ROUTE PORTFOLIO CROSSOVER");

		for (CrossoverOrder order : CrossoverOrder.values()) {

			if (portfolio.best.audit().isComplete()) {

				break;
			}

			evaluateCrossover(access, portfolio, hints, order, options, "FINAL_CROSSOVER");
		}

		System.out.println();
		System.out.println("STAGE F: ADD-ONLY FINAL CLEANUP");

		if (!portfolio.best.audit().isComplete()) {

			long phaseStarted = System.nanoTime();

			AccessAwareRouter.Options cleanupOptions = new AccessAwareRouter.Options(options.maximumSearchNodes(), 10,
					30, 2, 2);

			var cleanup = new AccessAwareRouter().routeFrom(access, portfolio.best.paths(),
					AccessAwareRouter.Strategy.SHORTEST_FIRST, cleanupOptions);

			State cleanupState = state(access, cleanup.paths());

			portfolio.evaluate("FINAL_ADD_ONLY_CLEANUP", cleanupState, cleanup.attempts().size(),
					cleanup.expandedNodes(), 0, 0, (System.nanoTime() - phaseStarted) / 1_000_000.0);
		}

		return new Result(access, options, initial, portfolio.best, portfolio.selectedStrategy, portfolio.states,
				portfolio.stages, (System.nanoTime() - started) / 1_000_000.0);
	}

	// ==========================================
	// REPORT GENERATION
	// ==========================================

	public static String createSummary(Result result) {

		Audit before = result.initial().audit();

		Audit after = result.best().audit();

		StringBuilder output = new StringBuilder();

		output.append("==========================================\n");

		output.append("SILICONROUTE V17 - ROUTING CLOSURE OPTIMIZER\n");

		output.append("==========================================\n\n");

		output.append("Module: ").append(result.access().getNetlist().getModuleName()).append('\n');

		output.append("Geometry: ").append(result.access().getPolicy()).append('\n');

		output.append("Electrical nets: ").append(result.access().getNetlist().getNetCount()).append('\n');

		output.append("Total sinks: ").append(before.totalSinks()).append('\n');

		output.append("Selected strategy: ").append(result.selectedStrategy()).append("\n\n");

		output.append("OPTIMIZATION STAGE COMPARISON\n");

		output.append("------------------------------------------\n");

		output.append(String.format(Locale.US, "%-38s %8s %8s %10s%n", "Strategy", "Sinks", "Nets", "Percent"));

		for (Stage stage : result.stages()) {

			output.append(String.format(Locale.US, "%-38s %8d %8d %9.4f%%%n", stage.name(), stage.connectedSinks(),
					stage.completeNets(), percent(stage.connectedSinks(), before.totalSinks())));
		}

		output.append("\nCONNECTIVITY PROGRESSION\n");

		output.append("------------------------------------------\n");

		output.append("Step 5 initial connected sinks: ").append(before.connectedSinks()).append('\n');

		output.append("Final connected sinks: ").append(after.connectedSinks()).append('\n');

		output.append("Net recovered sinks: ").append(result.recoveredSinks()).append('\n');

		output.append("Remaining failed sinks: ").append(after.disconnectedSinks()).append('\n');

		output.append(String.format(Locale.US, "Initial connectivity: %.4f%%%n", connectivity(before)));

		output.append(String.format(Locale.US, "Final connectivity: %.4f%%%n", connectivity(after)));

		output.append(
				String.format(Locale.US, "Connectivity gain: %.4f percentage points%n", result.connectivityGain()));

		output.append("Newly connected sink identities: ").append(result.newlyConnectedSinks()).append('\n');

		output.append("Lost starting sink identities: ").append(result.lostOriginalSinks()).append("\n\n");

		output.append("PHYSICAL ROUTING QUALITY\n");

		output.append("------------------------------------------\n");

		output.append("Initial complete nets: ").append(before.fullyRoutedNets()).append('\n');

		output.append("Final complete nets: ").append(after.fullyRoutedNets()).append('\n');

		output.append("Remaining open nets: ").append(after.openNets()).append('\n');

		output.append("Initial wire length: ").append(before.wireLength()).append('\n');

		output.append("Final wire length: ").append(after.wireLength()).append('\n');

		output.append("Initial vias: ").append(before.vias()).append('\n');

		output.append("Final vias: ").append(after.vias()).append('\n');

		output.append("Over-cell wire nodes: ").append(after.overCellWireNodes()).append("\n\n");

		output.append("PERFORMANCE STATISTICS\n");

		output.append("------------------------------------------\n");

		output.append("Evaluated stages: ").append(result.stages().size()).append('\n');

		output.append("Unique legal portfolio states: ").append(result.portfolio().size()).append('\n');

		output.append("Best-state updates: ").append(result.stages().stream().filter(Stage::selected).count())
				.append('\n');

		output.append("Reported routing searches: ").append(result.stages().stream().mapToLong(Stage::searches).sum())
				.append('\n');

		output.append("Reported expanded routing nodes: ")
				.append(result.stages().stream().mapToLong(Stage::expandedNodes).sum()).append('\n');

		output.append("Reused branch records: ").append(result.stages().stream().mapToLong(Stage::reusedBranches).sum())
				.append('\n');

		output.append(String.format(Locale.US, "Total elapsed time: %.4f seconds%n%n",
				result.elapsedMilliseconds() / 1000.0));

		output.append("FINAL VALIDATION\n");

		output.append("------------------------------------------\n");

		output.append("Short circuits: ").append(after.shortCircuits()).append('\n');

		output.append("Integrity errors: ").append(after.errors().size()).append('\n');

		output.append("Independent validation: ").append(after.isValid() ? "PASSED" : "FAILED").append('\n');

		output.append("Routing completion: ").append(result.isComplete() ? "COMPLETE" : "INCOMPLETE").append('\n');

		output.append("Final assessment: ").append(
				result.recoveredSinks() > 0 ? "CONNECTIVITY_IMPROVED" : "REFERENCE_PRESERVED_OR_QUALITY_IMPROVED")
				.append('\n');

		output.append("Aggregate connectivity regression: NOT ACCEPTED\n");

		output.append("Individual sink identities may change.\n");

		output.append("Provisional route hints are not committed automatically.\n");

		output.append("Original Step 3 and Step 4 routes: PRESERVED\n");

		output.append("Technology legality: NOT ESTABLISHED\n");

		output.append("Global optimum: NOT GUARANTEED\n");

		output.append("Manufacturing sign-off: NOT PERFORMED\n");

		return output.toString();
	}

	// ==========================================
	// CSV UTILITIES
	// ==========================================

	private static String csv(Object... values) {

		StringBuilder output = new StringBuilder();

		for (int index = 0; index < values.length; index++) {

			if (index > 0) {

				output.append(',');
			}

			output.append('"').append(String.valueOf(values[index]).replace("\"", "\"\"")).append('"');
		}

		output.append('\n');

		return output.toString();
	}

	private static String netName(AccessNetlist access, BitRef bit) {

		RoutingNet net = access.getNetlist().getNetIndex().get(bit);

		return net == null ? bit.toString() : net.getName();
	}

	private static String routes(Result result) {

		StringBuilder output = new StringBuilder("Bit,Net,Path_Index,Point_Index," + "X,Y,Layer,Overcell_Node\n");

		for (var entry : result.bestPaths().entrySet()) {

			BitRef bit = entry.getKey();

			List<List<GridPoint>> paths = entry.getValue();

			for (int pathIndex = 0; pathIndex < paths.size(); pathIndex++) {

				List<GridPoint> path = paths.get(pathIndex);

				for (int pointIndex = 0; pointIndex < path.size(); pointIndex++) {

					GridPoint point = path.get(pointIndex);

					output.append(csv(bit, netName(result.access(), bit), pathIndex, pointIndex, point.x(), point.y(),
							point.layer(), result.access().getRelaxedNodes().contains(point)));
				}
			}
		}

		return output.toString();
	}

	private static void write(List<Path> files, String filename, String contents) throws IOException {

		Path destination = REPORT_DIRECTORY.resolve(filename);

		Files.writeString(destination, contents);

		files.add(destination);
	}

	// ==========================================
	// EXPORT SEVEN OPTIMIZATION REPORTS
	// ==========================================

	public static List<Path> export(Result result) throws IOException {

		Files.createDirectories(REPORT_DIRECTORY);

		String prefix = result.access().getNetlist().getModuleName().equals("alu_4bit") ? "alu"
				: result.access().getNetlist().getModuleName();

		List<Path> files = new ArrayList<>();

		// REPORT 1: SUMMARY

		write(files, prefix + "_closure_optimizer_summary.txt", createSummary(result));

		// REPORT 2: STRATEGY BENCHMARK

		StringBuilder benchmark = new StringBuilder("Stage,Strategy,Connected_Sinks," + "Disconnected_Sinks,"
				+ "Complete_Nets,Open_Nets," + "Wire_Length,Vias,Shorts," + "Integrity_Errors," + "Original_Sinks_Lost,"
				+ "Searches,Expanded_Nodes," + "Search_Limits,Reused_Branches," + "Valid,Selected,Elapsed_ms\n");

		for (Stage stage : result.stages()) {

			benchmark.append(csv(stage.index(), stage.name(), stage.connectedSinks(), stage.disconnectedSinks(),
					stage.completeNets(), stage.openNets(), stage.wireLength(), stage.vias(), stage.shortCircuits(),
					stage.integrityErrors(), stage.originalSinksLost(), stage.searches(), stage.expandedNodes(),
					stage.searchLimits(), stage.reusedBranches(), stage.valid(), stage.selected(),
					stage.elapsedMilliseconds()));
		}

		write(files, prefix + "_closure_optimizer_benchmark.csv", benchmark.toString());

		// REPORT 3: BEST STATE CONVERGENCE

		StringBuilder convergence = new StringBuilder("Stage,Strategy,Candidate_Connected," + "Best_Connected,"
				+ "Best_Complete_Nets," + "Best_Connectivity," + "Best_Wire_Length," + "Best_Vias,Selected\n");

		for (Stage stage : result.stages()) {

			convergence.append(csv(stage.index(), stage.name(), stage.connectedSinks(), stage.bestConnected(),
					stage.bestCompleteNets(), percent(stage.bestConnected(), result.initial().audit().totalSinks()),
					stage.bestWireLength(), stage.bestVias(), stage.selected()));
		}

		write(files, prefix + "_closure_optimizer_convergence.csv", convergence.toString());

		// REPORT 4: FINAL LEGAL ROUTES

		write(files, prefix + "_closure_optimizer_final_routes.csv", routes(result));

		// REPORT 5: SINK COMPARISON

		StringBuilder sinks = new StringBuilder("Bit,Net,Pin_Key,Pin_Name," + "Before,After,Change\n");

		for (RoutingNet net : result.access().getNetlist().getRoutableNets()) {

			for (RoutingPin pin : net.getSinks()) {

				boolean before = result.initial().audit().connectedPins().contains(pin.getKey());

				boolean after = result.best().audit().connectedPins().contains(pin.getKey());

				String change;

				if (before && after) {

					change = "PRESERVED";

				} else if (after) {

					change = "RECOVERED";

				} else if (before) {

					change = "LOST";

				} else {

					change = "STILL_OPEN";
				}

				sinks.append(
						csv(net.getBit(), net.getName(), pin.getKey(), pin.getDisplayName(), before, after, change));
			}
		}

		write(files, prefix + "_closure_optimizer_sink_comparison.csv", sinks.toString());

		// REPORT 6: NET COMPARISON

		StringBuilder nets = new StringBuilder(
				"Bit,Net,Total_Sinks," + "Before_Connected," + "After_Connected,Gain,Complete\n");

		for (RoutingNet net : result.access().getNetlist().getRoutableNets()) {

			int before = connectedForNet(net, result.initial().audit());

			int after = connectedForNet(net, result.best().audit());

			nets.append(csv(net.getBit(), net.getName(), net.getSinks().size(), before, after, after - before,
					after == net.getSinks().size()));
		}

		write(files, prefix + "_closure_optimizer_net_comparison.csv", nets.toString());

		// REPORT 7: LAYER UTILIZATION

		StringBuilder layers = new StringBuilder(
				"Layer,Capacity,Before_Occupied," + "After_Occupied," + "Before_Utilization," + "After_Utilization\n");

		for (int layer = 0; layer < result.access().getConfig().getLayerCount(); layer++) {

			final int currentLayer = layer;

			long capacity = result.access().nodeCount(layer);

			long before = result.initial().audit().owners().keySet().stream()
					.filter(point -> point.layer() == currentLayer).count();

			long after = result.best().audit().owners().keySet().stream().filter(point -> point.layer() == currentLayer)
					.count();

			layers.append(csv(layer, capacity, before, after, percent(before, capacity), percent(after, capacity)));
		}

		write(files, prefix + "_closure_optimizer_layer_usage.csv", layers.toString());

		return List.copyOf(files);
	}

	// ==========================================
	// INTEGRATION TEST UTILITIES
	// ==========================================

	private static void test(String name, boolean passed) {

		if (!passed) {

			throw new AssertionError("FAILED: " + name);
		}

		passedTests++;

		System.out.printf(Locale.US, "TEST %02d PASSED | %s%n", passedTests, name);
	}

	private static boolean monotonic(Result result) {

		int previous = result.initial().audit().connectedSinks();

		for (Stage stage : result.stages()) {

			if (stage.bestConnected() < previous) {

				return false;
			}

			previous = stage.bestConnected();
		}

		return previous == result.best().audit().connectedSinks();
	}

	// ==========================================
	// MAIN METHOD
	// ==========================================

	public static void main(String[] args) throws Exception {

		Locale.setDefault(Locale.US);

		passedTests = 0;

		System.out.println("==========================================");

		System.out.println("SILICONROUTE V17 - ROUTING CLOSURE OPTIMIZER");

		System.out.println("DAY 18 - STEP 5");

		System.out.println("==========================================");

		PinAccessVisualizer.Data data = PinAccessVisualizer.loadData();

		AccessNetlist access = data.access();

		Path step3File = EDA_DIRECTORY.resolve("closure_negotiation_reports").resolve("alu_closure_final_routes.csv");

		Path step3SoftFile = EDA_DIRECTORY.resolve("closure_negotiation_reports")
				.resolve("alu_closure_best_soft_routes.csv");

		Path step4File = EDA_DIRECTORY.resolve("multi_net_recovery_reports").resolve("alu_multi_net_final_routes.csv");

		Path protectedFile = EDA_DIRECTORY.resolve("multi_net_recovery_reports")
				.resolve("alu_multi_net_protected_routes.csv");

		byte[] step3Original = Files.readAllBytes(step3File);

		byte[] step4Original = Files.readAllBytes(step4File);

		State step3 = state(access, PinAccessVisualizer.loadRoutes(step3File, access));

		State step4 = state(access, PinAccessVisualizer.loadRoutes(step4File, access));

		State protectedState = state(access, PinAccessVisualizer.loadRoutes(protectedFile, access));

		Map<BitRef, Set<GridPoint>> hints = MultiNetRecoveryEngine
				.createHints(PinAccessVisualizer.loadRoutes(step3SoftFile, access));

		System.out.println();
		System.out.println("PHASE 1: HISTORICAL REFERENCE VERIFICATION");

		test("Actual ALU module", access.getNetlist().getModuleName().equals("alu_4bit"));

		test("119 physical gates", access.getNetlist().getGateCount() == 119);

		test("130 electrical nets", access.getNetlist().getNetCount() == 130);

		test("375 physical pins", access.getNetlist().getPinCount() == 375);

		test("245 sink endpoints", step4.audit().totalSinks() == 245);

		test("Four metal layers", access.getConfig().getLayerCount() == 4);

		test("Step 3 actual 75.5102 percent reproduced",
				step3.audit().isValid() && step3.audit().connectedSinks() == 185);

		test("Step 4 actual routes independently valid", step4.audit().isValid());

		test("Step 4 historical connectivity protected", step4.audit().connectedSinks() >= 185);

		test("Step 4 protected sink identities preserved", protectedState.audit().isValid()
				&& protectedState.audit().connectedPins().containsAll(step3.audit().connectedPins()));

		test("Negotiated routing hints loaded", !hints.isEmpty());

		System.out.printf(Locale.US, "%nACTUAL STEP 4 STARTING CONNECTIVITY: %.4f%%%n", connectivity(step4.audit()));

		System.out.println();
		System.out.println("PHASE 2: HYBRID CLOSURE OPTIMIZATION");

		List<NamedState> references = List.of(new NamedState("STEP3_NEGOTIATED_REFERENCE", step3),
				new NamedState("STEP4_PROTECTED_REFERENCE", protectedState));

		Result result = optimize(access, step4.paths(), references, hints, Options.defaults());

		System.out.println();
		System.out.println("PHASE 3: OPTIMIZER INTEGRATION TESTS");

		test("Actual Step 4 seed preserved", result.initial().paths().equals(step4.paths()));

		test("Final selected routing independently valid", result.best().audit().isValid());

		test("No aggregate connectivity regression",
				result.best().audit().connectedSinks() >= step4.audit().connectedSinks());

		test("Zero short circuits", result.best().audit().shortCircuits() == 0);

		test("Zero routing integrity errors", result.best().audit().errors().isEmpty());

		test("Sink accounting correct",
				result.best().audit().connectedSinks() + result.best().audit().disconnectedSinks() == 245);

		test("Electrical net accounting correct",
				result.best().audit().fullyRoutedNets() + result.best().audit().openNets() == 130);

		test("Sink identity gain accounting correct",
				result.newlyConnectedSinks() - result.lostOriginalSinks() == result.recoveredSinks());

		test("Invalid stages cannot become selected",
				result.stages().stream().filter(Stage::selected).allMatch(Stage::valid));

		test("Best state convergence monotonic", monotonic(result));

		test("Legal route portfolio contains valid states",
				result.portfolio().stream().allMatch(value -> value.state().audit().isValid()));

		Audit replay = AccessAwareNetlistBuilder.audit(access, result.bestPaths());

		test("Independent full route replay",
				replay.isValid() && replay.connectedPins().equals(result.best().audit().connectedPins())
						&& replay.wireLength() == result.best().audit().wireLength()
						&& replay.vias() == result.best().audit().vias());

		boolean immutable = false;

		try {

			result.bestPaths().clear();

		} catch (UnsupportedOperationException exception) {

			immutable = true;
		}

		test("Best route snapshot immutable", immutable);

		test("Original Step 3 and Step 4 files unchanged", Arrays.equals(step3Original, Files.readAllBytes(step3File))
				&& Arrays.equals(step4Original, Files.readAllBytes(step4File)));

		System.out.println();
		System.out.println("PHASE 4: FINAL OPTIMIZER EXPORT TESTS");

		List<Path> files = export(result);

		test("Seven optimizer reports exported", files.size() == 7 && files.stream().allMatch(Files::isRegularFile));

		Map<BitRef, List<List<GridPoint>>> exported = PinAccessVisualizer
				.loadRoutes(REPORT_DIRECTORY.resolve("alu_closure_optimizer_final_routes.csv"), access);

		Audit exportedAudit = AccessAwareNetlistBuilder.audit(access, exported);

		test("Exported route independently valid", exportedAudit.isValid());

		test("Exported route statistics reproduced",
				exportedAudit.connectedPins().equals(result.best().audit().connectedPins())
						&& exportedAudit.wireLength() == result.best().audit().wireLength()
						&& exportedAudit.vias() == result.best().audit().vias());

		System.out.println();
		System.out.println(createSummary(result));

		System.out.println("==========================================");

		System.out.println("FINAL ROUTING CLOSURE OPTIMIZER TEST REPORT");

		System.out.println("==========================================");

		System.out.println("Passed tests: " + passedTests);

		System.out.println("Failed tests: 0");

		System.out.println("Reports exported: " + files.size());

		for (Path file : files) {

			System.out.println("EXPORTED: " + file.getFileName());
		}

		System.out.println("Report directory: " + REPORT_DIRECTORY);

		System.out.println();

		System.out.println("ALL " + passedTests + " CLOSURE OPTIMIZER TESTS PASSED!");

		System.out.printf(Locale.US, "FINAL LEGAL CONNECTIVITY: %.4f%%%n", connectivity(result.best().audit()));

		System.out.println("FINAL CONNECTED SINKS: " + result.best().audit().connectedSinks());

		System.out.println("REMAINING FAILED SINKS: " + result.best().audit().disconnectedSinks());

		System.out.println("SELECTED STRATEGY: " + result.selectedStrategy());

		System.out.println("SHORT CIRCUITS: " + result.best().audit().shortCircuits());

		System.out.println("HYBRID CLOSURE OPTIMIZATION: PERFORMED");

		System.out.println("BEST LEGAL STATE: PRESERVED");

		System.out.println("DAY 18 STEP 5 COMPLETE!");

		System.out.println("NEXT: RoutingClosureValidator.java");

		System.out.println("==========================================");
	}
}