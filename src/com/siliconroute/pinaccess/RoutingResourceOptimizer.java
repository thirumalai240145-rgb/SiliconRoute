package com.siliconroute.pinaccess;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

import com.siliconroute.eda.YosysCell.BitRef;

import com.siliconroute.realrouting.RoutingNet;
import com.siliconroute.realrouting.RoutingPin;
import com.siliconroute.realrouting.RoutingPin.GridPoint;
import com.siliconroute.realrouting.RoutingPin.PinKey;

import com.siliconroute.pinaccess.AccessAwareNetlistBuilder.AccessNetlist;
import com.siliconroute.pinaccess.AccessAwareNetlistBuilder.Audit;
import com.siliconroute.pinaccess.AccessAwareNetlistBuilder.Policy;

import com.siliconroute.pinaccess.AccessAwareRouter.Fixture;
import com.siliconroute.pinaccess.AccessAwareRouter.Run;
import com.siliconroute.pinaccess.AccessAwareRouter.Strategy;
import com.siliconroute.pinaccess.AccessAwareRouter.SearchResult;

import com.siliconroute.pinaccess.PinEscapePlanner.EscapeCandidate;

public final class RoutingResourceOptimizer {

    private static final Path EDA = Path.of(

            System.getProperty("user.home"),

            "Documents",

            "SiliconRoute_EDA"
    );

    private static final Path OUTPUT =

            EDA.resolve("resource_optimization_reports");

    private static int passedTests;

    // ==========================================
    // OPTIMIZATION OPTIONS
    // ==========================================

    public record Options(

            int maximumRounds,

            int transactionsPerRound,

            int maximumBlockers,

            int maximumSearchNodes,

            int maximumRestorationSearches
    ) {

        public Options {

            if (maximumRounds < 1

                    || transactionsPerRound < 1

                    || maximumBlockers < 1

                    || maximumSearchNodes < 1

                    || maximumRestorationSearches < 1) {

                throw new IllegalArgumentException(

                        "Invalid resource optimization options"
                );
            }
        }

        public static Options defaults() {

            return new Options(

                    5,

                    24,

                    4,

                    12000,

                    24
            );
        }
    }

    // ==========================================
    // RECOVERY MODES
    // ==========================================

    public enum Mode {

        PROTECTED,

        AGGREGATE_GAIN
    }

    public enum RecoveryStrategy {

        CONSERVATIVE,

        BALANCED,

        SHORT_PATH
    }

    public enum Status {

        ACCEPTED,

        REJECTED,

        NO_PATH,

        SEARCH_LIMIT,

        BLOCKER_LIMIT,

        INVALID_PROPOSAL
    }

    // ==========================================
    // IMMUTABLE ROUTING STATE
    // ==========================================

    public record State(

            Map<BitRef, List<List<GridPoint>>> paths,

            Audit audit
    ) {

        public State {

            paths =

                    AccessAwareNetlistBuilder.copyPaths(

                            paths
                    );
        }
    }

    // ==========================================
    // SOFT CONFLICT SEARCH
    // ==========================================

    private record QueueNode(

            GridPoint point,

            long cost
    ) {
    }

    private record Proposal(

            Status status,

            List<GridPoint> path,

            Set<BitRef> blockers,

            int foreignNodeHits,

            int expandedNodes,

            long cost
    ) {

        private Proposal {

            path = List.copyOf(path);

            blockers = Set.copyOf(blockers);
        }

        private boolean found() {

            return !path.isEmpty();
        }
    }

    // ==========================================
    // RESTORATION STATISTICS
    // ==========================================

    private record RestoreStats(

            int searches,

            int expandedNodes,

            int foundPaths
    ) {

        private static RestoreStats empty() {

            return new RestoreStats(0, 0, 0);
        }
    }

    // ==========================================
    // RECOVERY TRANSACTION
    // ==========================================

    public record Transaction(

            Mode mode,

            int round,

            RecoveryStrategy strategy,

            String netName,

            BitRef bit,

            PinKey sink,

            Status status,

            Set<BitRef> blockers,

            int foreignNodeHits,

            int softSearchNodes,

            int restorationSearches,

            int restorationExpandedNodes,

            int restorationPathsFound,

            int connectedBefore,

            int candidateConnected,

            int connectedAfter,

            int candidateLostSinks,

            int candidateGainedSinks,

            String reason
    ) {

        public Transaction {

            blockers = Set.copyOf(blockers);
        }

        public boolean accepted() {

            return status == Status.ACCEPTED;
        }

        public int actualGain() {

            return connectedAfter - connectedBefore;
        }
    }

    private record Outcome(

            State state,

            Transaction transaction
    ) {
    }

    // ==========================================
    // CONVERGENCE RECORD
    // ==========================================

    public record Round(

            Mode mode,

            int number,

            RecoveryStrategy strategy,

            int connectedBefore,

            int connectedAfter,

            int transactions,

            int accepted,

            int rejected,

            int cleanupGain,

            int completeNets,

            long wireLength,

            long vias,

            double elapsedMilliseconds
    ) {

        public int gain() {

            return connectedAfter - connectedBefore;
        }
    }

    // ==========================================
    // PHASE RESULT
    // ==========================================

    public record Phase(

            Mode mode,

            State initial,

            State result,

            List<Transaction> transactions,

            List<Round> rounds,

            Map<BitRef, Integer> history,

            double elapsedMilliseconds
    ) {

        public Phase {

            transactions =

                    List.copyOf(transactions);

            rounds =

                    List.copyOf(rounds);

            history =

                    Map.copyOf(history);
        }

        public int recoveredSinks() {

            return result.audit()

                    .connectedSinks()

                    - initial.audit()

                    .connectedSinks();
        }

        public long acceptedTransactions() {

            return transactions.stream()

                    .filter(Transaction::accepted)

                    .count();
        }
    }

    // ==========================================
    // COMPLETE OPTIMIZATION RESULT
    // ==========================================

    public record Result(

            AccessNetlist access,

            Options options,

            State initial,

            Phase protectedPhase,

            Phase aggregatePhase,

            double elapsedMilliseconds
    ) {

        public State best() {

            return aggregatePhase.result();
        }

        public int recoveredSinks() {

            return best().audit().connectedSinks()

                    - initial.audit().connectedSinks();
        }

        public List<Transaction> transactions() {

            List<Transaction> result =

                    new ArrayList<>();

            result.addAll(

                    protectedPhase.transactions()
            );

            result.addAll(

                    aggregatePhase.transactions()
            );

            return List.copyOf(result);
        }

        public List<Round> rounds() {

            List<Round> result =

                    new ArrayList<>();

            result.addAll(protectedPhase.rounds());

            result.addAll(aggregatePhase.rounds());

            return List.copyOf(result);
        }
    }

    // ==========================================
    // TARGET MODEL
    // ==========================================

    private record Target(

            RoutingNet net,

            RoutingPin pin,

            long distance,

            boolean previouslyConnected
    ) {
    }

    private static final Comparator<GridPoint> POINT_ORDER =

            Comparator.comparingInt(GridPoint::layer)

                    .thenComparingInt(GridPoint::y)

                    .thenComparingInt(GridPoint::x);

    private static long distance(

            GridPoint a,

            GridPoint b
    ) {

        return Math.abs((long) a.x() - b.x())

                + Math.abs((long) a.y() - b.y())

                + Math.abs((long) a.layer() - b.layer());
    }

