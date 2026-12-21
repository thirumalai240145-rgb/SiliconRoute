package com.siliconroute.closure;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.PriorityQueue;
import java.util.Set;

import com.siliconroute.closure.NegotiatedDemandModel.Metrics;
import com.siliconroute.closure.NegotiatedDemandModel.NetDemand;
import com.siliconroute.closure.NegotiatedDemandModel.Snapshot;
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

public final class ClosureNegotiatedRouter {

	public static final String VERSION = "V17";

	private static final Path REPORT_DIRECTORY = Path.of(System.getProperty("user.home"), "Documents",
			"SiliconRoute_EDA", "closure_negotiation_reports");

	private static int passedTests;

	private ClosureNegotiatedRouter() {
	}

	// ==========================================
	// ROUTER CONFIGURATION
	// ==========================================

	public record Options(int maximumRounds, int maximumSearchNodes, int fullRerouteInterval,
			boolean evaluateAlternativeOrdering) {

		public Options {

			if (maximumRounds < 1 || maximumSearchNodes < 1 || fullRerouteInterval < 1) {

				throw new IllegalArgumentException("Invalid closure negotiation options");
			}
		}

		public static Options defaults() {

			return new Options(10, 12000, 3, true);
		}
	}

	public enum Ordering {

		CONFLICT_FIRST,

		HIGH_FANOUT_FIRST,

		LARGE_DEMAND_FIRST,

		LOW_CONFLICT_FIRST,

		SHORT_NET_FIRST
	}

	// ==========================================
	// IMMUTABLE RESULT MODELS
	// ==========================================

	public record State(Map<BitRef, List<List<GridPoint>>> paths, Audit audit) {

		public State {

			paths = immutablePaths(paths);

			Objects.requireNonNull(audit);
		}
	}

	public record SearchResult(List<GridPoint> path, long cost, int expandedNodes, boolean limitReached) {

		public SearchResult {

			path = List.copyOf(path);
		}

		public boolean found() {

			return !path.isEmpty();
		}
	}

	public record Candidate(int round, String ordering, int connectedSinks, int disconnectedSinks, int completeNets,
			int openNets, long wireLength, long vias, int shortCircuits, int integrityErrors, int originalSinksLost,
			long searches, long expandedNodes, long searchLimits, boolean valid, boolean selected) {
	}

	public record RoundResult(int round, String ordering, int presentCost, int netsRerouted, int netsRestored,
			int provisionalConnected, int overusedNodes, long excessDemand, int conflictingNets, int maximumDemand,
			int bestSoftConnected, long bestSoftExcess, int bestLegalConnected, int bestLegalCompleteNets,
			long totalHistory, long softSearches, long expandedNodes, long searchLimits, double elapsedMilliseconds) {
	}

	public record Result(AccessNetlist access, Options options, State seed, State best, Metrics initialDemand,
			Snapshot bestSoft, Metrics bestSoftMetrics, Map<GridPoint, Integer> finalHistory, List<RoundResult> rounds,
			List<Candidate> candidates, double elapsedMilliseconds) {

		public Result {

			finalHistory = Collections.unmodifiableMap(new LinkedHashMap<>(finalHistory));

			rounds = List.copyOf(rounds);
			candidates = List.copyOf(candidates);
		}

		public int recoveredSinks() {

			return best.audit().connectedSinks() - seed.audit().connectedSinks();
		}

		public double connectivityGain() {

			if (seed.audit().totalSinks() == 0) {

				return 0.0;
			}

			return 100.0 * recoveredSinks() / seed.audit().totalSinks();
		}

		public int lostOriginalSinks() {

			return lostSinks(seed.audit(), best.audit());
		}

		public int newlyConnectedSinks() {

			Set<PinKey> gained = new LinkedHashSet<>(best.audit().connectedPins());

			gained.removeAll(seed.audit().connectedPins());

			return gained.size();
		}

		public long excessDemandReduction() {

			return initialDemand.excessDemand() - bestSoftMetrics.excessDemand();
		}

		public boolean isComplete() {

			return best.audit().isValid() && best.audit().isComplete();
		}

		public Map<BitRef, List<List<GridPoint>>> bestPaths() {

			return best.paths();
		}
	}

	private record QueueEntry(GridPoint point, long cost, long sequence) {
	}

	private record Legalization(State state, long searches, long expandedNodes, long searchLimits) {
	}

	private static final class SearchCounters {

		long searches;

		long expandedNodes;

		long searchLimits;
	}

	// ==========================================
	// IMMUTABILITY AND UTILITIES
	// ==========================================