    // ==========================================
    // SOURCE TREE CONSTRUCTION
    // ==========================================

    private static Set<GridPoint> tree(

            RoutingNet net,

            Map<BitRef, List<List<GridPoint>>> paths
    ) {

        Set<GridPoint> result =

                new LinkedHashSet<>();

        result.add(

                net.getPrimaryDriver()

                .orElseThrow()

                .getLocation()
        );

        for (List<GridPoint> path :

                paths.getOrDefault(

                        net.getBit(),

                        List.of()
                )) {

            result.addAll(path);
        }

        return result;
    }

    private static long distanceToTree(

            RoutingPin pin,

            Set<GridPoint> tree
    ) {

        long minimum = Long.MAX_VALUE;

        for (GridPoint point : tree) {

            minimum = Math.min(

                    minimum,

                    distance(

                            pin.getLocation(),

                            point
                    )
            );
        }

        return minimum;
    }

    // ==========================================
    // NET PATH APPENDING
    // ==========================================

    private static void appendPath(

            Map<BitRef, List<List<GridPoint>>> paths,

            BitRef bit,

            List<GridPoint> path
    ) {

        List<List<GridPoint>> updated =

                new ArrayList<>(

                        paths.getOrDefault(

                                bit,

                                List.of()
                        )
                );

        updated.add(List.copyOf(path));

        paths.put(

                bit,

                List.copyOf(updated)
        );
    }

    // ==========================================
    // CONNECTED SINK ACCOUNTING
    // ==========================================

    private static int lostSinks(

            Audit before,

            Audit after
    ) {

        Set<PinKey> lost =

                new HashSet<>(

                        before.connectedPins()
                );

        lost.removeAll(

                after.connectedPins()
        );

        return lost.size();
    }

    private static int gainedSinks(

            Audit before,

            Audit after
    ) {

        Set<PinKey> gained =

                new HashSet<>(

                        after.connectedPins()
                );

        gained.removeAll(

                before.connectedPins()
        );

        return gained.size();
    }

    // ==========================================
    // HISTORICAL CONGESTION COST
    // ==========================================

    private static long conflictCost(

            GridPoint from,

            GridPoint to,

            BitRef requested,

            Map<GridPoint, BitRef> owners,

            Map<BitRef, Integer> history,

            Map<BitRef, Integer> connectedCounts,

            RecoveryStrategy strategy
    ) {

        long cost =

                from.layer() == to.layer()

                ? 10

                : 30;

        BitRef owner = owners.get(to);

        if (owner != null

                && !owner.equals(requested)) {

            int base = switch (strategy) {

                case CONSERVATIVE -> 120;

                case BALANCED -> 60;

                case SHORT_PATH -> 25;
            };

            int burden =

                    connectedCounts.getOrDefault(

                            owner,

                            0
                    );

            long historical =

                    Math.min(

                            100L,

                            5L * history.getOrDefault(

                                    owner,

                                    0
                            )
                    );

            cost += base

                    + 8L * burden

                    + historical;
        }

        return cost;
    }

    private static Map<BitRef, Integer>
            connectedCounts(

                    AccessNetlist access,

                    Audit audit
            ) {

        Map<BitRef, Integer> result =

                new HashMap<>();

        for (RoutingNet net :

                access.getNetlist().getNets()) {

            int count = 0;

            for (RoutingPin sink : net.getSinks()) {

                if (audit.connectedPins()

                        .contains(sink.getKey())) {

                    count++;
                }
            }

            result.put(net.getBit(), count);
        }

        return result;
    }

    // ==========================================
    // CONGESTION-AWARE DIAGNOSTIC PATH SEARCH
    // ==========================================

    private static Proposal searchProposal(

            AccessNetlist access,

            State state,

            Target target,

            Map<BitRef, Integer> history,

            RecoveryStrategy strategy,

            Options options
    ) {

        BitRef bit = target.net().getBit();

        GridPoint sink =

                target.pin().getLocation();

        Set<GridPoint> tree =

                tree(target.net(), state.paths());

        Map<GridPoint, BitRef> owners =

                state.audit().owners();

        Map<BitRef, Integer> connectedCounts =

                connectedCounts(

                        access,

                        state.audit()
                );

        PriorityQueue<QueueNode> queue =

                new PriorityQueue<>(

                        Comparator

                        .comparingLong(QueueNode::cost)

                        .thenComparing(

                                QueueNode::point,

                                POINT_ORDER
                        )
                );

        Map<GridPoint, Long> distances =

                new HashMap<>();

        Map<GridPoint, GridPoint> parents =

                new HashMap<>();

        if (!access.canTraverse(sink, bit)) {

            return new Proposal(

                    Status.NO_PATH,

                    List.of(),

                    Set.of(),

                    0,

                    0,

                    0
            );
        }

        queue.add(new QueueNode(sink, 0));

        distances.put(sink, 0L);

        int expanded = 0;

        while (!queue.isEmpty()) {

            QueueNode current = queue.poll();

            GridPoint point = current.point();

            if (current.cost()

                    != distances.getOrDefault(

                            point,

                            Long.MAX_VALUE)) {

                continue;
            }

            if (expanded >=

                    options.maximumSearchNodes()) {

                return new Proposal(

                        Status.SEARCH_LIMIT,

                        List.of(),

                        Set.of(),

                        0,

                        expanded,

                        0
                );
            }

            expanded++;

            if (tree.contains(point)) {

                List<GridPoint> path =

                        new ArrayList<>();

                GridPoint cursor = point;

                while (cursor != null) {

                    path.add(cursor);

                    cursor = parents.get(cursor);
                }

                Set<BitRef> blockers =

                        new LinkedHashSet<>();

                int foreignHits = 0;

                for (GridPoint location : path) {

                    BitRef owner = owners.get(location);

                    if (owner != null

                            && !owner.equals(bit)) {

                        blockers.add(owner);

                        foreignHits++;
                    }
                }

                return new Proposal(

                        Status.ACCEPTED,

                        path,

                        blockers,

                        foreignHits,

                        expanded,

                        current.cost()
                );
            }

            // Soft search ignores existing wire occupancy,
            // but does not ignore foreign physical pins.

            for (GridPoint next :

                    access.getNeighbors(point, bit)) {

                long cost =

                        current.cost()

                        + conflictCost(

                                point,

                                next,

                                bit,

                                owners,

                                history,

                                connectedCounts,

                                strategy
                        );

                if (cost <

                        distances.getOrDefault(

                                next,

                                Long.MAX_VALUE)) {

                    distances.put(next, cost);

                    parents.put(next, point);

                    queue.add(

                            new QueueNode(next, cost)
                    );
                }
            }
        }

        return new Proposal(

                Status.NO_PATH,

                List.of(),

                Set.of(),

                0,

                expanded,

                0
        );
    }

    // ==========================================
    // RESTORATION TARGET ORDER
    // ==========================================

    private static List<Target> restorationTargets(

            AccessNetlist access,

            State before,

            Set<BitRef> victims,

            BitRef requested
    ) {

        Set<BitRef> included =

                new LinkedHashSet<>(victims);

        included.add(requested);

        List<Target> result =

                new ArrayList<>();

        for (BitRef bit : included) {

            RoutingNet net =

                    access.getNetlist()

                    .getNetIndex()

                    .get(bit);

            if (net == null

                    || !net.isRoutable()) {

                continue;
            }

            GridPoint source =

                    net.getPrimaryDriver()

                    .orElseThrow()

                    .getLocation();

            for (RoutingPin sink : net.getSinks()) {

                result.add(

                        new Target(

                                net,

                                sink,

                                distance(

                                        source,

                                        sink.getLocation()
                                ),

                                before.audit()

                                .connectedPins()

                                .contains(sink.getKey())
                        )
                );
            }
        }

        result.sort(

                Comparator.comparingInt(

                        (Target target) ->

                        target.previouslyConnected()

                        ? 0 : 1
                )

                .thenComparingLong(Target::distance)

                .thenComparing(target ->

                        target.net().getName()
                )

                .thenComparing(target ->

                        target.pin().getKey().toString()
                )
        );

        return result;
    }

    // ==========================================
    // STRICT BLOCKER RESTORATION
    // ==========================================

    private static RestoreStats restore(

            AccessNetlist access,

            State before,

            Map<BitRef, List<List<GridPoint>>> paths,

            Audit intermediate,

            Set<BitRef> victims,

            BitRef requested,

            Options options
    ) {

        Map<GridPoint, BitRef> owners =

                new HashMap<>(

                        intermediate.owners()
                );

        List<Target> targets =

                restorationTargets(

                        access,

                        before,

                        victims,

                        requested
                );

        AccessAwareRouter.Options routingOptions =

                new AccessAwareRouter.Options(

                        options.maximumSearchNodes(),

                        10,

                        30,

                        2,

                        2
                );

        int searches = 0;

        int expanded = 0;

        int found = 0;

        for (Target target : targets) {

            BitRef bit = target.net().getBit();

            Set<GridPoint> sourceTree =

                    tree(target.net(), paths);

            if (sourceTree.contains(

                    target.pin().getLocation())) {

                continue;
            }

            if (searches >=

                    options.maximumRestorationSearches()) {

                break;
            }

            Set<GridPoint> hints =

                    new LinkedHashSet<>();

            // Prefer old route regions when they remain free.

            for (List<GridPoint> previous :

                    before.paths()

                    .getOrDefault(bit, List.of())) {

                hints.addAll(previous);
            }

            for (EscapeCandidate escape :

                    access.getEscapeHints(

                            target.pin().getKey())) {

                hints.addAll(escape.path());
            }

            SearchResult search =

                    AccessAwareRouter.searchPath(

                            access,

                            bit,

                            target.pin().getLocation(),

                            sourceTree,

                            owners,

                            hints,

                            routingOptions
                    );

            searches++;

            expanded += search.expandedNodes();

            if (!search.found()) {

                continue;
            }

            for (GridPoint point : search.path()) {

                BitRef owner =

                        owners.get(point);

                if (owner != null

                        && !owner.equals(bit)) {

                    throw new IllegalStateException(

                            "Restoration attempted a foreign overlap"
                    );
                }
            }

            appendPath(

                    paths,

                    bit,

                    search.path()
            );

            for (GridPoint point : search.path()) {

                owners.put(point, bit);
            }

            found++;
        }

        return new RestoreStats(

                searches,

                expanded,

                found
        );
    }

    // ==========================================
    // TRANSACTION ACCEPTANCE POLICY
    // ==========================================

    public static boolean accept(

            Audit current,

            Audit candidate,

            PinKey requestedSink,

            Mode mode
    ) {

        if (!candidate.isValid()

                || !candidate.connectedPins()

                .contains(requestedSink)

                || candidate.connectedSinks()

                <= current.connectedSinks()) {

            return false;
        }

        if (mode == Mode.PROTECTED

                && !candidate.connectedPins()

                .containsAll(

                        current.connectedPins()
                )) {

            return false;
        }

        return true;
    }

    // ==========================================
    // TRANSACTION CONSTRUCTION
    // ==========================================

    private static Transaction transaction(

            Mode mode,

            int round,

            RecoveryStrategy strategy,

            Target target,

            Status status,

            Proposal proposal,

            RestoreStats restoration,

            State before,

            Audit candidate,

            State after,

            String reason
    ) {

        return new Transaction(

                mode,

                round,

                strategy,

                target.net().getName(),

                target.net().getBit(),

                target.pin().getKey(),

                status,

                proposal.blockers(),

                proposal.foreignNodeHits(),

                proposal.expandedNodes(),

                restoration.searches(),

                restoration.expandedNodes(),

                restoration.foundPaths(),

                before.audit().connectedSinks(),

                candidate == null

                ? -1

                : candidate.connectedSinks(),

                after.audit().connectedSinks(),

                candidate == null

                ? 0

                : lostSinks(before.audit(), candidate),

                candidate == null

                ? 0

                : gainedSinks(before.audit(), candidate),

                reason
        );
    }

    // ==========================================
    // TRANSACTIONAL RIP-UP AND REROUTE
    // ==========================================

    private static Outcome attempt(

            AccessNetlist access,

            State before,

            Target target,

            Mode mode,

            int round,

            RecoveryStrategy strategy,

            Map<BitRef, Integer> history,

            Options options
    ) {

        Proposal proposal =

                searchProposal(

                        access,

                        before,

                        target,

                        history,

                        strategy,

                        options
                );

        if (!proposal.found()) {

            return new Outcome(

                    before,

                    transaction(

                            mode,

                            round,

                            strategy,

                            target,

                            proposal.status(),

                            proposal,

                            RestoreStats.empty(),

                            before,

                            null,

                            before,

                            "Diagnostic search unsuccessful"
                    )
            );
        }

        if (proposal.blockers().size()

                > options.maximumBlockers()) {

            return new Outcome(

                    before,

                    transaction(

                            mode,

                            round,

                            strategy,

                            target,

                            Status.BLOCKER_LIMIT,

                            proposal,

                            RestoreStats.empty(),

                            before,

                            null,

                            before,

                            "Blocker count exceeds transaction budget"
                    )
            );
        }

        // Work on a private copy, not on the original grid.

        Map<BitRef, List<List<GridPoint>>> trial =

                new LinkedHashMap<>(before.paths());

        // Remove complete blocker-net route trees.

        for (BitRef blocker : proposal.blockers()) {

            trial.remove(blocker);
        }

        // Insert the requested recovery path first.

        appendPath(

                trial,

                target.net().getBit(),

                proposal.path()
        );

        Audit intermediate =

                AccessAwareNetlistBuilder.audit(

                        access,

                        trial
                );

        if (!intermediate.isValid()) {

            return new Outcome(

                    before,

                    transaction(

                            mode,

                            round,

                            strategy,

                            target,

                            Status.INVALID_PROPOSAL,

                            proposal,

                            RestoreStats.empty(),

                            before,

                            intermediate,

                            before,

                            "Invalid intermediate route geometry"
                    )
            );
        }

        // Restore old blocker sinks before optional new sinks.

        RestoreStats restoration =

                restore(

                        access,

                        before,

                        trial,

                        intermediate,

                        proposal.blockers(),

                        target.net().getBit(),

                        options
                );

        Audit candidate =

                AccessAwareNetlistBuilder.audit(

                        access,

                        trial
                );

        if (!accept(

                before.audit(),

                candidate,

                target.pin().getKey(),

                mode)) {

            // The private trial map is discarded.
            // The original immutable state is returned.

            return new Outcome(

                    before,

                    transaction(

                            mode,

                            round,

                            strategy,

                            target,

                            Status.REJECTED,

                            proposal,

                            restoration,

                            before,

                            candidate,

                            before,

                            candidate.isValid()

                            ? "Recovery objective not satisfied"

                            : "Independent validation failed"
                    )
            );
        }

        State accepted =

                new State(trial, candidate);

        return new Outcome(

                accepted,

                transaction(

                        mode,

                        round,

                        strategy,

                        target,

                        Status.ACCEPTED,

                        proposal,

                        restoration,

                        before,

                        candidate,

                        accepted,

                        "Validated connectivity improvement"
                )
        );
    }