	public static Map<BitRef, List<List<GridPoint>>> immutablePaths(Map<BitRef, List<List<GridPoint>>> source) {

		Map<BitRef, List<List<GridPoint>>> result = new LinkedHashMap<>();

		for (var entry : source.entrySet()) {

			List<List<GridPoint>> paths = new ArrayList<>();

			for (List<GridPoint> path : entry.getValue()) {

				paths.add(List.copyOf(path));
			}

			result.put(entry.getKey(), List.copyOf(paths));
		}

		return Collections.unmodifiableMap(result);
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

	private static int lostSinks(Audit reference, Audit candidate) {

		Set<PinKey> lost = new LinkedHashSet<>(reference.connectedPins());

		lost.removeAll(candidate.connectedPins());

		return lost.size();
	}

	private static double percent(long numerator, long denominator) {

		if (denominator == 0) {

			return 0.0;
		}

		return 100.0 * numerator / denominator;
	}

	private static double connectivity(Audit audit) {

		return percent(audit.connectedSinks(), audit.totalSinks());
	}

	private static State createState(AccessNetlist access, Map<BitRef, List<List<GridPoint>>> paths) {

		return new State(paths, AccessAwareNetlistBuilder.audit(access, paths));
	}

	// ==========================================
	// SOFT NEGOTIATED SHORTEST-PATH SEARCH
	// ==========================================

	public static SearchResult searchSoft(NegotiatedDemandModel model, BitRef bit, GridPoint sink, Set<GridPoint> tree,
			int maximumSearchNodes) {

		Objects.requireNonNull(model);
		Objects.requireNonNull(bit);
		Objects.requireNonNull(sink);
		Objects.requireNonNull(tree);

		if (maximumSearchNodes < 1) {

			throw new IllegalArgumentException("Search limit must be positive");
		}

		if (tree.isEmpty()) {

			return new SearchResult(List.of(), 0, 0, false);
		}

		AccessNetlist access = model.getAccess();

		if (!access.canTraverse(sink, bit)) {

			return new SearchResult(List.of(), 0, 0, false);
		}

		if (tree.contains(sink)) {

			return new SearchResult(List.of(sink), 0, 0, false);
		}

		Comparator<QueueEntry> queueOrder = Comparator.comparingLong(QueueEntry::cost)
				.thenComparingLong(QueueEntry::sequence);

		PriorityQueue<QueueEntry> queue = new PriorityQueue<>(queueOrder);

		Map<GridPoint, Long> distances = new HashMap<>();

		Map<GridPoint, GridPoint> nextTowardsSink = new HashMap<>();

		long sequence = 0;

		distances.put(sink, 0L);

		queue.add(new QueueEntry(sink, 0L, sequence++));

		int expanded = 0;

		while (!queue.isEmpty()) {

			QueueEntry entry = queue.poll();

			GridPoint current = entry.point();

			long knownCost = distances.getOrDefault(current, Long.MAX_VALUE);

			if (entry.cost() != knownCost) {

				continue;
			}

			if (expanded >= maximumSearchNodes) {

				return new SearchResult(List.of(), 0, expanded, true);
			}

			expanded++;

			if (tree.contains(current)) {

				List<GridPoint> route = new ArrayList<>();

				GridPoint point = current;

				route.add(point);

				while (!point.equals(sink)) {

					point = nextTowardsSink.get(point);

					if (point == null) {

						throw new IllegalStateException("Broken negotiated search chain");
					}

					route.add(point);
				}

				return new SearchResult(route, entry.cost(), expanded, false);
			}

			List<GridPoint> neighbors = new ArrayList<>(access.getNeighbors(current, bit));

			neighbors.sort(Comparator.comparingInt(GridPoint::layer).thenComparingInt(GridPoint::y)
					.thenComparingInt(GridPoint::x));

			for (GridPoint neighbor : neighbors) {

				/*
				 * Search runs backwards from the sink. Movement cost is calculated in the
				 * forward routing direction.
				 */

				long movement = model.moveCost(neighbor, current, bit);

				long candidateCost = entry.cost() + movement;

				long previous = distances.getOrDefault(neighbor, Long.MAX_VALUE);

				if (candidateCost < previous) {

					distances.put(neighbor, candidateCost);

					nextTowardsSink.put(neighbor, current);

					queue.add(new QueueEntry(neighbor, candidateCost, sequence++));
				}
			}
		}

		return new SearchResult(List.of(), 0, expanded, false);
	}

	// ==========================================
	// NET RANKING
	// ==========================================

	private static Map<BitRef, NetDemand> demandIndex(NegotiatedDemandModel model) {

		Map<BitRef, NetDemand> result = new HashMap<>();

		for (NetDemand demand : model.netDemandRanking()) {

			result.put(demand.bit(), demand);
		}

		return result;
	}

	private static int conflictCount(Map<BitRef, NetDemand> demand, RoutingNet net) {

		NetDemand value = demand.get(net.getBit());

		return value == null ? 0 : value.conflictedNodes();
	}

	private static int ownedNodes(Map<BitRef, NetDemand> demand, RoutingNet net) {

		NetDemand value = demand.get(net.getBit());

		return value == null ? 0 : value.ownedNodes();
	}

	private static long foreignDemand(Map<BitRef, NetDemand> demand, RoutingNet net) {

		NetDemand value = demand.get(net.getBit());

		return value == null ? 0 : value.foreignDemand();
	}

	private static int netSpan(RoutingNet net) {

		if (net.getPins().isEmpty()) {

			return 0;
		}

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

		return maxX - minX + maxY - minY;
	}

	private static List<RoutingNet> orderNets(NegotiatedDemandModel model, Ordering ordering) {

		List<RoutingNet> nets = new ArrayList<>(model.getAccess().getNetlist().getRoutableNets());

		Map<BitRef, NetDemand> demand = demandIndex(model);

		Comparator<RoutingNet> comparator;

		switch (ordering) {

		case CONFLICT_FIRST:

			comparator = Comparator.<RoutingNet>comparingInt(net -> conflictCount(demand, net)).reversed()
					.thenComparing(Comparator.<RoutingNet>comparingLong(net -> foreignDemand(demand, net)).reversed());

			break;

		case HIGH_FANOUT_FIRST:

			comparator = Comparator.comparingInt(RoutingNet::getFanOut).reversed()
					.thenComparing(Comparator.<RoutingNet>comparingInt(net -> conflictCount(demand, net)).reversed());

			break;

		case LARGE_DEMAND_FIRST:

			comparator = Comparator.<RoutingNet>comparingInt(net -> ownedNodes(demand, net)).reversed();

			break;

		case LOW_CONFLICT_FIRST:

			comparator = Comparator.<RoutingNet>comparingInt(net -> conflictCount(demand, net))
					.thenComparingInt(ClosureNegotiatedRouter::netSpan);

			break;

		case SHORT_NET_FIRST:

			comparator = Comparator.comparingInt(ClosureNegotiatedRouter::netSpan)
					.thenComparingInt(net -> conflictCount(demand, net));

			break;

		default:

			throw new IllegalStateException("Unknown routing ordering");
		}

		nets.sort(comparator.thenComparing(net -> net.getBit().toString()));

		return nets;
	}

	// ==========================================
	// TRANSACTIONAL SOFT NET REROUTING
	// ==========================================

	private static boolean rerouteSoftNet(NegotiatedDemandModel model, RoutingNet net, Options options,
			SearchCounters counters) {

		BitRef bit = net.getBit();

		RoutingPin driver = net.getPrimaryDriver().orElseThrow();

		Set<GridPoint> previousTree = new LinkedHashSet<>(model.getNetPoints(bit));

		previousTree.add(driver.getLocation());

		Set<PinKey> previouslyConnected = new LinkedHashSet<>();

		for (RoutingPin sink : net.getSinks()) {

			if (previousTree.contains(sink.getLocation())) {

				previouslyConnected.add(sink.getKey());
			}
		}

		List<List<GridPoint>> previousPaths = model.removeNet(bit);

		Set<GridPoint> tree = new LinkedHashSet<>();

		tree.add(driver.getLocation());

		List<RoutingPin> remaining = new ArrayList<>(net.getSinks());

		try {

			while (!remaining.isEmpty()) {

				remaining.sort(Comparator.<RoutingPin>comparingInt(pin -> distanceToTree(pin.getLocation(), tree))
						.thenComparing(pin -> pin.getKey().toString()));

				RoutingPin sink = remaining.remove(0);

				if (tree.contains(sink.getLocation())) {

					continue;
				}

				SearchResult search = searchSoft(model, bit, sink.getLocation(), tree, options.maximumSearchNodes());

				counters.searches++;

				counters.expandedNodes += search.expandedNodes();

				if (search.limitReached()) {

					counters.searchLimits++;
				}

				if (!search.found()) {

					continue;
				}

				if (search.path().size() > 1) {

					model.appendPath(bit, search.path());
				}

				tree.addAll(search.path());
			}

			Set<PinKey> nowConnected = new LinkedHashSet<>();

			for (RoutingPin sink : net.getSinks()) {

				if (tree.contains(sink.getLocation())) {

					nowConnected.add(sink.getKey());
				}
			}

			/*
			 * Soft congestion may temporarily increase. Existing soft sink identities must
			 * not be lost.
			 */

			if (!nowConnected.containsAll(previouslyConnected)) {

				model.replaceNet(bit, previousPaths);

				return false;
			}

			return true;

		} catch (RuntimeException exception) {

			model.replaceNet(bit, previousPaths);

			throw exception;
		}
	}

	// ==========================================
	// HARD OCCUPANCY LEGALIZATION
	// ==========================================

	private static boolean canCommitPath(AccessNetlist access, BitRef bit, List<GridPoint> path, Set<GridPoint> tree,
			Map<GridPoint, BitRef> owners) {

		if (path.isEmpty()) {

			return false;
		}

		boolean attachesToTree = false;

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

				attachesToTree = true;
			}

			if (index > 0) {

				GridPoint previous = path.get(index - 1);

				if (!access.isLegalStep(previous, point)) {

					return false;
				}
			}
		}