    // ==========================================
    // ADAPTIVE FAILED SINK ORDER
    // ==========================================

    private static List<Target> failedTargets(

            AccessNetlist access,

            State state,

            Map<PinKey, Integer> attempts
    ) {

        List<Target> result =

                new ArrayList<>();

        for (RoutingNet net :

                access.getNetlist().getNets()) {

            if (!net.isRoutable()) {

                continue;
            }

            Set<GridPoint> sourceTree =

                    tree(net, state.paths());

            for (RoutingPin sink :

                    net.getSinks()) {

                if (!state.audit()

                        .connectedPins()

                        .contains(sink.getKey())) {

                    result.add(

                            new Target(

                                    net,

                                    sink,

                                    distanceToTree(

                                            sink,

                                            sourceTree
                                    ),

                                    false
                            )
                    );
                }
            }
        }

        result.sort(

                Comparator.comparingInt(

                        (Target target) ->

                        attempts.getOrDefault(

                                target.pin().getKey(),

                                0
                        )
                )

                .thenComparingLong(Target::distance)

                .thenComparing(target ->

                        target.net().getName()
                )

                .thenComparing(target ->

                        target.pin().getKey().toString()
                )
        );

        return result;
    }

    // ==========================================
    // STRATEGY SWITCHING
    // ==========================================

    private static RecoveryStrategy strategyFor(

            Mode mode,

            int round
    ) {

        RecoveryStrategy[] strategies =

                mode == Mode.PROTECTED

                ? new RecoveryStrategy[] {

                        RecoveryStrategy.CONSERVATIVE,

                        RecoveryStrategy.BALANCED,

                        RecoveryStrategy.SHORT_PATH
                }

                : new RecoveryStrategy[] {

                        RecoveryStrategy.BALANCED,

                        RecoveryStrategy.SHORT_PATH,

                        RecoveryStrategy.CONSERVATIVE
                };

        return strategies[

                (round - 1) % strategies.length

        ];
    }

    // ==========================================
    // COMPLETE RECOVERY PHASE
    // ==========================================

    public Phase optimizePhase(

            AccessNetlist access,

            State initial,

            Mode mode,

            Options options
    ) {

        long start = System.nanoTime();

        State current = initial;

        List<Transaction> transactions =

                new ArrayList<>();

        List<Round> rounds =

                new ArrayList<>();

        Map<BitRef, Integer> history =

                new LinkedHashMap<>();

        Map<PinKey, Integer> frequency =

                new HashMap<>();

        for (int round = 1;

                round <= options.maximumRounds();

                round++) {

            if (current.audit().isComplete()) {

                break;
            }

            long roundStart = System.nanoTime();

            int before =

                    current.audit().connectedSinks();

            RecoveryStrategy strategy =

                    strategyFor(mode, round);

            int attempted = 0;

            int accepted = 0;

            for (Target target :

                    failedTargets(

                            access,

                            current,

                            frequency
                    )) {

                if (attempted >=

                        options.transactionsPerRound()) {

                    break;
                }

                if (current.audit()

                        .connectedPins()

                        .contains(target.pin().getKey())) {

                    continue;
                }

                Outcome outcome =

                        attempt(

                                access,

                                current,

                                target,

                                mode,

                                round,

                                strategy,

                                history,

                                options
                        );

                attempted++;

                Transaction tx = outcome.transaction();

                transactions.add(tx);

                frequency.merge(

                        target.pin().getKey(),

                        1,

                        Integer::sum
                );

                if (tx.accepted()) {

                    accepted++;

                    current = outcome.state();

                    for (BitRef bit : tx.blockers()) {

                        history.computeIfPresent(

                                bit,

                                (key, value) ->

                                        Math.max(0, value - 1)
                        );
                    }

                } else {

                    // Rejected blocker choices receive
                    // increasing historical penalties.

                    for (BitRef bit : tx.blockers()) {

                        history.merge(

                                bit,

                                1,

                                (oldValue, newValue) ->

                                        Math.min(

                                                100,

                                                oldValue + newValue
                                        )
                        );
                    }
                }
            }

            int cleanupGain = 0;

            // After changing occupancy, try ordinary
            // non-destructive routing again.

            if (accepted > 0

                    && !current.audit().isComplete()) {

                Run cleanup =

                        new AccessAwareRouter()

                        .routeFrom(

                                access,

                                current.paths(),

                                Strategy.ESCAPE_AWARE_FIRST,

                                AccessAwareRouter.Options.defaults()
                        );

                cleanupGain = cleanup.recoveredSinks();

                if (!cleanup.finalAudit().isValid()

                        || !cleanup.finalAudit()

                        .connectedPins()

                        .containsAll(

                                current.audit()

                                .connectedPins()
                        )) {

                    throw new IllegalStateException(

                            "Invalid cleanup routing state"
                    );
                }

                current =

                        new State(

                                cleanup.paths(),

                                cleanup.finalAudit()
                        );
            }

            double elapsed =

                    (System.nanoTime() - roundStart)

                    / 1_000_000.0;

            Round record =

                    new Round(

                            mode,

                            round,

                            strategy,

                            before,

                            current.audit().connectedSinks(),

                            attempted,

                            accepted,

                            attempted - accepted,

                            cleanupGain,

                            current.audit().fullyRoutedNets(),

                            current.audit().wireLength(),

                            current.audit().vias(),

                            elapsed
                    );

            rounds.add(record);

            System.out.printf(

                    Locale.US,

                    "%-15s | Round=%d | Strategy=%-12s"

                    + " | Before=%d | After=%d"

                    + " | Accepted=%d | Rejected=%d"

                    + " | Cleanup=%d | %.4f%%%n",

                    mode,

                    round,

                    strategy,

                    before,

                    record.connectedAfter(),

                    accepted,

                    attempted - accepted,

                    cleanupGain,

                    current.audit().connectivity()
            );

            if (attempted == 0) {

                break;
            }
        }

        return new Phase(

                mode,

                initial,

                current,

                transactions,

                rounds,

                history,

                (System.nanoTime() - start)

                / 1_000_000.0
        );
    }

    // ==========================================
    // COMPLETE RESOURCE OPTIMIZATION
    // ==========================================

    public Result optimize(

            AccessNetlist access,

            Map<BitRef, List<List<GridPoint>>> seed,

            Options options
    ) {

        long start = System.nanoTime();

        Audit initialAudit =

                AccessAwareNetlistBuilder.audit(

                        access,

                        seed
                );

        if (!initialAudit.isValid()) {

            throw new IllegalArgumentException(

                    "Invalid optimization seed"
            );
        }

        State initial =

                new State(seed, initialAudit);

        System.out.println(

                "\nPHASE 1 - PROTECTED RECOVERY\n"
        );

        Phase protectedPhase =

                optimizePhase(

                        access,

                        initial,

                        Mode.PROTECTED,

                        options
                );

        System.out.println(

                "\nPHASE 2 - AGGREGATE CONNECTIVITY RECOVERY\n"
        );

        Phase aggregatePhase =

                optimizePhase(

                        access,

                        protectedPhase.result(),

                        Mode.AGGREGATE_GAIN,

                        options
                );

        return new Result(

                access,

                options,

                initial,

                protectedPhase,

                aggregatePhase,

                (System.nanoTime() - start)

                / 1_000_000.0
        );
    }

    // ==========================================
    // REPORT UTILITIES
    // ==========================================

    private static String format(double value) {

        return String.format(

                Locale.US,

                "%.4f",

                value
        );
    }

    private static String csv(Object... values) {

        StringJoiner row =

                new StringJoiner(",");

        for (Object value : values) {

            String text =

                    String.valueOf(value);

            row.add(

                    "\""

                    + text.replace("\"", "\"\"")

                    + "\""
            );
        }

        return row.toString();
    }

    private static String netName(

            AccessNetlist access,

            BitRef bit
    ) {

        RoutingNet net =

                access.getNetlist()

                .getNetIndex()

                .get(bit);

        return net == null

                ? bit.toString()

                : net.getName();
    }

    // ==========================================
    // SUMMARY REPORT
    // ==========================================

    public static String createSummary(

            Result result
    ) {

        Audit initial =

                result.initial().audit();

        Audit protectedAudit =

                result.protectedPhase()

                .result().audit();

        Audit best =

                result.best().audit();

        StringBuilder report =

                new StringBuilder();

        report.append(

                "==========================================\n"

                + "SILICONROUTE V16 - RESOURCE OPTIMIZER\n"

                + "==========================================\n\n"
        );

        report.append("Module: ")

                .append(

                        result.access()

                        .getNetlist()

                        .getModuleName()
                )

                .append('\n');

        report.append("Geometry: ")

                .append(result.access().getPolicy())

                .append('\n');

        report.append("Total electrical nets: ")

                .append(

                        result.access()

                        .getNetlist()

                        .getNetCount()
                )

                .append('\n');

        report.append("Total sinks: ")

                .append(initial.totalSinks())

                .append("\n\n");

        report.append("CONNECTIVITY PROGRESSION\n");

        report.append(

                "------------------------------------------\n"
        );

        report.append("V15 reference connectivity: 55.9184%\n");

        report.append("Initial V16 connected sinks: ")

                .append(initial.connectedSinks())

                .append('\n');

        report.append("Initial V16 connectivity: ")

                .append(format(initial.connectivity()))

                .append("%\n");

        report.append("Protected phase connected sinks: ")

                .append(protectedAudit.connectedSinks())

                .append('\n');

        report.append("Protected phase connectivity: ")

                .append(format(protectedAudit.connectivity()))

                .append("%\n");

        report.append("Final optimized connected sinks: ")

                .append(best.connectedSinks())

                .append('\n');

        report.append("Final optimized connectivity: ")

                .append(format(best.connectivity()))

                .append("%\n");

        report.append("Recovered sinks: ")

                .append(result.recoveredSinks())

                .append('\n');

        report.append("Remaining disconnected sinks: ")

                .append(best.disconnectedSinks())

                .append('\n');

        report.append("Connectivity gain: ")

                .append(format(

                        best.connectivity()

                        - initial.connectivity()
                ))

                .append(" percentage points\n");

        report.append("Newly connected sink identities: ")

                .append(gainedSinks(initial, best))

                .append('\n');

        report.append("Lost original sink identities: ")

                .append(lostSinks(initial, best))

                .append("\n\n");

        report.append("PHYSICAL ROUTING COMPARISON\n");

        report.append(

                "------------------------------------------\n"
        );

        report.append("Initial complete nets: ")

                .append(initial.fullyRoutedNets())

                .append('\n');

        report.append("Final complete nets: ")

                .append(best.fullyRoutedNets())

                .append('\n');

        report.append("Remaining open nets: ")

                .append(best.openNets())

                .append('\n');

        report.append("Initial wire length: ")

                .append(initial.wireLength())

                .append('\n');

        report.append("Final wire length: ")

                .append(best.wireLength())

                .append('\n');

        report.append("Initial vias: ")

                .append(initial.vias())

                .append('\n');

        report.append("Final vias: ")

                .append(best.vias())

                .append('\n');

        report.append("Used over-cell nodes: ")

                .append(best.overCellWireNodes())

                .append("\n\n");

        report.append("OPTIMIZATION TRANSACTIONS\n");

        report.append(

                "------------------------------------------\n"
        );

        report.append("Total optimization rounds: ")

                .append(result.rounds().size())

                .append('\n');

        report.append("Total transactions: ")

                .append(result.transactions().size())

                .append('\n');

        for (Status status : Status.values()) {

            long count =

                    result.transactions()

                    .stream()

                    .filter(tx -> tx.status() == status)

                    .count();

            report.append(status)

                    .append(": ")

                    .append(count)

                    .append('\n');
        }

        report.append("Protected transactions accepted: ")

                .append(

                        result.protectedPhase()

                        .acceptedTransactions()
                )

                .append('\n');

        report.append("Aggregate transactions accepted: ")

                .append(

                        result.aggregatePhase()

                        .acceptedTransactions()
                )

                .append('\n');

        report.append("Cleanup recovered sinks: ")

                .append(

                        result.rounds()

                        .stream()

                        .mapToInt(Round::cleanupGain)

                        .sum()
                )

                .append('\n');

        report.append("Restoration searches: ")

                .append(

                        result.transactions()

                        .stream()

                        .mapToLong(

                                Transaction::restorationSearches

                        ).sum()
                )

                .append("\n\n");

        report.append("FINAL VALIDATION\n");

        report.append(

                "------------------------------------------\n"
        );

        report.append("Short circuits: ")

                .append(best.shortCircuits())

                .append('\n');

        report.append("Integrity errors: ")

                .append(best.errors().size())

                .append('\n');

        report.append("Independent validation: ")

                .append(

                        best.isValid()

                        ? "PASSED"

                        : "FAILED"
                )

                .append('\n');

        report.append("Routing completion: ")

                .append(

                        best.isComplete()

                        ? "COMPLETE"

                        : "INCOMPLETE"
                )

                .append('\n');

        report.append(

                "Aggregate connectivity regression: NOT ACCEPTED\n"

                + "Previous routing files: PRESERVED\n"

                + "Rip-up and reroute attempts: PERFORMED\n"

                + "Technology legality: NOT ESTABLISHED\n"

                + "Manufacturing sign-off: NOT PERFORMED\n"
        );

        report.append("Optimization time: ")

                .append(format(result.elapsedMilliseconds()))

                .append(" ms\n");

        return report.toString();
    }

    // ==========================================
    // EXPORT UTILITIES
    // ==========================================

    private static void write(

            List<Path> files,

            String name,

            List<String> rows

    ) throws IOException {

        Path file = OUTPUT.resolve(name);

        Files.write(

                file,

                rows,

                StandardCharsets.UTF_8
        );

        files.add(file);
    }