		return attachesToTree;
	}

	private static void commitPath(BitRef bit, List<GridPoint> path, List<List<GridPoint>> netPaths,
			Set<GridPoint> tree, Map<GridPoint, BitRef> owners) {

		if (path.size() < 2) {

			return;
		}

		for (GridPoint point : path) {

			BitRef previousOwner = owners.get(point);

			if (previousOwner != null && !previousOwner.equals(bit)) {

				throw new IllegalStateException("Foreign wire collision during legalization");
			}
		}

		netPaths.add(List.copyOf(path));

		for (GridPoint point : path) {

			owners.put(point, bit);

			tree.add(point);
		}
	}

	private static Legalization legalize(NegotiatedDemandModel model, Ordering ordering, Options options) {

		AccessNetlist access = model.getAccess();

		Map<BitRef, List<List<GridPoint>>> softPaths = model.getPaths();

		Map<BitRef, List<List<GridPoint>>> legalPaths = new LinkedHashMap<>();

		Map<GridPoint, BitRef> owners = new LinkedHashMap<>();

		List<RoutingNet> nets = orderNets(model, ordering);

		AccessAwareRouter.Options searchOptions = new AccessAwareRouter.Options(options.maximumSearchNodes(), 10, 30, 2,
				2);

		long searches = 0;

		long expandedNodes = 0;

		long searchLimits = 0;

		for (RoutingNet net : nets) {

			BitRef bit = net.getBit();

			RoutingPin driver = net.getPrimaryDriver().orElseThrow();

			Set<GridPoint> tree = new LinkedHashSet<>();

			tree.add(driver.getLocation());

			List<List<GridPoint>> committed = new ArrayList<>();

			List<List<GridPoint>> proposed = softPaths.getOrDefault(bit, List.of());

			Set<GridPoint> hints = new LinkedHashSet<>();

			for (List<GridPoint> path : proposed) {

				hints.addAll(path);
			}

			/*
			 * Reuse provisional branches only when they are compatible with strict wire
			 * ownership.
			 */

			List<List<GridPoint>> pending = new ArrayList<>(proposed);

			boolean changed;

			do {

				changed = false;

				for (int index = 0; index < pending.size();) {

					List<GridPoint> path = pending.get(index);

					if (canCommitPath(access, bit, path, tree, owners)) {

						commitPath(bit, path, committed, tree, owners);

						pending.remove(index);

						changed = true;

					} else {

						index++;
					}
				}

			} while (changed && !pending.isEmpty());

			/*
			 * Reconnect remaining sinks using the existing strict access-aware router.
			 */

			List<RoutingPin> remaining = new ArrayList<>(net.getSinks());

			while (!remaining.isEmpty()) {

				remaining.sort(Comparator.<RoutingPin>comparingInt(pin -> distanceToTree(pin.getLocation(), tree))
						.thenComparing(pin -> pin.getKey().toString()));

				RoutingPin sink = remaining.remove(0);

				if (tree.contains(sink.getLocation())) {

					continue;
				}

				var search = AccessAwareRouter.searchPath(access, bit, sink.getLocation(), tree, owners, hints,
						searchOptions);

				searches++;

				expandedNodes += search.expandedNodes();

				if (!search.found()) {

					if (search.status().toString().contains("LIMIT")) {

						searchLimits++;
					}

					continue;
				}

				if (!canCommitPath(access, bit, search.path(), tree, owners)) {

					continue;
				}

				commitPath(bit, search.path(), committed, tree, owners);
			}

			if (!committed.isEmpty()) {

				legalPaths.put(bit, committed);
			}
		}

		State state = createState(access, legalPaths);

		return new Legalization(state, searches, expandedNodes, searchLimits);
	}

	// ==========================================
	// BEST-STATE SELECTION
	// ==========================================

	private static boolean betterSoft(Metrics candidate, Metrics current) {

		if (candidate.connectedSinks() != current.connectedSinks()) {

			return candidate.connectedSinks() > current.connectedSinks();
		}

		if (candidate.excessDemand() != current.excessDemand()) {

			return candidate.excessDemand() < current.excessDemand();
		}

		if (candidate.overusedNodes() != current.overusedNodes()) {

			return candidate.overusedNodes() < current.overusedNodes();
		}

		if (candidate.maximumDemand() != current.maximumDemand()) {

			return candidate.maximumDemand() < current.maximumDemand();
		}

		return candidate.totalDemand() < current.totalDemand();
	}

	private static boolean betterLegal(State candidate, State current, Audit original) {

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

		int firstLost = lostSinks(original, first);

		int secondLost = lostSinks(original, second);

		if (firstLost != secondLost) {

			return firstLost < secondLost;
		}

		if (first.wireLength() != second.wireLength()) {

			return first.wireLength() < second.wireLength();
		}

		return first.vias() < second.vias();
	}

	private static Candidate describeCandidate(int round, String ordering, Legalization legalization, Audit original,
			boolean selected) {

		Audit audit = legalization.state().audit();

		return new Candidate(round, ordering, audit.connectedSinks(), audit.disconnectedSinks(),
				audit.fullyRoutedNets(), audit.openNets(), audit.wireLength(), audit.vias(), audit.shortCircuits(),
				audit.errors().size(), lostSinks(original, audit), legalization.searches(),
				legalization.expandedNodes(), legalization.searchLimits(), audit.isValid(), selected);
	}

	private static Ordering softOrdering(int round) {

		return switch ((round - 1) % 3) {

		case 0 -> Ordering.CONFLICT_FIRST;

		case 1 -> Ordering.HIGH_FANOUT_FIRST;

		default -> Ordering.LARGE_DEMAND_FIRST;
		};
	}

	// ==========================================
	// MAIN CLOSURE OPTIMIZATION ALGORITHM
	// ==========================================

	public static Result optimize(AccessNetlist access, Map<BitRef, List<List<GridPoint>>> seedPaths, Options options) {

		long started = System.nanoTime();

		State seed = createState(access, seedPaths);

		if (!seed.audit().isValid()) {

			throw new IllegalArgumentException("Closure router requires a valid seed");
		}

		RoutingClosureAnalyzer analyzer = new RoutingClosureAnalyzer();

		RoutingClosureAnalyzer.Result analysis = analyzer.analyze(access, seed.paths(),
				RoutingClosureAnalyzer.Options.defaults());
		NegotiatedDemandModel model = NegotiatedDemandModel.buildProvisional(access, seed.paths(), analysis,
				NegotiatedDemandModel.Options.defaults());

		Metrics initialDemand = model.metrics();

		Snapshot bestSoft = model.snapshot();

		Metrics bestSoftMetrics = initialDemand;

		State best = seed;

		List<RoundResult> rounds = new ArrayList<>();

		List<Candidate> candidates = new ArrayList<>();

		System.out.println();
		System.out.println("INITIAL NEGOTIATED ROUTING STATE");

		System.out.println("------------------------------------------");

		System.out.println("Legal connected sinks: " + seed.audit().connectedSinks());

		System.out.println("Provisional connected sinks: " + initialDemand.connectedSinks());

		System.out.println("Initial overused nodes: " + initialDemand.overusedNodes());

		System.out.println("Initial excess demand: " + initialDemand.excessDemand());

		System.out.println();

		for (int round = 1; round <= options.maximumRounds(); round++) {

			if (best.audit().isComplete()) {

				break;
			}

			long roundStarted = System.nanoTime();

			/*
			 * Penalize overused resources before selecting replacement paths.
			 */

			model.advanceRound();

			Ordering ordering = softOrdering(round);

			List<RoutingNet> nets = orderNets(model, ordering);

			Set<BitRef> conflicting = new LinkedHashSet<>(model.getConflictingNets());

			boolean fullReroute = round == 1 || (round - 1) % options.fullRerouteInterval() == 0
					|| conflicting.isEmpty();

			int rerouted = 0;

			int restored = 0;

			SearchCounters counters = new SearchCounters();

			for (RoutingNet net : nets) {

				if (!fullReroute && !conflicting.contains(net.getBit())) {

					continue;
				}

				boolean accepted = rerouteSoftNet(model, net, options, counters);

				if (accepted) {

					rerouted++;

				} else {

					restored++;
				}
			}

			model.verifyConsistency();

			Metrics current = model.metrics();

			if (betterSoft(current, bestSoftMetrics)) {

				bestSoft = model.snapshot();

				bestSoftMetrics = current;
			}

			/*
			 * Candidate 1: Independently accept the entire provisional routing only if
			 * capacity is legal.
			 */

			if (current.capacityLegal()) {

				State direct = createState(access, model.getPaths());

				boolean selected = betterLegal(direct, best, seed.audit());

				if (selected) {

					best = direct;
				}

				candidates.add(describeCandidate(round, "DIRECT_CAPACITY_LEGAL", new Legalization(direct, 0, 0, 0),
						seed.audit(), selected));
			}

			/*
			 * Candidate 2: Strict legalization beginning with nets that have the fewest
			 * resource conflicts.
			 */

			Legalization first = legalize(model, Ordering.LOW_CONFLICT_FIRST, options);

			counters.expandedNodes += first.expandedNodes();

			counters.searchLimits += first.searchLimits();

			boolean selectedFirst = betterLegal(first.state(), best, seed.audit());

			if (selectedFirst) {

				best = first.state();
			}

			candidates.add(
					describeCandidate(round, Ordering.LOW_CONFLICT_FIRST.name(), first, seed.audit(), selectedFirst));

			/*
			 * Candidate 3: Alternative hard legalization ordering.
			 */

			if (options.evaluateAlternativeOrdering() && !best.audit().isComplete()) {

				Ordering alternative = round % 2 == 0 ? Ordering.HIGH_FANOUT_FIRST : Ordering.SHORT_NET_FIRST;

				Legalization second = legalize(model, alternative, options);

				counters.expandedNodes += second.expandedNodes();

				counters.searchLimits += second.searchLimits();

				boolean selectedSecond = betterLegal(second.state(), best, seed.audit());

				if (selectedSecond) {

					best = second.state();
				}

				candidates.add(describeCandidate(round, alternative.name(), second, seed.audit(), selectedSecond));
			}

			long totalHistory = model.getHistory().values().stream().mapToLong(Integer::longValue).sum();

			double elapsed = (System.nanoTime() - roundStarted) / 1_000_000.0;

			RoundResult roundResult = new RoundResult(round, ordering.name(), model.getPresentCost(), rerouted,
					restored, current.connectedSinks(), current.overusedNodes(), current.excessDemand(),
					current.conflictingNets(), current.maximumDemand(), bestSoftMetrics.connectedSinks(),
					bestSoftMetrics.excessDemand(), best.audit().connectedSinks(), best.audit().fullyRoutedNets(),
					totalHistory, counters.searches, counters.expandedNodes, counters.searchLimits, elapsed);

			rounds.add(roundResult);

			System.out.printf(Locale.US,
					"Round %02d | %-20s | Soft=%d | " + "Overused=%d | Excess=%d | " + "Best legal=%d/%d | %.2f ms%n",
					round, ordering.name(), current.connectedSinks(), current.overusedNodes(), current.excessDemand(),
					best.audit().connectedSinks(), seed.audit().totalSinks(), elapsed);
		}

		return new Result(access, options, seed, best, initialDemand, bestSoft, bestSoftMetrics, model.getHistory(),
				rounds, candidates, (System.nanoTime() - started) / 1_000_000.0);
	}

	// ==========================================
	// REPORT GENERATION
	// ==========================================

	public static String createSummary(Result result) {

		StringBuilder report = new StringBuilder();

		Audit seed = result.seed().audit();

		Audit best = result.best().audit();

		report.append("==========================================\n");

		report.append("SILICONROUTE V17 - CLOSURE NEGOTIATED ROUTER\n");

		report.append("==========================================\n\n");

		report.append("Module: ").append(result.access().getNetlist().getModuleName()).append('\n');

		report.append("Geometry policy: ").append(result.access().getPolicy()).append('\n');

		report.append("Physical gates: ").append(result.access().getNetlist().getGateCount()).append('\n');

		report.append("Electrical nets: ").append(result.access().getNetlist().getNetCount()).append('\n');

		report.append("Total sinks: ").append(seed.totalSinks()).append("\n\n");

		report.append("SOFT NEGOTIATION RESULTS\n");

		report.append("------------------------------------------\n");

		report.append("Initial provisional sinks: ").append(result.initialDemand().connectedSinks()).append('\n');

		report.append("Best provisional sinks: ").append(result.bestSoftMetrics().connectedSinks()).append('\n');

		report.append("Initial overused nodes: ").append(result.initialDemand().overusedNodes()).append('\n');

		report.append("Best overused nodes: ").append(result.bestSoftMetrics().overusedNodes()).append('\n');

		report.append("Initial excess demand: ").append(result.initialDemand().excessDemand()).append('\n');

		report.append("Best excess demand: ").append(result.bestSoftMetrics().excessDemand()).append('\n');

		report.append("Excess demand reduction: ").append(result.excessDemandReduction()).append('\n');

		report.append(String.format(Locale.US, "Excess demand reduction: %.4f%%%n",
				percent(result.excessDemandReduction(), result.initialDemand().excessDemand())));

		report.append("Best conflicting nets: ").append(result.bestSoftMetrics().conflictingNets()).append('\n');

		report.append("Best soft capacity status: ")
				.append(result.bestSoftMetrics().capacityLegal() ? "CAPACITY_LEGAL" : "OVERUSED").append("\n\n");

		report.append("ACTUAL LEGAL ROUTING RESULTS\n");

		report.append("------------------------------------------\n");

		report.append("V16 connected sinks: ").append(seed.connectedSinks()).append('\n');

		report.append("V17 connected sinks: ").append(best.connectedSinks()).append('\n');

		report.append("Net recovered sinks: ").append(result.recoveredSinks()).append('\n');

		report.append("Remaining disconnected sinks: ").append(best.disconnectedSinks()).append('\n');

		report.append(String.format(Locale.US, "V16 reference connectivity: %.4f%%%n", connectivity(seed)));

		report.append(String.format(Locale.US, "V17 legal connectivity: %.4f%%%n", connectivity(best)));

		report.append(String.format(Locale.US, "Connectivity gain: %.4f " + "percentage points%n",
				result.connectivityGain()));

		report.append("V16 complete nets: ").append(seed.fullyRoutedNets()).append('\n');

		report.append("V17 complete nets: ").append(best.fullyRoutedNets()).append('\n');

		report.append("Remaining open nets: ").append(best.openNets()).append('\n');

		report.append("Newly connected sink identities: ").append(result.newlyConnectedSinks()).append('\n');

		report.append("Lost original sink identities: ").append(result.lostOriginalSinks()).append('\n');

		report.append("Initial wire length: ").append(seed.wireLength()).append('\n');

		report.append("Final wire length: ").append(best.wireLength()).append('\n');

		report.append("Initial vias: ").append(seed.vias()).append('\n');

		report.append("Final vias: ").append(best.vias()).append("\n\n");

		report.append("NEGOTIATION PERFORMANCE\n");

		report.append("------------------------------------------\n");

		report.append("Completed rounds: ").append(result.rounds().size()).append('\n');

		report.append("Legalization candidates: ").append(result.candidates().size()).append('\n');

		report.append("Valid legalization candidates: ")
				.append(result.candidates().stream().filter(Candidate::valid).count()).append('\n');

		report.append("Best-state updates: ").append(result.candidates().stream().filter(Candidate::selected).count())
				.append('\n');

		report.append("Historical resource records: ").append(result.finalHistory().size()).append('\n');

		report.append(String.format(Locale.US, "Execution time: %.4f ms%n%n", result.elapsedMilliseconds()));

		report.append("FINAL VALIDATION\n");

		report.append("------------------------------------------\n");

		report.append("Short circuits: ").append(best.shortCircuits()).append('\n');

		report.append("Integrity errors: ").append(best.errors().size()).append('\n');

		report.append("Independent validation: ").append(best.isValid() ? "PASSED" : "FAILED").append('\n');

		report.append("Aggregate connectivity regression: ")
				.append(best.connectedSinks() >= seed.connectedSinks() ? "NOT ACCEPTED" : "DETECTED").append('\n');

		report.append("Routing completion: ").append(result.isComplete() ? "COMPLETE" : "INCOMPLETE").append('\n');

		report.append("Final assessment: ")
				.append(result.recoveredSinks() > 0 ? "CONNECTIVITY_IMPROVED" : "BEST_REFERENCE_PRESERVED")
				.append('\n');

		report.append("Provisional connectivity is not " + "legal connectivity.\n");

		report.append("Individual sink identities may change " + "during global legalization.\n");

		report.append("Original V16 routes: PRESERVED\n");

		report.append("Technology legality: NOT ESTABLISHED\n");

		report.append("Global optimum: NOT GUARANTEED\n");

		report.append("Manufacturing sign-off: NOT PERFORMED\n");

		return report.toString();
	}

	// ==========================================
	// CSV UTILITIES
	// ==========================================

	private static String csv(Object... values) {

		StringBuilder line = new StringBuilder();

		for (int index = 0; index < values.length; index++) {

			if (index > 0) {

				line.append(',');
			}

			String value = String.valueOf(values[index]);

			line.append('"').append(value.replace("\"", "\"\"")).append('"');
		}

		line.append('\n');

		return line.toString();
	}

	private static String netName(AccessNetlist access, BitRef bit) {

		RoutingNet net = access.getNetlist().getNetIndex().get(bit);

		return net == null ? bit.toString() : net.getName();
	}

	private static String exportableRoutes(AccessNetlist access, Map<BitRef, List<List<GridPoint>>> paths) {

		StringBuilder output = new StringBuilder("Bit,Net,Path_Index,Point_Index," + "X,Y,Layer,Overcell_Node\n");

		List<BitRef> bits = new ArrayList<>(paths.keySet());

		bits.sort(Comparator.comparing(Object::toString));

		for (BitRef bit : bits) {

			List<List<GridPoint>> netPaths = paths.get(bit);

			for (int pathIndex = 0; pathIndex < netPaths.size(); pathIndex++) {

				List<GridPoint> path = netPaths.get(pathIndex);

				for (int pointIndex = 0; pointIndex < path.size(); pointIndex++) {

					GridPoint point = path.get(pointIndex);

					output.append(csv(bit, netName(access, bit), pathIndex, pointIndex, point.x(), point.y(),
							point.layer(), access.getRelaxedNodes().contains(point)));
				}
			}
		}

		return output.toString();
	}

	// ==========================================
	// REPORT EXPORT
	// ==========================================

	public static List<Path> export(Result result) throws IOException {

		Files.createDirectories(REPORT_DIRECTORY);

		String prefix = result.access().getNetlist().getModuleName().equals("alu_4bit") ? "alu"
				: result.access().getNetlist().getModuleName();

		List<Path> exported = new ArrayList<>();

		// REPORT 1: SUMMARY

		writeReport(exported, prefix + "_closure_negotiation_summary.txt", createSummary(result));

		// REPORT 2: CONVERGENCE

		StringBuilder convergence = new StringBuilder("Round,Ordering,Present_Cost," + "Nets_Rerouted,Nets_Restored,"
				+ "Soft_Connected,Overused_Nodes," + "Excess_Demand,Conflicting_Nets," + "Maximum_Demand,"
				+ "Best_Soft_Connected," + "Best_Soft_Excess," + "Best_Legal_Connected," + "Best_Legal_Complete_Nets,"
				+ "Total_History,Soft_Searches," + "Expanded_Nodes,Search_Limits," + "Elapsed_ms\n");

		for (RoundResult round : result.rounds()) {

			convergence.append(csv(round.round(), round.ordering(), round.presentCost(), round.netsRerouted(),
					round.netsRestored(), round.provisionalConnected(), round.overusedNodes(), round.excessDemand(),
					round.conflictingNets(), round.maximumDemand(), round.bestSoftConnected(), round.bestSoftExcess(),
					round.bestLegalConnected(), round.bestLegalCompleteNets(), round.totalHistory(),
					round.softSearches(), round.expandedNodes(), round.searchLimits(), round.elapsedMilliseconds()));
		}

		writeReport(exported, prefix + "_closure_negotiation_convergence.csv", convergence.toString());

		// REPORT 3: LEGALIZATION BENCHMARK

		StringBuilder benchmark = new StringBuilder("Round,Ordering,Connected_Sinks," + "Disconnected_Sinks,"
				+ "Complete_Nets,Open_Nets," + "Wire_Length,Vias,Shorts," + "Integrity_Errors," + "Original_Sinks_Lost,"
				+ "Searches,Expanded_Nodes," + "Search_Limits,Valid," + "Best_State_Update\n");

		for (Candidate candidate : result.candidates()) {

			benchmark.append(csv(candidate.round(), candidate.ordering(), candidate.connectedSinks(),
					candidate.disconnectedSinks(), candidate.completeNets(), candidate.openNets(),
					candidate.wireLength(), candidate.vias(), candidate.shortCircuits(), candidate.integrityErrors(),
					candidate.originalSinksLost(), candidate.searches(), candidate.expandedNodes(),
					candidate.searchLimits(), candidate.valid(), candidate.selected()));
		}

		writeReport(exported, prefix + "_closure_legalization_benchmark.csv", benchmark.toString());

		// REPORT 4: BEST LEGAL ROUTES

		writeReport(exported, prefix + "_closure_final_routes.csv",
				exportableRoutes(result.access(), result.best().paths()));

		// REPORT 5: BEST PROVISIONAL ROUTES

		writeReport(exported, prefix + "_closure_best_soft_routes.csv",
				exportableRoutes(result.access(), result.bestSoft().paths()));

		// REPORT 6: RESOURCE HISTORY

		StringBuilder history = new StringBuilder("X,Y,Layer,Historical_Cost\n");

		List<GridPoint> historicalPoints = new ArrayList<>(result.finalHistory().keySet());

		historicalPoints.sort(Comparator.comparingInt(GridPoint::layer).thenComparingInt(GridPoint::y)
				.thenComparingInt(GridPoint::x));

		for (GridPoint point : historicalPoints) {

			history.append(csv(point.x(), point.y(), point.layer(), result.finalHistory().get(point)));
		}

		writeReport(exported, prefix + "_closure_resource_history.csv", history.toString());

		// REPORT 7: SINK IDENTITY COMPARISON

		StringBuilder sinkComparison = new StringBuilder(
				"Bit,Net,Pin_Key,Pin_Name," + "Before_Connected," + "After_Connected,Change\n");

		for (RoutingNet net : result.access().getNetlist().getRoutableNets()) {

			for (RoutingPin sink : net.getSinks()) {

				boolean before = result.seed().audit().connectedPins().contains(sink.getKey());

				boolean after = result.best().audit().connectedPins().contains(sink.getKey());

				String change;

				if (!before && after) {

					change = "RECOVERED";

				} else if (before && !after) {

					change = "LOST";

				} else if (before) {

					change = "PRESERVED";

				} else {

					change = "STILL_OPEN";
				}

				sinkComparison.append(
						csv(net.getBit(), net.getName(), sink.getKey(), sink.getDisplayName(), before, after, change));
			}
		}

		writeReport(exported, prefix + "_closure_sink_comparison.csv", sinkComparison.toString());

		// REPORT 8: BEST SOFT OVERUSED RESOURCES

		NegotiatedDemandModel restored = new NegotiatedDemandModel(result.access(),
				NegotiatedDemandModel.Options.defaults());

		restored.restore(result.bestSoft());

		StringBuilder overused = new StringBuilder("X,Y,Layer,Demand,Excess," + "Historical_Cost,Users\n");

		List<GridPoint> points = new ArrayList<>(restored.getOverusedNodes());

		points.sort(Comparator.<GridPoint>comparingInt(restored::demand).reversed().thenComparingInt(GridPoint::layer)
				.thenComparingInt(GridPoint::y).thenComparingInt(GridPoint::x));

		for (GridPoint point : points) {

			List<String> users = new ArrayList<>();

			for (BitRef bit : restored.getUsers(point)) {

				users.add(bit.toString());
			}

			Collections.sort(users);

			overused.append(csv(point.x(), point.y(), point.layer(), restored.demand(point), restored.overflow(point),
					restored.historicalCost(point), String.join(";", users)));
		}

		writeReport(exported, prefix + "_closure_remaining_soft_conflicts.csv", overused.toString());

		// REPORT 9: LAYER COMPARISON

		StringBuilder layerComparison = new StringBuilder("Layer,Capacity,Original_Occupied," + "Final_Legal_Occupied,"
				+ "Best_Soft_Occupied," + "Best_Soft_Demand," + "Best_Soft_Overuse," + "Best_Soft_Excess\n");

		for (var layer : restored.layerDemand()) {

			int index = layer.layer();

			long before = result.seed().audit().owners().keySet().stream().filter(point -> point.layer() == index)
					.count();

			long after = result.best().audit().owners().keySet().stream().filter(point -> point.layer() == index)
					.count();

			layerComparison.append(csv(index, layer.availableNodes(), before, after, layer.occupiedNodes(),
					layer.totalDemand(), layer.overusedNodes(), layer.excessDemand()));
		}

		writeReport(exported, prefix + "_closure_layer_comparison.csv", layerComparison.toString());

		return List.copyOf(exported);
	}

	private static void writeReport(List<Path> exported, String filename, String contents) throws IOException {

		Path destination = REPORT_DIRECTORY.resolve(filename);

		Files.writeString(destination, contents);

		exported.add(destination);
	}

	// ==========================================
	// INTEGRATION TEST FRAMEWORK
	// ==========================================

	private static void test(String name, boolean condition) {

		if (!condition) {

			throw new AssertionError("FAILED: " + name);
		}

		passedTests++;

		System.out.printf(Locale.US, "TEST %02d PASSED | %s%n", passedTests, name);
	}

	private static boolean monotonicLegalConnectivity(Result result) {

		int previous = result.seed().audit().connectedSinks();

		for (RoundResult round : result.rounds()) {

			if (round.bestLegalConnected() < previous) {

				return false;
			}

			previous = round.bestLegalConnected();
		}

		return true;
	}

	private static boolean softBestMonotonic(Result result) {

		int connected = result.initialDemand().connectedSinks();

		long excess = result.initialDemand().excessDemand();

		for (RoundResult round : result.rounds()) {

			if (round.bestSoftConnected() < connected) {

				return false;
			}

			if (round.bestSoftConnected() == connected && round.bestSoftExcess() > excess) {

				return false;
			}

			connected = round.bestSoftConnected();

			excess = round.bestSoftExcess();
		}

		return true;
	}

	private static boolean invalidCandidatesRejected(Result result) {

		for (Candidate candidate : result.candidates()) {

			if (candidate.selected() && !candidate.valid()) {

				return false;
			}
		}

		return true;
	}

	// ==========================================
	// MAIN METHOD
	// ==========================================

	public static void main(String[] args) throws Exception {

		Locale.setDefault(Locale.US);

		passedTests = 0;

		System.out.println("==========================================");

		System.out.println("SILICONROUTE V17 - CLOSURE NEGOTIATED ROUTER");

		System.out.println("DAY 18 - STEP 3");

		System.out.println("==========================================");

		System.out.println();

		// Load actual V16 optimized routing.

		PinAccessVisualizer.Data data = PinAccessVisualizer.loadData();

		AccessNetlist access = data.access();

		Map<BitRef, List<List<GridPoint>>> original = immutablePaths(data.afterPaths());

		Audit seed = AccessAwareNetlistBuilder.audit(access, original);

		System.out.println();
		System.out.println("PHASE 1: V16 REFERENCE VERIFICATION");

		test("Real ALU module", access.getNetlist().getModuleName().equals("alu_4bit"));

		test("119 physical gates preserved", access.getNetlist().getGateCount() == 119);

		test("375 physical pins preserved", access.getNetlist().getPinCount() == 375);

		test("130 electrical nets preserved", access.getNetlist().getNetCount() == 130);

		test("245 sink endpoints preserved", seed.totalSinks() == 245);

		test("Four-layer geometry preserved", access.getConfig().getLayerCount() == 4);

		test("V16 routing independently valid", seed.isValid());

		test("Actual 182 connected sinks reproduced", seed.connectedSinks() == 182);

		test("Actual 86 complete nets reproduced", seed.fullyRoutedNets() == 86);

		test("Original wire and via statistics", seed.wireLength() == 4333 && seed.vias() == 638);

		System.out.println();
		System.out.println("PHASE 2: ITERATIVE NEGOTIATED CLOSURE");

		Result result = optimize(access, original, Options.defaults());

		System.out.println();
		System.out.println("PHASE 3: NEGOTIATION INTEGRATION TESTS");

		test("9843 routing resources preserved", result.initialDemand().availableNodes() == 9843);

		test("245 provisional sinks reproduced", result.initialDemand().connectedSinks() == 245);

		test("692 initial overused nodes reproduced", result.initialDemand().overusedNodes() == 692);

		test("1310 initial excess demand reproduced", result.initialDemand().excessDemand() == 1310);

		test("Initial conflict accounting",
				result.initialDemand().conflictingNets() == 96 && result.initialDemand().maximumDemand() == 9);

		test("Negotiation rounds executed",
				!result.rounds().isEmpty() && result.rounds().size() <= result.options().maximumRounds());

		test("Best provisional state preserved", softBestMonotonic(result));

		test("Historical penalties generated", !result.finalHistory().isEmpty());

		test("Legalization candidates evaluated", !result.candidates().isEmpty());

		test("Invalid legalization candidates rejected", invalidCandidatesRejected(result));

		test("Legal connectivity never regresses", monotonicLegalConnectivity(result));

		test("Final routing contains no short circuits", result.best().audit().shortCircuits() == 0);

		test("Final routing contains no integrity errors", result.best().audit().errors().isEmpty());

		test("Actual V16 connectivity protected", result.best().audit().connectedSinks() >= 182);

		test("Final sink accounting correct",
				result.best().audit().connectedSinks() + result.best().audit().disconnectedSinks() == 245);

		test("Final net accounting correct",
				result.best().audit().fullyRoutedNets() + result.best().audit().openNets() == 130);

		test("Sink identity gain accounting correct",
				result.newlyConnectedSinks() - result.lostOriginalSinks() == result.recoveredSinks());

		Audit replay = AccessAwareNetlistBuilder.audit(access, result.bestPaths());

		test("Independent final route replay valid",
				replay.isValid() && replay.connectedPins().equals(result.best().audit().connectedPins())
						&& replay.wireLength() == result.best().audit().wireLength()
						&& replay.vias() == result.best().audit().vias());

		test("Original V16 route data unchanged", original.equals(data.afterPaths()));

		boolean immutable = false;

		try {

			result.bestPaths().clear();

		} catch (UnsupportedOperationException exception) {

			immutable = true;
		}

		test("Best route snapshot immutable", immutable);

		System.out.println();
		System.out.println("PHASE 4: REPORT EXPORT");

		List<Path> reports = export(result);

		test("Nine closure reports exported", reports.size() == 9 && reports.stream().allMatch(Files::isRegularFile));

		Map<BitRef, List<List<GridPoint>>> exportedRoutes = PinAccessVisualizer
				.loadRoutes(REPORT_DIRECTORY.resolve("alu_closure_final_routes.csv"), access);

		Audit exportedAudit = AccessAwareNetlistBuilder.audit(access, exportedRoutes);

		test("Exported legal routes replay successfully",
				exportedAudit.isValid() && exportedAudit.connectedPins().equals(replay.connectedPins())
						&& exportedAudit.wireLength() == replay.wireLength() && exportedAudit.vias() == replay.vias());

		System.out.println();
		System.out.println(createSummary(result));

		System.out.println("==========================================");

		System.out.println("FINAL CLOSURE NEGOTIATION TEST REPORT");

		System.out.println("==========================================");

		System.out.println("Passed tests: " + passedTests);

		System.out.println("Failed tests: 0");

		System.out.println("Reports exported: " + reports.size());

		for (Path report : reports) {

			System.out.println("EXPORTED: " + report.getFileName());
		}

		System.out.println("Report directory: " + REPORT_DIRECTORY);

		System.out.println();

		System.out.println("ALL " + passedTests + " CLOSURE NEGOTIATION TESTS PASSED!");

		System.out.println("ACTUAL V16 REFERENCE: 74.2857%");

		System.out.printf(Locale.US, "BEST LEGAL V17 CONNECTIVITY: %.4f%%%n", connectivity(result.best().audit()));

		System.out.println("NET RECOVERED SINKS: " + result.recoveredSinks());

		System.out.println("REMAINING FAILED SINKS: " + result.best().audit().disconnectedSinks());

		System.out.println("SHORT CIRCUITS: " + result.best().audit().shortCircuits());

		System.out.println("HISTORICAL CONGESTION ROUTING: PERFORMED");

		System.out.println("STRICT ROUTING LEGALIZATION: PERFORMED");

		System.out.println("BEST LEGAL STATE PROTECTION: VERIFIED");

		System.out.println("DAY 18 STEP 3 COMPLETE!");

		System.out.println("NEXT: MultiNetRecoveryEngine.java");

		System.out.println("==========================================");
	}
}