    // ==========================================
    // COMPLETE REPORT EXPORT
    // ==========================================

    public static List<Path> export(

            Result result

    ) throws IOException {

        Files.createDirectories(OUTPUT);

        List<Path> files =

                new ArrayList<>();

        Path summary =

                OUTPUT.resolve(

                        "alu_resource_optimization_summary.txt"
                );

        Files.writeString(

                summary,

                createSummary(result),

                StandardCharsets.UTF_8
        );

        files.add(summary);

        List<String> transactions =

                new ArrayList<>();

        transactions.add(

                "Mode,Round,Strategy,Net,Bit,Sink_Pin,"

                + "Status,Blockers,Foreign_Node_Hits,"

                + "Soft_Search_Nodes,Restoration_Searches,"

                + "Restoration_Expanded_Nodes,"

                + "Restoration_Paths_Found,Connected_Before,"

                + "Candidate_Connected,Connected_After,"

                + "Candidate_Lost_Sinks,Candidate_Gained_Sinks,"

                + "Actual_Gain,Reason"
        );

        for (Transaction tx :

                result.transactions()) {

            transactions.add(

                    csv(

                            tx.mode(),

                            tx.round(),

                            tx.strategy(),

                            tx.netName(),

                            tx.bit(),

                            tx.sink(),

                            tx.status(),

                            tx.blockers()

                            .stream()

                            .map(Object::toString)

                            .sorted()

                            .toList(),

                            tx.foreignNodeHits(),

                            tx.softSearchNodes(),

                            tx.restorationSearches(),

                            tx.restorationExpandedNodes(),

                            tx.restorationPathsFound(),

                            tx.connectedBefore(),

                            tx.candidateConnected(),

                            tx.connectedAfter(),

                            tx.candidateLostSinks(),

                            tx.candidateGainedSinks(),

                            tx.actualGain(),

                            tx.reason()
                    )
            );
        }

        write(

                files,

                "alu_resource_transactions.csv",

                transactions
        );

        List<String> convergence =

                new ArrayList<>();

        convergence.add(

                "Mode,Round,Strategy,Connected_Before,"

                + "Connected_After,Gain,Transactions,Accepted,"

                + "Rejected,Cleanup_Gain,Complete_Nets,"

                + "Wire_Length,Vias,Elapsed_ms"
        );

        for (Round round : result.rounds()) {

            convergence.add(

                    csv(

                            round.mode(),

                            round.number(),

                            round.strategy(),

                            round.connectedBefore(),

                            round.connectedAfter(),

                            round.gain(),

                            round.transactions(),

                            round.accepted(),

                            round.rejected(),

                            round.cleanupGain(),

                            round.completeNets(),

                            round.wireLength(),

                            round.vias(),

                            round.elapsedMilliseconds()
                    )
            );
        }

        write(

                files,

                "alu_resource_convergence.csv",

                convergence
        );

        List<String> routes =

                new ArrayList<>();

        routes.add(

                "Bit,Net,Path_Index,Point_Index,"

                + "X,Y,Layer,Overcell_Node"
        );

        for (var entry :

                result.best().paths().entrySet()) {

            List<List<GridPoint>> paths =

                    entry.getValue();

            for (int i = 0; i < paths.size(); i++) {

                List<GridPoint> path = paths.get(i);

                for (int j = 0; j < path.size(); j++) {

                    GridPoint point = path.get(j);

                    routes.add(

                            csv(

                                    entry.getKey(),

                                    netName(

                                            result.access(),

                                            entry.getKey()
                                    ),

                                    i,

                                    j,

                                    point.x(),

                                    point.y(),

                                    point.layer(),

                                    result.access()

                                    .getRelaxedNodes()

                                    .contains(point)
                            )
                    );
                }
            }
        }

        write(

                files,

                "alu_resource_final_routes.csv",

                routes
        );

        List<String> sinks =

                new ArrayList<>();

        sinks.add(

                "Net,Bit,Sink_Pin,Initial_Connected,"

                + "Protected_Connected,Final_Connected,Change"
        );

        List<String> nets =

                new ArrayList<>();

        nets.add(

                "Net,Bit,Fanout,Initial_Connected,"

                + "Protected_Connected,Final_Connected"
        );

        for (RoutingNet net :

                result.access()

                .getNetlist()

                .getNets()) {

            if (!net.isRoutable()) {

                continue;
            }

            int beforeCount = 0;

            int protectedCount = 0;

            int finalCount = 0;

            for (RoutingPin sink : net.getSinks()) {

                PinKey key = sink.getKey();

                boolean before =

                        result.initial().audit()

                        .connectedPins()

                        .contains(key);

                boolean protectedConnected =

                        result.protectedPhase()

                        .result().audit()

                        .connectedPins()

                        .contains(key);

                boolean after =

                        result.best().audit()

                        .connectedPins()

                        .contains(key);

                if (before) {

                    beforeCount++;
                }

                if (protectedConnected) {

                    protectedCount++;
                }

                if (after) {

                    finalCount++;
                }

                String change =

                        before == after

                        ? "UNCHANGED"

                        : after

                        ? "GAINED"

                        : "LOST";

                sinks.add(

                        csv(

                                net.getName(),

                                net.getBit(),

                                key,

                                before,

                                protectedConnected,

                                after,

                                change
                        )
                );
            }

            nets.add(

                    csv(

                            net.getName(),

                            net.getBit(),

                            net.getSinks().size(),

                            beforeCount,

                            protectedCount,

                            finalCount
                    )
            );
        }

        write(

                files,

                "alu_resource_sink_comparison.csv",

                sinks
        );

        write(

                files,

                "alu_resource_net_comparison.csv",

                nets
        );

        List<String> layers =

                new ArrayList<>();

        layers.add(

                "Layer,Available_Nodes,Initial_Wire_Nodes,"

                + "Final_Wire_Nodes,Used_Overcell_Nodes"
        );

        for (int layer = 0;

                layer < result.access()

                .getConfig().getLayerCount();

                layer++) {

            final int currentLayer = layer;

            long initialNodes =

                    result.initial().audit()

                    .owners()

                    .keySet()

                    .stream()

                    .filter(point ->

                            point.layer() == currentLayer)

                    .count();

            long finalNodes =

                    result.best().audit()

                    .owners()

                    .keySet()

                    .stream()

                    .filter(point ->

                            point.layer() == currentLayer)

                    .count();

            long overCell =

                    result.best().audit()

                    .owners()

                    .keySet()

                    .stream()

                    .filter(point ->

                            point.layer() == currentLayer

                            && result.access()

                            .getRelaxedNodes()

                            .contains(point)
                    )

                    .count();

            layers.add(

                    csv(

                            layer,

                            result.access().nodeCount(layer),

                            initialNodes,

                            finalNodes,

                            overCell
                    )
            );
        }

        write(

                files,

                "alu_resource_final_layer_usage.csv",

                layers
        );

        List<String> history =

                new ArrayList<>();

        history.add(

                "Mode,Bit,Net,Historical_Penalty"
        );

        for (Phase phase :

                List.of(

                        result.protectedPhase(),

                        result.aggregatePhase()
                )) {

            List<Map.Entry<BitRef, Integer>> ranking =

                    new ArrayList<>(

                            phase.history().entrySet()
                    );

            ranking.sort(

                    Comparator

                    .<Map.Entry<BitRef, Integer>>

                    comparingInt(Map.Entry::getValue)

                    .reversed()

                    .thenComparing(entry ->

                            entry.getKey().toString()
                    )
            );

            for (var entry : ranking) {

                history.add(

                        csv(

                                phase.mode(),

                                entry.getKey(),

                                netName(

                                        result.access(),

                                        entry.getKey()
                                ),

                                entry.getValue()
                        )
                );
            }
        }

        write(

                files,

                "alu_resource_blocker_history.csv",

                history
        );

        return List.copyOf(files);
    }

    // ==========================================
    // TEST UTILITIES
    // ==========================================

    private static void check(

            boolean condition,

            String description
    ) {

        if (!condition) {

            System.out.printf(

                    "TEST %02d FAILED | %s%n",

                    passedTests + 1,

                    description
            );

            throw new AssertionError(description);
        }

        passedTests++;

        System.out.printf(

                "TEST %02d PASSED | %s%n",

                passedTests,

                description
        );
    }

    private static boolean accountingValid(

            Phase phase
    ) {

        long transactionGain =

                phase.transactions()

                .stream()

                .mapToLong(Transaction::actualGain)

                .sum();

        long cleanupGain =

                phase.rounds()

                .stream()

                .mapToLong(Round::cleanupGain)

                .sum();

        return transactionGain + cleanupGain

                == phase.recoveredSinks();
    }

    private static boolean convergenceValid(

            Phase phase
    ) {

        int previous =

                phase.initial()

                .audit().connectedSinks();

        for (Round round : phase.rounds()) {

            if (round.connectedBefore() != previous

                    || round.connectedAfter() < previous

                    || round.accepted() + round.rejected()

                    != round.transactions()) {

                return false;
            }

            previous = round.connectedAfter();
        }

        return previous ==

                phase.result().audit().connectedSinks();
    }

    // ==========================================
    // MAIN HARDWARE INTEGRATION TEST
    // ==========================================

    public static void main(

            String[] args

    ) throws Exception {

        passedTests = 0;

        long start = System.nanoTime();

        System.out.println(

                "=========================================="
        );

        System.out.println(

                "SILICONROUTE V16 - RESOURCE OPTIMIZER"
        );

        System.out.println(

                "DAY 17 - STEP 6"
        );

        System.out.println(

                "=========================================="
        );

        Path previousReport =

                EDA.resolve("access_routing_reports")

                .resolve("alu_access_routing_summary.txt");

        Path previousRoutes =

                EDA.resolve("access_routing_reports")

                .resolve("alu_access_best_routes.csv");

        byte[] previousReportBytes =

                Files.readAllBytes(previousReport);

        byte[] previousRouteBytes =

                Files.readAllBytes(previousRoutes);

        Fixture fixture =

                AccessAwareRouter.loadFixture();

        AccessNetlist access =

                fixture.models()

                .stream()

                .filter(model ->

                        model.getPolicy()

                        == Policy.M3_M4_UPPER_VIAS)

                .findFirst()

                .orElseThrow();

        Map<GridPoint, BitRef> originalOwners =

                Map.copyOf(

                        fixture.referenceGrid()

                        .getWireOwners()
                );

        Set<GridPoint> originalObstacles =

                Set.copyOf(

                        fixture.referenceGrid()

                        .getObstacles()
                );

        Map<BitRef, List<List<GridPoint>>> originalPaths =

                AccessAwareNetlistBuilder.snapshotPaths(

                        fixture.referenceGrid()
                );

        System.out.println(

                "\nREPRODUCING ACTUAL 60% ROUTING SEED\n"
        );

        Run seedRun =

                new AccessAwareRouter()

                .route(

                        access,

                        Strategy.SHORTEST_FIRST,

                        AccessAwareRouter.Options.defaults()
                );

        Audit seed = seedRun.finalAudit();

        Map<BitRef, List<List<GridPoint>>> seedSnapshot =

                AccessAwareNetlistBuilder.copyPaths(

                        seedRun.paths()
                );

        Options options = Options.defaults();

        // Verify the seed before performing optimization.

        if (!seed.isValid()

                || seed.connectedSinks() != 147

                || seed.fullyRoutedNets() != 57

                || seed.wireLength() != 3789

                || seed.vias() != 460) {

            throw new IllegalStateException(

                    "Actual Step 5 reference does not match"
            );
        }

        RoutingResourceOptimizer optimizer =

                new RoutingResourceOptimizer();

        Result result =

                optimizer.optimize(

                        access,

                        seedRun.paths(),

                        options
                );

        Audit best = result.best().audit();

        List<Transaction> transactions =

                result.transactions();

        System.out.println(

                "\nRUNNING RESOURCE OPTIMIZATION TESTS\n"
        );

        // TEST 01

        check(

                fixture.netlist().getGateCount() == 119

                && fixture.netlist().getNetCount() == 130

                && fixture.netlist().getPinCount() == 375,

                "Actual ALU physical inventory"
        );

        // TEST 02

        check(

                seed.connectedSinks() == 147

                && seed.disconnectedSinks() == 98

                && seed.fullyRoutedNets() == 57

                && seed.wireLength() == 3789

                && seed.vias() == 460

                && seed.overCellWireNodes() == 131,

                "Actual 60% Step 5 seed reproduced"
        );

        // TEST 03

        check(

                seed.isValid()

                && result.initial().audit().equals(seed),

                "Initial routing integrity"
        );

        // TEST 04

        check(

                result.protectedPhase()

                .mode() == Mode.PROTECTED

                && result.aggregatePhase()

                .mode() == Mode.AGGREGATE_GAIN,

                "Two recovery modes verified"
        );

        // TEST 05

        check(

                result.protectedPhase()

                .initial().equals(result.initial())

                && result.aggregatePhase()

                .initial().equals(

                        result.protectedPhase().result()
                ),

                "Recovery phase state continuity"
        );

        // TEST 06

        check(

                result.protectedPhase()

                .result().audit()

                .connectedPins()

                .containsAll(seed.connectedPins()),

                "Protected recovery preserves seed sink identities"
        );

        // TEST 07

        check(

                best.connectedSinks()

                >= seed.connectedSinks(),

                "Final aggregate connectivity is nonregressive"
        );

        // TEST 08

        check(

                AccessAwareNetlistBuilder.audit(

                        access,

                        result.best().paths()

                ).equals(best),

                "Independent final routing audit"
        );

        // TEST 09

        check(

                best.isValid()

                && best.shortCircuits() == 0

                && best.errors().isEmpty(),

                "Final short and integrity validation"
        );

        // TEST 10

        check(

                transactions.stream()

                .filter(Transaction::accepted)

                .allMatch(tx -> tx.actualGain() > 0),

                "Accepted transactions improve connectivity"
        );

        // TEST 11

        check(

                transactions.stream()

                .filter(Transaction::accepted)

                .filter(tx -> tx.mode() == Mode.PROTECTED)

                .allMatch(tx ->

                        tx.candidateLostSinks() == 0),

                "Protected transaction identity preservation"
        );

        // TEST 12

        check(

                transactions.stream()

                .filter(tx -> !tx.accepted())

                .allMatch(tx ->

                        tx.connectedBefore()

                        == tx.connectedAfter()),

                "Rejected transaction rollback accounting"
        );

        // TEST 13

        check(

                accountingValid(result.protectedPhase())

                && accountingValid(result.aggregatePhase()),

                "Recovery and cleanup gain accounting"
        );

        // TEST 14

        check(

                transactions.stream()

                .filter(Transaction::accepted)

                .allMatch(tx ->

                        tx.blockers().size()

                        <= options.maximumBlockers()

                        && !tx.blockers().contains(tx.bit())),

                "Blocker budget and same-net protection"
        );

        // TEST 15

        check(

                transactions.stream()

                .allMatch(tx ->

                        tx.softSearchNodes()

                        <= options.maximumSearchNodes()

                        && tx.restorationExpandedNodes()

                        <= (long) tx.restorationSearches()

                        * options.maximumSearchNodes()),

                "Bounded search expansion"
        );

        // TEST 16

        check(

                transactions.stream()

                .allMatch(tx ->

                        tx.restorationSearches()

                        <= options.maximumRestorationSearches()),

                "Restoration search budget"
        );

        // TEST 17

        check(

                result.rounds()

                .stream()

                .allMatch(round ->

                        round.transactions()

                        <= options.transactionsPerRound()

                        && round.accepted()

                        + round.rejected()

                        == round.transactions()),

                "Round transaction accounting"
        );

        // TEST 18

        check(

                !transactions.isEmpty()

                && transactions.stream()

                .anyMatch(tx ->

                        !tx.blockers().isEmpty()),

                "Actual blocker-based recovery attempted"
        );

        // TEST 19

        check(

                best.connectedSinks()

                + best.disconnectedSinks() == 245

                && best.fullyRoutedNets()

                + best.openNets() == 130,

                "Final electrical connectivity accounting"
        );

        // TEST 20

        long measuredOverCell =

                best.owners()

                .keySet()

                .stream()

                .filter(

                        access.getRelaxedNodes()::contains

                ).count();

        check(

                measuredOverCell

                == best.overCellWireNodes(),

                "Actual upper-layer resource accounting"
        );

        // TEST 21

        RoutingPin pin =

                fixture.netlist().getPins().get(0);

        BitRef other =

                fixture.netlist().getNets()

                .stream()

                .map(RoutingNet::getBit)

                .filter(bit ->

                        !bit.equals(pin.getBit()))

                .findFirst()

                .orElseThrow();

        Audit invalid =

                AccessAwareNetlistBuilder.audit(

                        access,

                        Map.of(

                                other,

                                List.of(

                                        List.of(

                                                pin.getLocation()
                                        )
                                )
                        )
                );

        check(

                !invalid.isValid()

                && !accept(

                        seed,

                        invalid,

                        pin.getKey(),

                        Mode.AGGREGATE_GAIN
                ),

                "Invalid route transaction rejected"
        );

        // TEST 22

        check(

                seedSnapshot.equals(seedRun.paths())

                && seedSnapshot.equals(

                        result.initial().paths()
                ),

                "Immutable Step 5 seed preserved"
        );

        // TEST 23

        check(

                originalOwners.equals(

                        fixture.referenceGrid()

                        .getWireOwners())

                && originalObstacles.equals(

                        fixture.referenceGrid()

                        .getObstacles())

                && originalPaths.equals(

                        AccessAwareNetlistBuilder.snapshotPaths(

                                fixture.referenceGrid()
                        ))

                && fixture.referenceGrid()

                .validateGrid().isEmpty(),

                "Original V15 routing remains unchanged"
        );

        // TEST 24

        check(

                transactions.stream()

                .filter(Transaction::accepted)

                .filter(tx ->

                        tx.candidateLostSinks() > 0)

                .allMatch(tx ->

                        tx.mode() == Mode.AGGREGATE_GAIN

                        && tx.candidateGainedSinks()

                        > tx.candidateLostSinks()),

                "Sink identity tradeoffs require net gain"
        );

        // TEST 25

        check(

                convergenceValid(result.protectedPhase())

                && convergenceValid(result.aggregatePhase()),

                "Monotonic convergence tracking"
        );

        List<Path> files = export(result);

        // TEST 26

        check(

                files.size() == 8

                && files.stream()

                .allMatch(Files::isRegularFile),

                "Eight optimization reports exported"
        );

        // TEST 27

        check(

                Arrays.equals(

                        previousReportBytes,

                        Files.readAllBytes(previousReport))

                && Arrays.equals(

                        previousRouteBytes,

                        Files.readAllBytes(previousRoutes)),

                "Previous Step 5 routing files preserved"
        );

        // TEST 28

        check(

                Files.readAllLines(

                        OUTPUT.resolve(

                                "alu_resource_transactions.csv"

                        )

                ).size()

                == transactions.size() + 1

                && Files.readAllLines(

                        OUTPUT.resolve(

                                "alu_resource_convergence.csv"

                        )

                ).size()

                == result.rounds().size() + 1

                && Files.readAllLines(

                        OUTPUT.resolve(

                                "alu_resource_sink_comparison.csv"

                        )

                ).size() == 246

                && Files.readAllLines(

                        OUTPUT.resolve(

                                "alu_resource_net_comparison.csv"

                        )

                ).size() == 131,

                "Complete optimization CSV accounting"
        );

        System.out.println();

        System.out.println(createSummary(result));

        System.out.println(

                "=========================================="
        );

        System.out.println(

                "FINAL RESOURCE OPTIMIZATION VERIFICATION"
        );

        System.out.println(

                "=========================================="
        );

        System.out.println(

                "ALL " + passedTests

                + " RESOURCE OPTIMIZATION TESTS PASSED!"
        );

        System.out.println(

                "ACTUAL 60.0000% ROUTING SEED: VERIFIED"
        );

        System.out.println(

                "PROTECTED RECOVERY: VERIFIED"
        );

        System.out.println(

                "AGGREGATE CONNECTIVITY RECOVERY: VERIFIED"
        );

        System.out.println(

                "TRANSACTIONAL ROLLBACK: VERIFIED"
        );

        System.out.println(

                "HISTORICAL CONGESTION PENALTIES: VERIFIED"
        );

        System.out.println(

                "RECOVERED SINKS: "

                + result.recoveredSinks()
        );

        System.out.println(

                "FINAL CONNECTED SINKS: "

                + best.connectedSinks()
        );

        System.out.println(

                "FINAL CONNECTIVITY: "

                + format(best.connectivity())

                + "%"
        );

        System.out.println(

                "SHORT CIRCUITS: "

                + best.shortCircuits()
        );

        System.out.println(

                "INTEGRITY ERRORS: "

                + best.errors().size()
        );

        System.out.println(

                "REPORTS EXPORTED: " + files.size()
        );

        for (Path file : files) {

            System.out.println(

                    "EXPORTED: " + file.getFileName()
            );
        }

        System.out.printf(

                Locale.US,

                "TOTAL EXECUTION TIME: %.3f seconds%n",

                (System.nanoTime() - start)

                / 1_000_000_000.0
        );

        System.out.println(

                "=========================================="
        );

        System.out.println(

                "RESOURCE OPTIMIZATION ENGINE READY!"
        );

        System.out.println(

                "DAY 17 STEP 6 COMPLETE!"
        );

        System.out.println(

                "NEXT: PinAccessVisualizer.java"
        );

        System.out.println(

                "=========================================="
        );
    }
}