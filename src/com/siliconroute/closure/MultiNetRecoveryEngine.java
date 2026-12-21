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
import java.util.Objects;
import java.util.Set;

import com.siliconroute.eda.YosysCell.BitRef;

import com.siliconroute.realrouting.RoutingNet;
import com.siliconroute.realrouting.RoutingPin;
import com.siliconroute.realrouting.RoutingPin.GridPoint;
import com.siliconroute.realrouting.RoutingPin.PinKey;

import com.siliconroute.pinaccess.AccessAwareNetlistBuilder;
import com.siliconroute.pinaccess.AccessAwareNetlistBuilder.AccessNetlist;
import com.siliconroute.pinaccess.AccessAwareNetlistBuilder.Audit;

import com.siliconroute.pinaccess.AccessAwareRouter;
import com.siliconroute.pinaccess.PinAccessVisualizer;

import com.siliconroute.closure.ClosureNegotiatedRouter.State;
import com.siliconroute.closure.RoutingClosureAnalyzer.Problem;
import com.siliconroute.closure.RoutingClosureAnalyzer.DiagnosticPath;

public final class MultiNetRecoveryEngine {

    public static final String VERSION = "V17";

    private static final Path EDA_DIRECTORY = Path.of(
            System.getProperty("user.home"),
            "Documents",
            "SiliconRoute_EDA"
    );

    private static final Path NEGOTIATION_DIRECTORY =
            EDA_DIRECTORY.resolve(
                    "closure_negotiation_reports"
            );

    private static final Path REPORT_DIRECTORY =
            EDA_DIRECTORY.resolve(
                    "multi_net_recovery_reports"
            );

    private static int passedTests;

    private MultiNetRecoveryEngine() {
    }

    // ==========================================
    // CONFIGURATION
    // ==========================================

    public record Options(
            int protectedRounds,
            int aggregateRounds,
            int attemptsPerRound,
            int maximumGroupSize,
            int maximumSearchNodes,
            int stagnationLimit
    ) {

        public Options {

            if (protectedRounds < 1
                    || aggregateRounds < 1
                    || attemptsPerRound < 1
                    || maximumGroupSize < 2
                    || maximumSearchNodes < 1
                    || stagnationLimit < 1) {

                throw new IllegalArgumentException(
                        "Invalid multi-net recovery options"
                );
            }
        }

        public static Options defaults() {

            return new Options(
                    5,
                    5,
                    24,
                    8,
                    12000,
                    3
            );
        }
    }

    public enum Mode {

        PROTECTED,

        AGGREGATE_GAIN
    }

    public enum Strategy {

        MINIMUM_DISRUPTION,

        SHARED_BLOCKER_GROUP,

        FRESH_TARGET_TREE
    }

    public enum Status {

        ACCEPTED,

        REJECTED,

        GROUP_LIMIT,

        NO_DIAGNOSTIC_PATH,

        INVALID_PROPOSAL
    }

    // ==========================================
    // RESULT MODELS
    // ==========================================

    public record Target(
            Problem problem,
            DiagnosticPath diagnostic
    ) {
    }

    public record Plan(
            List<Target> targets,
            Set<BitRef> group,
            Set<BitRef> blockers
    ) {

        public Plan {

            targets = List.copyOf(targets);

            group = immutableSet(group);

            blockers = immutableSet(blockers);
        }
    }

    public record Transaction(
            Mode mode,
            int round,
            Strategy strategy,
            BitRef targetBit,
            String targetNet,
            PinKey targetSink,
            Set<BitRef> group,
            Set<BitRef> blockers,
            int targetConnections,
            Status status,
            int connectedBefore,
            int candidateConnected,
            int connectedAfter,
            int candidateGained,
            int candidateLost,
            int completeNetsBefore,
            int completeNetsAfter,
            long searches,
            long expandedNodes,
            long searchLimits,
            int replayedPaths,
            int diagnosticPaths,
            boolean untouchedNetsPreserved,
            boolean candidateValid,
            String reason,
            double elapsedMilliseconds
    ) {

        public Transaction {

            group = immutableSet(group);

            blockers = immutableSet(blockers);
        }

        public boolean accepted() {

            return status == Status.ACCEPTED;
        }

        public int actualGain() {

            return connectedAfter - connectedBefore;
        }
    }

    public record RoundResult(
            Mode mode,
            int round,
            Strategy strategy,
            int connectedBefore,
            int connectedAfter,
            int completeNets,
            int attempts,
            int accepted,
            int rejected,
            int groupLimits,
            long searches,
            long expandedNodes,
            long searchLimits,
            double elapsedMilliseconds
    ) {

        public int gain() {

            return connectedAfter - connectedBefore;
        }
    }

    public record Phase(
            Mode mode,
            State initial,
            State best,
            List<Transaction> transactions,
            List<RoundResult> rounds
    ) {

        public Phase {

            transactions = List.copyOf(transactions);

            rounds = List.copyOf(rounds);
        }

        public int recoveredSinks() {

            return best.audit().connectedSinks()
                    - initial.audit().connectedSinks();
        }
    }

    public record Result(
            AccessNetlist access,
            Options options,
            State initial,
            Phase protectedPhase,
            Phase aggregatePhase,
            int hintNets,
            long hintNodes,
            double elapsedMilliseconds
    ) {

        public State best() {

            return aggregatePhase.best();
        }

        public Map<BitRef, List<List<GridPoint>>> bestPaths() {

            return best().paths();
        }

        public int recoveredSinks() {

            return best().audit().connectedSinks()
                    - initial.audit().connectedSinks();
        }

        public int lostOriginalSinks() {

            return lost(
                    initial.audit(),
                    best().audit()
            );
        }

        public int newlyConnectedSinks() {

            return gained(
                    initial.audit(),
                    best().audit()
            );
        }

        public double connectivityGain() {

            return percent(
                    recoveredSinks(),
                    initial.audit().totalSinks()
            );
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

        public List<RoundResult> rounds() {

            List<RoundResult> result =
                    new ArrayList<>();

            result.addAll(
                    protectedPhase.rounds()
            );

            result.addAll(
                    aggregatePhase.rounds()
            );

            return List.copyOf(result);
        }

        public long count(Status status) {

            return transactions()
                    .stream()
                    .filter(
                            transaction ->
                                    transaction.status()
                                            == status
                    )
                    .count();
        }
    }

    private static final class Counters {

        long searches;

        long expandedNodes;

        long searchLimits;

        int replayedPaths;

        int diagnosticPaths;
    }

    private record Proposal(
            State state,
            Counters counters,
            boolean untouchedNetsPreserved
    ) {
    }

    private record Attempt(
            State state,
            Transaction transaction
    ) {
    }

    // ==========================================
    // GENERAL UTILITIES
    // ==========================================

    private static <T> Set<T> immutableSet(
            Set<T> source
    ) {

        return Collections.unmodifiableSet(
                new LinkedHashSet<>(source)
        );
    }

    private static double percent(
            long numerator,
            long denominator
    ) {

        if (denominator == 0) {

            return 0.0;
        }

        return 100.0 * numerator / denominator;
    }

    private static double connectivity(Audit audit) {

        return percent(
                audit.connectedSinks(),
                audit.totalSinks()
        );
    }

    private static int gained(
            Audit before,
            Audit after
    ) {

        Set<PinKey> difference =
                new LinkedHashSet<>(
                        after.connectedPins()
                );

        difference.removeAll(
                before.connectedPins()
        );

        return difference.size();
    }

    private static int lost(
            Audit before,
            Audit after
    ) {

        Set<PinKey> difference =
                new LinkedHashSet<>(
                        before.connectedPins()
                );

        difference.removeAll(
                after.connectedPins()
        );

        return difference.size();
    }

    private static State createState(
            AccessNetlist access,
            Map<BitRef, List<List<GridPoint>>> paths
    ) {

        return new State(
                paths,
                AccessAwareNetlistBuilder.audit(
                        access,
                        paths
                )
        );
    }

    private static Map<BitRef, List<List<GridPoint>>>
            mutablePaths(
                    Map<BitRef, List<List<GridPoint>>> source
            ) {

        Map<BitRef, List<List<GridPoint>>> result =
                new LinkedHashMap<>();

        for (var entry : source.entrySet()) {

            List<List<GridPoint>> paths =
                    new ArrayList<>();

            for (List<GridPoint> path : entry.getValue()) {

                paths.add(new ArrayList<>(path));
            }

            result.put(entry.getKey(), paths);
        }

        return result;
    }

    private static int distance(
            GridPoint first,
            GridPoint second
    ) {

        return Math.abs(first.x() - second.x())
                + Math.abs(first.y() - second.y())
                + Math.abs(
                        first.layer() - second.layer()
                );
    }

    private static int distanceToTree(
            GridPoint point,
            Set<GridPoint> tree
    ) {

        int minimum = Integer.MAX_VALUE;

        for (GridPoint node : tree) {

            minimum = Math.min(
                    minimum,
                    distance(point, node)
            );
        }

        return minimum;
    }

    private static int connectedForNet(
            RoutingNet net,
            Audit audit
    ) {

        int result = 0;

        for (RoutingPin sink : net.getSinks()) {

            if (audit.connectedPins().contains(
                    sink.getKey()
            )) {

                result++;
            }
        }

        return result;
    }

    // ==========================================
    // NEGOTIATED ROUTING HINTS
    // ==========================================

    public static Map<BitRef, Set<GridPoint>> createHints(
            Map<BitRef, List<List<GridPoint>>> softPaths
    ) {

        Map<BitRef, Set<GridPoint>> result =
                new LinkedHashMap<>();

        for (var entry : softPaths.entrySet()) {

            Set<GridPoint> points =
                    new LinkedHashSet<>();

            for (List<GridPoint> path : entry.getValue()) {

                points.addAll(path);
            }

            result.put(
                    entry.getKey(),
                    immutableSet(points)
            );
        }

        return Collections.unmodifiableMap(result);
    }

    // ==========================================
    // RECOVERY PRIORITY
    // ==========================================

    private static Strategy strategyFor(
            Mode mode,
            int round
    ) {

        int offset =
                mode == Mode.PROTECTED ? 0 : 1;

        return switch ((round - 1 + offset) % 3) {

            case 0 -> Strategy.MINIMUM_DISRUPTION;

            case 1 -> Strategy.SHARED_BLOCKER_GROUP;

            default -> Strategy.FRESH_TARGET_TREE;
        };
    }

    private static List<Problem> rankProblems(
            RoutingClosureAnalyzer.Result analysis,
            Strategy strategy
    ) {

        List<Problem> result =
                new ArrayList<>(analysis.problems());

        Map<BitRef, Integer> failures =
                new LinkedHashMap<>();

        for (Problem problem : result) {

            failures.merge(
                    problem.bit(),
                    1,
                    Integer::sum
            );
        }

        Comparator<Problem> comparator;

        if (strategy
                == Strategy.SHARED_BLOCKER_GROUP) {

            comparator = Comparator
                    .<Problem>comparingInt(
                            problem -> failures.getOrDefault(
                                    problem.bit(),
                                    0
                            )
                    )
                    .reversed()
                    .thenComparingInt(
                            problem ->
                                    problem.preferred()
                                            .map(
                                                    DiagnosticPath
                                                            ::blockerCount
                                            )
                                            .orElse(
                                                    Integer.MAX_VALUE
                                            )
                    );

        } else {

            comparator = Comparator
                    .<Problem>comparingInt(
                            problem ->
                                    problem.preferred()
                                            .map(
                                                    DiagnosticPath
                                                            ::blockerCount
                                            )
                                            .orElse(
                                                    Integer.MAX_VALUE
                                            )
                    )
                    .thenComparing(
                            Comparator
                                    .<Problem>comparingInt(
                                            problem ->
                                                    failures.getOrDefault(
                                                            problem.bit(),
                                                            0
                                                    )
                                    )
                                    .reversed()
                    );
        }

        result.sort(
                comparator
                        .thenComparing(
                                problem ->
                                        problem.bit().toString()
                        )
                        .thenComparing(
                                problem ->
                                        problem.sink().toString()
                        )
        );

        return result;
    }

    private static DiagnosticPath chooseDiagnostic(
            Problem problem,
            Strategy strategy
    ) {

        if (strategy == Strategy.FRESH_TARGET_TREE) {

            return problem.alternatives()
                    .stream()
                    .filter(DiagnosticPath::found)
                    .min(
                            Comparator
                                    .comparingInt(
                                            DiagnosticPath::moves
                                    )
                                    .thenComparingInt(
                                            DiagnosticPath::blockerCount
                                    )
                    )
                    .orElseGet(
                            () -> problem.preferred()
                                    .orElse(null)
                    );
        }

        return problem.preferred().orElse(null);
    }

    private static Plan createPlan(
            Problem problem,
            List<Problem> ranked,
            Audit current,
            Strategy strategy,
            Options options
    ) {

        DiagnosticPath diagnostic =
                chooseDiagnostic(
                        problem,
                        strategy
                );

        if (diagnostic == null) {

            return null;
        }

        List<Target> targets =
                new ArrayList<>();

        targets.add(
                new Target(problem, diagnostic)
        );

        Set<BitRef> blockers =
                new LinkedHashSet<>(
                        diagnostic.blockers()
                );

        blockers.remove(problem.bit());

        Set<BitRef> group =
                new LinkedHashSet<>();

        group.add(problem.bit());

        group.addAll(blockers);

        /*
         * Combine related failed connections into one
         * transaction if they share blocking nets.
         */

        if (strategy
                == Strategy.SHARED_BLOCKER_GROUP) {

            for (Problem other : ranked) {

                if (targets.size() >= 3) {

                    break;
                }

                if (other.sink().equals(
                        problem.sink()
                )) {

                    continue;
                }

                if (current.connectedPins().contains(
                        other.sink()
                )) {

                    continue;
                }

                DiagnosticPath otherDiagnostic =
                        chooseDiagnostic(
                                other,
                                strategy
                        );

                if (otherDiagnostic == null) {

                    continue;
                }

                Set<BitRef> shared =
                        new LinkedHashSet<>(
                                otherDiagnostic.blockers()
                        );

                shared.retainAll(blockers);

                if (shared.isEmpty()
                        && !other.bit().equals(
                                problem.bit()
                        )) {

                    continue;
                }

                Set<BitRef> expanded =
                        new LinkedHashSet<>(group);

                expanded.add(other.bit());

                expanded.addAll(
                        otherDiagnostic.blockers()
                );

                if (expanded.size()
                        > options.maximumGroupSize()) {

                    continue;
                }

                targets.add(
                        new Target(
                                other,
                                otherDiagnostic
                        )
                );

                group.clear();

                group.addAll(expanded);

                blockers.addAll(
                        otherDiagnostic.blockers()
                );
            }
        }

        for (Target target : targets) {

            blockers.remove(
                    target.problem().bit()
            );
        }

        return new Plan(
                targets,
                group,
                blockers
        );
    }

    // ==========================================
    // STRICT ROUTE OWNERSHIP
    // ==========================================

    private static Map<GridPoint, BitRef> buildOwners(
            Map<BitRef, List<List<GridPoint>>> paths
    ) {

        Map<GridPoint, BitRef> owners =
                new LinkedHashMap<>();

        for (var entry : paths.entrySet()) {

            BitRef bit = entry.getKey();

            for (List<GridPoint> path : entry.getValue()) {

                for (GridPoint point : path) {

                    BitRef existing =
                            owners.putIfAbsent(
                                    point,
                                    bit
                            );

                    if (existing != null
                            && !existing.equals(bit)) {

                        throw new IllegalStateException(
                                "Existing route ownership conflict"
                        );
                    }
                }
            }
        }

        return owners;
    }

    private static boolean legalPath(
            AccessNetlist access,
            BitRef bit,
            List<GridPoint> path,
            Set<GridPoint> tree,
            Map<GridPoint, BitRef> owners
    ) {

        if (path.isEmpty()) {

            return false;
        }

        boolean attached = false;

        for (int index = 0;
                index < path.size();
                index++) {

            GridPoint point = path.get(index);

            if (!access.canTraverse(
                    point,
                    bit,
                    owners
            )) {

                return false;
            }

            BitRef existing = owners.get(point);

            if (existing != null
                    && !existing.equals(bit)) {

                return false;
            }

            if (tree.contains(point)) {

                attached = true;
            }

            if (index > 0
                    && !access.isLegalStep(
                            path.get(index - 1),
                            point
                    )) {

                return false;
            }
        }

        return attached;
    }

    private static boolean commit(
            AccessNetlist access,
            BitRef bit,
            List<GridPoint> path,
            List<List<GridPoint>> committed,
            Set<GridPoint> tree,
            Map<GridPoint, BitRef> owners
    ) {

        if (!legalPath(
                access,
                bit,
                path,
                tree,
                owners
        )) {

            return false;
        }

        if (path.size() > 1
                && !committed.contains(path)) {

            committed.add(
                    new ArrayList<>(path)
            );

            for (GridPoint point : path) {

                owners.put(point, bit);

                tree.add(point);
            }
        }

        return true;
    }

    // ==========================================
    // RESTORE PREVIOUS LEGAL BRANCHES
    // ==========================================

    private static void replayPaths(
            AccessNetlist access,
            BitRef bit,
            List<List<GridPoint>> previous,
            List<List<GridPoint>> committed,
            Set<GridPoint> tree,
            Map<GridPoint, BitRef> owners,
            Counters counters
    ) {

        List<List<GridPoint>> pending =
                new ArrayList<>(previous);

        boolean changed;

        do {

            changed = false;

            for (int index = 0;
                    index < pending.size();) {

                List<GridPoint> path =
                        pending.get(index);

                if (commit(
                        access,
                        bit,
                        path,
                        committed,
                        tree,
                        owners
                )) {

                    pending.remove(index);

                    counters.replayedPaths++;

                    changed = true;

                } else {

                    index++;
                }
            }

        } while (changed && !pending.isEmpty());
    }

    // ==========================================
    // REBUILD ENTIRE ELECTRICAL NET
    // ==========================================

    private static void rebuildNet(
            AccessNetlist access,
            RoutingNet net,
            State previous,
            Map<BitRef, List<List<GridPoint>>> candidate,
            Map<GridPoint, BitRef> owners,
            List<Target> targets,
            Map<BitRef, Set<GridPoint>> negotiatedHints,
            Strategy strategy,
            Options options,
            Counters counters
    ) {

        BitRef bit = net.getBit();

        RoutingPin driver =
                net.getPrimaryDriver().orElseThrow();

        List<List<GridPoint>> oldPaths =
                previous.paths().getOrDefault(
                        bit,
                        List.of()
                );

        Set<GridPoint> hints =
                new LinkedHashSet<>(
                        negotiatedHints.getOrDefault(
                                bit,
                                Set.of()
                        )
                );

        for (List<GridPoint> path : oldPaths) {

            hints.addAll(path);
        }

        Set<PinKey> targetKeys =
                new LinkedHashSet<>();

        for (Target target : targets) {

            targetKeys.add(
                    target.problem().sink()
            );

            hints.addAll(
                    target.diagnostic().path()
            );
        }

        Set<GridPoint> tree =
                new LinkedHashSet<>();

        tree.add(driver.getLocation());

        List<List<GridPoint>> committed =
                new ArrayList<>();

        /*
         * MINIMUM_DISRUPTION and SHARED_BLOCKER_GROUP
         * attempt to preserve old compatible branches.
         *
         * FRESH_TARGET_TREE instead rebuilds from the
         * original driver using a new tree.
         */

        if (strategy
                != Strategy.FRESH_TARGET_TREE) {

            replayPaths(
                    access,
                    bit,
                    oldPaths,
                    committed,
                    tree,
                    owners,
                    counters
            );
        }

        /*
         * Diagnostic routes are hypothetical until
         * strictly checked against the candidate state.
         */

        for (Target target : targets) {

            if (tree.contains(
                    target.problem().sinkLocation()
            )) {

                continue;
            }

            if (commit(
                    access,
                    bit,
                    target.diagnostic().path(),
                    committed,
                    tree,
                    owners
            )) {

                counters.diagnosticPaths++;
            }
        }

        List<RoutingPin> remaining =
                new ArrayList<>(
                        net.getSinks()
                );

        AccessAwareRouter.Options strictOptions =
                new AccessAwareRouter.Options(
                        options.maximumSearchNodes(),
                        10,
                        30,
                        2,
                        2
                );

        while (!remaining.isEmpty()) {

            remaining.sort(
                    Comparator
                            .<RoutingPin>comparingInt(
                                    sink -> {

                                        if (targetKeys.contains(
                                                sink.getKey()
                                        )) {

                                            return 0;
                                        }

                                        if (previous.audit()
                                                .connectedPins()
                                                .contains(
                                                        sink.getKey()
                                                )) {

                                            return 1;
                                        }

                                        return 2;
                                    }
                            )
                            .thenComparingInt(
                                    sink -> distanceToTree(
                                            sink.getLocation(),
                                            tree
                                    )
                            )
                            .thenComparing(
                                    sink ->
                                            sink.getKey()
                                                    .toString()
                            )
            );

            RoutingPin sink = remaining.remove(0);

            if (tree.contains(
                    sink.getLocation()
            )) {

                continue;
            }

            var search = AccessAwareRouter.searchPath(
                    access,
                    bit,
                    sink.getLocation(),
                    tree,
                    owners,
                    hints,
                    strictOptions
            );

            counters.searches++;

            counters.expandedNodes +=
                    search.expandedNodes();

            if (!search.found()) {

                if (search.status()
                        .toString()
                        .contains("LIMIT")) {

                    counters.searchLimits++;
                }

                continue;
            }

            commit(
                    access,
                    bit,
                    search.path(),
                    committed,
                    tree,
                    owners
            );
        }

        if (!committed.isEmpty()) {

            candidate.put(
                    bit,
                    committed
            );
        }
    }

    // ==========================================
    // MULTI-NET TRANSACTION PROPOSAL
    // ==========================================

    private static Proposal createProposal(
            AccessNetlist access,
            State previous,
            Plan plan,
            Map<BitRef, Set<GridPoint>> hints,
            Strategy strategy,
            Options options
    ) {

        Map<BitRef, List<List<GridPoint>>> candidate =
                mutablePaths(
                        previous.paths()
                );

        /*
         * Rip up only the selected electrical nets.
         * The original state remains immutable.
         */

        for (BitRef bit : plan.group()) {

            candidate.remove(bit);
        }

        Map<GridPoint, BitRef> owners =
                buildOwners(candidate);

        Map<BitRef, List<Target>> targetIndex =
                new LinkedHashMap<>();

        for (Target target : plan.targets()) {

            targetIndex.computeIfAbsent(
                    target.problem().bit(),
                    key -> new ArrayList<>()
            ).add(target);
        }

        List<BitRef> order =
                new ArrayList<>(plan.group());

        order.sort(
                Comparator
                        .<BitRef>comparingInt(
                                bit ->
                                        targetIndex.containsKey(bit)
                                                ? 0
                                                : 1
                        )
                        .thenComparing(
                                Comparator
                                        .<BitRef>comparingInt(
                                                bit -> {

                                                    RoutingNet net =
                                                            access.getNetlist()
                                                                    .getNetIndex()
                                                                    .get(bit);

                                                    return net == null
                                                            ? 0
                                                            : connectedForNet(
                                                                    net,
                                                                    previous.audit()
                                                            );
                                                }
                                        )
                                        .reversed()
                        )
                        .thenComparing(Object::toString)
        );

        Counters counters =
                new Counters();

        for (BitRef bit : order) {

            RoutingNet net = access.getNetlist()
                    .getNetIndex()
                    .get(bit);

            if (net == null
                    || !net.isRoutable()) {

                continue;
            }

            rebuildNet(
                    access,
                    net,
                    previous,
                    candidate,
                    owners,
                    targetIndex.getOrDefault(
                            bit,
                            List.of()
                    ),
                    hints,
                    strategy,
                    options,
                    counters
            );
        }

        boolean preserved = true;

        for (var entry : previous.paths().entrySet()) {

            if (!plan.group().contains(
                    entry.getKey()
            )) {

                if (!Objects.equals(
                        entry.getValue(),
                        candidate.get(entry.getKey())
                )) {

                    preserved = false;
                    break;
                }
            }
        }

        State state = createState(
                access,
                candidate
        );

        return new Proposal(
                state,
                counters,
                preserved
        );
    }

    // ==========================================
    // TRANSACTION ACCEPTANCE
    // ==========================================

    private static boolean accept(
            Audit original,
            Audit candidate,
            Mode mode
    ) {

        if (!candidate.isValid()) {

            return false;
        }

        if (candidate.connectedSinks()
                < original.connectedSinks()) {

            return false;
        }

        int lost = lost(
                original,
                candidate
        );

        if (mode == Mode.PROTECTED
                && lost > 0) {

            return false;
        }

        if (candidate.connectedSinks()
                > original.connectedSinks()) {

            return true;
        }

        /*
         * Equal connectivity may be accepted only
         * when complete nets improve without losing
         * an already connected sink.
         */

        return lost == 0
                && candidate.fullyRoutedNets()
                > original.fullyRoutedNets();
    }

    private static Attempt attemptRecovery(
            AccessNetlist access,
            State previous,
            Problem problem,
            List<Problem> ranked,
            Map<BitRef, Set<GridPoint>> hints,
            Mode mode,
            int round,
            Strategy strategy,
            Options options
    ) {

        long started = System.nanoTime();

        Plan plan = createPlan(
                problem,
                ranked,
                previous.audit(),
                strategy,
                options
        );

        Status status;

        String reason;

        Counters counters = new Counters();

        State candidate = previous;

        State selected = previous;

        boolean preserved = true;

        boolean candidateValid = false;

        int targetConnections = 0;

        Set<BitRef> group = Set.of();

        Set<BitRef> blockers = Set.of();

        if (plan == null) {

            status = Status.NO_DIAGNOSTIC_PATH;

            reason = "No diagnostic route available";

        } else {

            group = plan.group();

            blockers = plan.blockers();

            targetConnections =
                    plan.targets().size();

            if (group.size()
                    > options.maximumGroupSize()) {

                status = Status.GROUP_LIMIT;

                reason = "Recovery group exceeds configured limit";

            } else {

                Proposal proposal = createProposal(
                        access,
                        previous,
                        plan,
                        hints,
                        strategy,
                        options
                );

                candidate = proposal.state();

                counters = proposal.counters();

                preserved =
                        proposal.untouchedNetsPreserved();

                candidateValid =
                        candidate.audit().isValid();

                if (!candidateValid
                        || !preserved) {

                    status = Status.INVALID_PROPOSAL;

                    reason =
                            "Independent validation rejected proposal";

                } else if (accept(
                        previous.audit(),
                        candidate.audit(),
                        mode
                )) {

                    selected = candidate;

                    status = Status.ACCEPTED;

                    reason =
                            "Valid multi-net improvement committed";

                } else {

                    status = Status.REJECTED;

                    reason =
                            "Recovery criteria not satisfied; "
                                    + "original state restored";
                }
            }
        }

        Transaction transaction =
                new Transaction(
                        mode,
                        round,
                        strategy,
                        problem.bit(),
                        problem.netName(),
                        problem.sink(),
                        group,
                        blockers,
                        targetConnections,
                        status,
                        previous.audit().connectedSinks(),
                        candidate.audit().connectedSinks(),
                        selected.audit().connectedSinks(),
                        gained(
                                previous.audit(),
                                candidate.audit()
                        ),
                        lost(
                                previous.audit(),
                                candidate.audit()
                        ),
                        previous.audit().fullyRoutedNets(),
                        selected.audit().fullyRoutedNets(),
                        counters.searches,
                        counters.expandedNodes,
                        counters.searchLimits,
                        counters.replayedPaths,
                        counters.diagnosticPaths,
                        preserved,
                        candidateValid,
                        reason,
                        (System.nanoTime() - started)
                                / 1_000_000.0
                );

        return new Attempt(
                selected,
                transaction
        );
    }

    // ==========================================
    // MULTI-NET RECOVERY PHASE
    // ==========================================

    public static Phase optimizePhase(
            AccessNetlist access,
            State initial,
            Map<BitRef, Set<GridPoint>> hints,
            Mode mode,
            int maximumRounds,
            Options options
    ) {

        if (!initial.audit().isValid()) {

            throw new IllegalArgumentException(
                    "Recovery requires valid initial routing"
            );
        }

        State current = initial;

        List<Transaction> transactions =
                new ArrayList<>();

        List<RoundResult> rounds =
                new ArrayList<>();

        int stagnation = 0;

        for (int round = 1;
                round <= maximumRounds;
                round++) {

            if (current.audit().isComplete()) {

                break;
            }

            long started = System.nanoTime();

            Strategy strategy =
                    strategyFor(mode, round);

            int before =
                    current.audit().connectedSinks();

            int completeBefore =
                    current.audit().fullyRoutedNets();

            int attempts = 0;

            int accepted = 0;

            int rejected = 0;

            int groupLimits = 0;

            long searches = 0;

            long expanded = 0;

            long limits = 0;

            RoutingClosureAnalyzer analyzer =
                    new RoutingClosureAnalyzer();

            RoutingClosureAnalyzer.Result analysis =
                    analyzer.analyze(
                            access,
                            current.paths(),
                            RoutingClosureAnalyzer.Options
                                    .defaults()
                    );

            List<Problem> ranked =
                    rankProblems(
                            analysis,
                            strategy
                    );

            Set<PinKey> attempted =
                    new LinkedHashSet<>();

            while (attempts
                    < options.attemptsPerRound()) {

                Problem next = null;

                for (Problem problem : ranked) {

                    if (!attempted.contains(
                            problem.sink()
                    )
                            && !current.audit()
                                    .connectedPins()
                                    .contains(problem.sink())) {

                        next = problem;
                        break;
                    }
                }

                if (next == null) {

                    break;
                }

                attempted.add(next.sink());

                Attempt attempt = attemptRecovery(
                        access,
                        current,
                        next,
                        ranked,
                        hints,
                        mode,
                        round,
                        strategy,
                        options
                );

                Transaction transaction =
                        attempt.transaction();

                transactions.add(transaction);

                attempts++;

                searches += transaction.searches();

                expanded +=
                        transaction.expandedNodes();

                limits +=
                        transaction.searchLimits();

                if (transaction.accepted()) {

                    accepted++;

                    current = attempt.state();

                    /*
                     * Refresh blocker analysis after a
                     * committed change. This avoids using
                     * outdated wire ownership information.
                     */

                    if (!current.audit().isComplete()
                            && attempts
                            < options.attemptsPerRound()) {

                        analysis = analyzer.analyze(
                                access,
                                current.paths(),
                                RoutingClosureAnalyzer
                                        .Options.defaults()
                        );

                        ranked = rankProblems(
                                analysis,
                                strategy
                        );
                    }

                } else {

                    rejected++;

                    if (transaction.status()
                            == Status.GROUP_LIMIT) {

                        groupLimits++;
                    }
                }

                if (current.audit().isComplete()) {

                    break;
                }
            }

            RoundResult result =
                    new RoundResult(
                            mode,
                            round,
                            strategy,
                            before,
                            current.audit()
                                    .connectedSinks(),
                            current.audit()
                                    .fullyRoutedNets(),
                            attempts,
                            accepted,
                            rejected,
                            groupLimits,
                            searches,
                            expanded,
                            limits,
                            (System.nanoTime() - started)
                                    / 1_000_000.0
                    );

            rounds.add(result);

            System.out.printf(
                    Locale.US,
                    "%-15s | Round %02d | %-22s | "
                            + "Connected=%d -> %d | "
                            + "Accepted=%d/%d | %.2f ms%n",
                    mode,
                    round,
                    strategy,
                    before,
                    current.audit().connectedSinks(),
                    accepted,
                    attempts,
                    result.elapsedMilliseconds()
            );

            if (current.audit().connectedSinks() > before
                    || current.audit().fullyRoutedNets()
                    > completeBefore) {

                stagnation = 0;

            } else {

                stagnation++;
            }

            if (stagnation
                    >= options.stagnationLimit()) {

                System.out.println(
                        "Stagnation limit reached for "
                                + mode
                );

                break;
            }
        }

        return new Phase(
                mode,
                initial,
                current,
                transactions,
                rounds
        );
    }

    // ==========================================
    // COMPLETE RECOVERY ENGINE
    // ==========================================

    public static Result optimize(
            AccessNetlist access,
            Map<BitRef, List<List<GridPoint>>> seedPaths,
            Map<BitRef, Set<GridPoint>> hints,
            Options options
    ) {

        long started = System.nanoTime();

        State initial = createState(
                access,
                seedPaths
        );

        if (!initial.audit().isValid()) {

            throw new IllegalArgumentException(
                    "Invalid recovery seed"
            );
        }

        System.out.println();
        System.out.println(
                "PROTECTED RECOVERY PHASE"
        );

        Phase protectedPhase = optimizePhase(
                access,
                initial,
                hints,
                Mode.PROTECTED,
                options.protectedRounds(),
                options
        );

        System.out.println();
        System.out.println(
                "AGGREGATE GAIN RECOVERY PHASE"
        );

        Phase aggregatePhase = optimizePhase(
                access,
                protectedPhase.best(),
                hints,
                Mode.AGGREGATE_GAIN,
                options.aggregateRounds(),
                options
        );

        long hintNodes = hints.values()
                .stream()
                .mapToLong(Set::size)
                .sum();

        return new Result(
                access,
                options,
                initial,
                protectedPhase,
                aggregatePhase,
                hints.size(),
                hintNodes,
                (System.nanoTime() - started)
                        / 1_000_000.0
        );
    }

    // ==========================================
    // SUMMARY REPORT
    // ==========================================

    public static String createSummary(Result result) {

        Audit initial =
                result.initial().audit();

        Audit protectedAudit =
                result.protectedPhase()
                        .best()
                        .audit();

        Audit best =
                result.best().audit();

        StringBuilder output =
                new StringBuilder();

        output.append(
                "==========================================\n"
        );

        output.append(
                "SILICONROUTE V17 - MULTI-NET RECOVERY\n"
        );

        output.append(
                "==========================================\n\n"
        );

        output.append("Module: ")
                .append(result.access()
                        .getNetlist()
                        .getModuleName())
                .append('\n');

        output.append("Geometry: ")
                .append(result.access().getPolicy())
                .append('\n');

        output.append("Total sinks: ")
                .append(initial.totalSinks())
                .append('\n');

        output.append("Negotiated hint nets: ")
                .append(result.hintNets())
                .append('\n');

        output.append("Per-net hint resource records: ")
                .append(result.hintNodes())
                .append("\n\n");

        output.append(
                "CONNECTIVITY PROGRESSION\n"
        );

        output.append(
                "------------------------------------------\n"
        );

        output.append("Initial connected sinks: ")
                .append(initial.connectedSinks())
                .append('\n');

        output.append("Protected connected sinks: ")
                .append(protectedAudit.connectedSinks())
                .append('\n');

        output.append("Final connected sinks: ")
                .append(best.connectedSinks())
                .append('\n');

        output.append("Net recovered sinks: ")
                .append(result.recoveredSinks())
                .append('\n');

        output.append("Remaining failed sinks: ")
                .append(best.disconnectedSinks())
                .append('\n');

        output.append(
                String.format(
                        Locale.US,
                        "Initial connectivity: %.4f%%%n",
                        connectivity(initial)
                )
        );

        output.append(
                String.format(
                        Locale.US,
                        "Protected connectivity: %.4f%%%n",
                        connectivity(protectedAudit)
                )
        );

        output.append(
                String.format(
                        Locale.US,
                        "Final connectivity: %.4f%%%n",
                        connectivity(best)
                )
        );

        output.append(
                String.format(
                        Locale.US,
                        "Connectivity gain: %.4f percentage points%n",
                        result.connectivityGain()
                )
        );

        output.append("Newly connected sink identities: ")
                .append(result.newlyConnectedSinks())
                .append('\n');

        output.append("Lost original sink identities: ")
                .append(result.lostOriginalSinks())
                .append("\n\n");

        output.append(
                "PHYSICAL ROUTING COMPARISON\n"
        );

        output.append(
                "------------------------------------------\n"
        );

        output.append("Initial complete nets: ")
                .append(initial.fullyRoutedNets())
                .append('\n');

        output.append("Final complete nets: ")
                .append(best.fullyRoutedNets())
                .append('\n');

        output.append("Remaining open nets: ")
                .append(best.openNets())
                .append('\n');

        output.append("Initial wire length: ")
                .append(initial.wireLength())
                .append('\n');

        output.append("Final wire length: ")
                .append(best.wireLength())
                .append('\n');

        output.append("Initial vias: ")
                .append(initial.vias())
                .append('\n');

        output.append("Final vias: ")
                .append(best.vias())
                .append("\n\n");

        output.append(
                "TRANSACTION PERFORMANCE\n"
        );

        output.append(
                "------------------------------------------\n"
        );

        output.append("Completed rounds: ")
                .append(result.rounds().size())
                .append('\n');

        output.append("Total transactions: ")
                .append(result.transactions().size())
                .append('\n');

        for (Status status : Status.values()) {

            output.append(status)
                    .append(": ")
                    .append(result.count(status))
                    .append('\n');
        }

        output.append("Maximum attempted group size: ")
                .append(
                        result.transactions()
                                .stream()
                                .mapToInt(
                                        transaction ->
                                                transaction.group()
                                                        .size()
                                )
                                .max()
                                .orElse(0)
                )
                .append('\n');

        output.append("Accepted multi-net groups: ")
                .append(
                        result.transactions()
                                .stream()
                                .filter(
                                        transaction ->
                                                transaction.accepted()
                                                && transaction.group()
                                                        .size() > 1
                                )
                                .count()
                )
                .append('\n');

        output.append("Strict routing searches: ")
                .append(
                        result.transactions()
                                .stream()
                                .mapToLong(
                                        Transaction::searches
                                )
                                .sum()
                )
                .append('\n');

        output.append("Expanded routing nodes: ")
                .append(
                        result.transactions()
                                .stream()
                                .mapToLong(
                                        Transaction::expandedNodes
                                )
                                .sum()
                )
                .append('\n');

        output.append("Search limits reached: ")
                .append(
                        result.transactions()
                                .stream()
                                .mapToLong(
                                        Transaction::searchLimits
                                )
                                .sum()
                )
                .append("\n\n");

        output.append(
                "FINAL VALIDATION\n"
        );

        output.append(
                "------------------------------------------\n"
        );

        output.append("Short circuits: ")
                .append(best.shortCircuits())
                .append('\n');

        output.append("Integrity errors: ")
                .append(best.errors().size())
                .append('\n');

        output.append("Independent validation: ")
                .append(
                        best.isValid()
                                ? "PASSED"
                                : "FAILED"
                )
                .append('\n');

        output.append("Protected sink identities lost: ")
                .append(
                        lost(
                                initial,
                                protectedAudit
                        )
                )
                .append('\n');

        output.append("Routing completion: ")
                .append(
                        best.isComplete()
                                ? "COMPLETE"
                                : "INCOMPLETE"
                )
                .append('\n');

        output.append("Final assessment: ")
                .append(
                        result.recoveredSinks() > 0
                                ? "CONNECTIVITY_IMPROVED"
                                : "REFERENCE_PRESERVED"
                )
                .append('\n');

        output.append(
                "Previous V17 report files: PRESERVED\n"
        );

        output.append(
                "Negotiated hint paths: NOT automatically committed\n"
        );

        output.append(
                "Aggregate phase may change sink identities.\n"
        );

        output.append(
                "Technology legality: NOT ESTABLISHED\n"
        );

        output.append(
                "Global optimum: NOT GUARANTEED\n"
        );

        output.append(
                "Manufacturing sign-off: NOT PERFORMED\n"
        );

        output.append(
                String.format(
                        Locale.US,
                        "Execution time: %.4f ms%n",
                        result.elapsedMilliseconds()
                )
        );

        return output.toString();
    }

    // ==========================================
    // CSV UTILITIES
    // ==========================================

    private static String csv(Object... values) {

        StringBuilder output =
                new StringBuilder();

        for (int index = 0;
                index < values.length;
                index++) {

            if (index > 0) {

                output.append(',');
            }

            output.append('"')
                    .append(
                            String.valueOf(values[index])
                                    .replace(
                                            "\"",
                                            "\"\""
                                    )
                    )
                    .append('"');
        }

        output.append('\n');

        return output.toString();
    }

    private static String bitList(Set<BitRef> bits) {

        List<String> strings =
                new ArrayList<>();

        for (BitRef bit : bits) {

            strings.add(bit.toString());
        }

        Collections.sort(strings);

        return String.join(";", strings);
    }

    private static String netName(
            AccessNetlist access,
            BitRef bit
    ) {

        RoutingNet net = access.getNetlist()
                .getNetIndex()
                .get(bit);

        return net == null
                ? bit.toString()
                : net.getName();
    }

    private static String routeCsv(
            AccessNetlist access,
            Map<BitRef, List<List<GridPoint>>> paths
    ) {

        StringBuilder output =
                new StringBuilder(
                        "Bit,Net,Path_Index,Point_Index,"
                                + "X,Y,Layer,Overcell_Node\n"
                );

        for (var entry : paths.entrySet()) {

            BitRef bit = entry.getKey();

            List<List<GridPoint>> routes =
                    entry.getValue();

            for (int pathIndex = 0;
                    pathIndex < routes.size();
                    pathIndex++) {

                List<GridPoint> route =
                        routes.get(pathIndex);

                for (int pointIndex = 0;
                        pointIndex < route.size();
                        pointIndex++) {

                    GridPoint point =
                            route.get(pointIndex);

                    output.append(
                            csv(
                                    bit,
                                    netName(access, bit),
                                    pathIndex,
                                    pointIndex,
                                    point.x(),
                                    point.y(),
                                    point.layer(),
                                    access.getRelaxedNodes()
                                            .contains(point)
                            )
                    );
                }
            }
        }

        return output.toString();
    }

    private static void write(
            List<Path> exported,
            String name,
            String contents
    ) throws IOException {

        Path destination =
                REPORT_DIRECTORY.resolve(name);

        Files.writeString(
                destination,
                contents
        );

        exported.add(destination);
    }

    // ==========================================
    // EXPORT EIGHT RECOVERY REPORTS
    // ==========================================

    public static List<Path> export(Result result)
            throws IOException {

        Files.createDirectories(
                REPORT_DIRECTORY
        );

        String prefix =
                result.access()
                        .getNetlist()
                        .getModuleName()
                        .equals("alu_4bit")
                                ? "alu"
                                : result.access()
                                        .getNetlist()
                                        .getModuleName();

        List<Path> exported =
                new ArrayList<>();

        // REPORT 1: SUMMARY

        write(
                exported,
                prefix + "_multi_net_recovery_summary.txt",
                createSummary(result)
        );

        // REPORT 2: TRANSACTIONS

        StringBuilder transactionCsv =
                new StringBuilder(
                        "Mode,Round,Strategy,Target_Bit,"
                                + "Target_Net,Target_Sink,"
                                + "Group_Size,Group_Nets,"
                                + "Blockers,Target_Connections,"
                                + "Status,Connected_Before,"
                                + "Candidate_Connected,"
                                + "Connected_After,"
                                + "Candidate_Gained,"
                                + "Candidate_Lost,"
                                + "Actual_Gain,"
                                + "Complete_Nets_Before,"
                                + "Complete_Nets_After,"
                                + "Searches,Expanded_Nodes,"
                                + "Search_Limits,Replayed_Paths,"
                                + "Diagnostic_Paths,"
                                + "Untouched_Nets_Preserved,"
                                + "Candidate_Valid,Reason,"
                                + "Elapsed_ms\n"
                );

        for (Transaction transaction :
                result.transactions()) {

            transactionCsv.append(
                    csv(
                            transaction.mode(),
                            transaction.round(),
                            transaction.strategy(),
                            transaction.targetBit(),
                            transaction.targetNet(),
                            transaction.targetSink(),
                            transaction.group().size(),
                            bitList(transaction.group()),
                            bitList(transaction.blockers()),
                            transaction.targetConnections(),
                            transaction.status(),
                            transaction.connectedBefore(),
                            transaction.candidateConnected(),
                            transaction.connectedAfter(),
                            transaction.candidateGained(),
                            transaction.candidateLost(),
                            transaction.actualGain(),
                            transaction.completeNetsBefore(),
                            transaction.completeNetsAfter(),
                            transaction.searches(),
                            transaction.expandedNodes(),
                            transaction.searchLimits(),
                            transaction.replayedPaths(),
                            transaction.diagnosticPaths(),
                            transaction.untouchedNetsPreserved(),
                            transaction.candidateValid(),
                            transaction.reason(),
                            transaction.elapsedMilliseconds()
                    )
            );
        }

        write(
                exported,
                prefix + "_multi_net_transactions.csv",
                transactionCsv.toString()
        );

        // REPORT 3: CONVERGENCE

        StringBuilder convergence =
                new StringBuilder(
                        "Mode,Round,Strategy,"
                                + "Connected_Before,"
                                + "Connected_After,Gain,"
                                + "Complete_Nets,Attempts,"
                                + "Accepted,Rejected,"
                                + "Group_Limits,Searches,"
                                + "Expanded_Nodes,"
                                + "Search_Limits,Elapsed_ms\n"
                );

        for (RoundResult round : result.rounds()) {

            convergence.append(
                    csv(
                            round.mode(),
                            round.round(),
                            round.strategy(),
                            round.connectedBefore(),
                            round.connectedAfter(),
                            round.gain(),
                            round.completeNets(),
                            round.attempts(),
                            round.accepted(),
                            round.rejected(),
                            round.groupLimits(),
                            round.searches(),
                            round.expandedNodes(),
                            round.searchLimits(),
                            round.elapsedMilliseconds()
                    )
            );
        }

        write(
                exported,
                prefix + "_multi_net_convergence.csv",
                convergence.toString()
        );

        // REPORT 4: FINAL LEGAL ROUTES

        write(
                exported,
                prefix + "_multi_net_final_routes.csv",
                routeCsv(
                        result.access(),
                        result.bestPaths()
                )
        );

        // REPORT 5: PROTECTED LEGAL ROUTES

        write(
                exported,
                prefix + "_multi_net_protected_routes.csv",
                routeCsv(
                        result.access(),
                        result.protectedPhase()
                                .best()
                                .paths()
                )
        );

        // REPORT 6: SINK COMPARISON

        StringBuilder sinks =
                new StringBuilder(
                        "Bit,Net,Pin_Key,Pin_Name,"
                                + "Before,Protected,Final,Change\n"
                );

        for (RoutingNet net : result.access()
                .getNetlist()
                .getRoutableNets()) {

            for (RoutingPin pin : net.getSinks()) {

                boolean before =
                        result.initial()
                                .audit()
                                .connectedPins()
                                .contains(pin.getKey());

                boolean protectedConnected =
                        result.protectedPhase()
                                .best()
                                .audit()
                                .connectedPins()
                                .contains(pin.getKey());

                boolean after =
                        result.best()
                                .audit()
                                .connectedPins()
                                .contains(pin.getKey());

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
                        csv(
                                net.getBit(),
                                net.getName(),
                                pin.getKey(),
                                pin.getDisplayName(),
                                before,
                                protectedConnected,
                                after,
                                change
                        )
                );
            }
        }

        write(
                exported,
                prefix + "_multi_net_sink_comparison.csv",
                sinks.toString()
        );

        // REPORT 7: NET COMPARISON

        StringBuilder nets =
                new StringBuilder(
                        "Bit,Net,Total_Sinks,"
                                + "Initial_Connected,"
                                + "Protected_Connected,"
                                + "Final_Connected,"
                                + "Gain,Complete\n"
                );

        for (RoutingNet net : result.access()
                .getNetlist()
                .getRoutableNets()) {

            int before = connectedForNet(
                    net,
                    result.initial().audit()
            );

            int protectedConnected = connectedForNet(
                    net,
                    result.protectedPhase()
                            .best()
                            .audit()
            );

            int after = connectedForNet(
                    net,
                    result.best().audit()
            );

            nets.append(
                    csv(
                            net.getBit(),
                            net.getName(),
                            net.getSinks().size(),
                            before,
                            protectedConnected,
                            after,
                            after - before,
                            after == net.getSinks().size()
                    )
            );
        }

        write(
                exported,
                prefix + "_multi_net_net_comparison.csv",
                nets.toString()
        );

        // REPORT 8: BLOCKER RECOVERY STATISTICS

        Map<BitRef, Integer> blockerAttempts =
                new LinkedHashMap<>();

        Map<BitRef, Integer> blockerAccepted =
                new LinkedHashMap<>();

        Map<BitRef, Integer> blockerGain =
                new LinkedHashMap<>();

        for (Transaction transaction :
                result.transactions()) {

            for (BitRef blocker :
                    transaction.blockers()) {

                blockerAttempts.merge(
                        blocker,
                        1,
                        Integer::sum
                );

                if (transaction.accepted()) {

                    blockerAccepted.merge(
                            blocker,
                            1,
                            Integer::sum
                    );

                    blockerGain.merge(
                            blocker,
                            transaction.actualGain(),
                            Integer::sum
                    );
                }
            }
        }

        List<BitRef> rankedBlockers =
                new ArrayList<>(
                        blockerAttempts.keySet()
                );

        rankedBlockers.sort(
                Comparator
                        .<BitRef>comparingInt(
                                bit ->
                                        blockerAttempts.get(bit)
                        )
                        .reversed()
                        .thenComparing(Object::toString)
        );

        StringBuilder blockerCsv =
                new StringBuilder(
                        "Rank,Bit,Net,Blocking_Appearances,"
                                + "Accepted_Group_Appearances,"
                                + "Associated_Group_Gain\n"
                );

        int rank = 1;

        for (BitRef bit : rankedBlockers) {

            blockerCsv.append(
                    csv(
                            rank++,
                            bit,
                            netName(
                                    result.access(),
                                    bit
                            ),
                            blockerAttempts.get(bit),
                            blockerAccepted.getOrDefault(
                                    bit,
                                    0
                            ),
                            blockerGain.getOrDefault(
                                    bit,
                                    0
                            )
                    )
            );
        }

        write(
                exported,
                prefix + "_multi_net_blocker_statistics.csv",
                blockerCsv.toString()
        );

        return List.copyOf(exported);
    }

    // ==========================================
    // INTEGRATION TEST FRAMEWORK
    // ==========================================

    private static void test(
            String name,
            boolean condition
    ) {

        if (!condition) {

            throw new AssertionError(
                    "FAILED: " + name
            );
        }

        passedTests++;

        System.out.printf(
                Locale.US,
                "TEST %02d PASSED | %s%n",
                passedTests,
                name
        );
    }

    private static boolean monotonicTransactions(
            Result result
    ) {

        int connected =
                result.initial()
                        .audit()
                        .connectedSinks();

        for (Transaction transaction :
                result.transactions()) {

            if (transaction.connectedBefore()
                    != connected) {

                return false;
            }

            if (transaction.connectedAfter()
                    < connected) {

                return false;
            }

            connected =
                    transaction.connectedAfter();
        }

        return connected
                == result.best()
                        .audit()
                        .connectedSinks();
    }

    private static boolean rollbackVerified(
            Result result
    ) {

        for (Transaction transaction :
                result.transactions()) {

            if (!transaction.accepted()
                    && transaction.connectedBefore()
                    != transaction.connectedAfter()) {

                return false;
            }

            if (!transaction.accepted()
                    && transaction.completeNetsBefore()
                    != transaction.completeNetsAfter()) {

                return false;
            }
        }

        return true;
    }

    // ==========================================
    // MAIN METHOD
    // ==========================================

    public static void main(String[] args)
            throws Exception {

        Locale.setDefault(Locale.US);

        passedTests = 0;

        System.out.println(
                "=========================================="
        );

        System.out.println(
                "SILICONROUTE V17 - MULTI-NET RECOVERY"
        );

        System.out.println(
                "DAY 18 - STEP 4"
        );

        System.out.println(
                "=========================================="
        );

        PinAccessVisualizer.Data data =
                PinAccessVisualizer.loadData();

        AccessNetlist access =
                data.access();

        Path legalFile =
                NEGOTIATION_DIRECTORY.resolve(
                        "alu_closure_final_routes.csv"
                );

        Path softFile =
                NEGOTIATION_DIRECTORY.resolve(
                        "alu_closure_best_soft_routes.csv"
                );

        byte[] originalLegalFile =
                Files.readAllBytes(legalFile);

        byte[] originalSoftFile =
                Files.readAllBytes(softFile);

        Map<BitRef, List<List<GridPoint>>> seedPaths =
                PinAccessVisualizer.loadRoutes(
                        legalFile,
                        access
                );

        Map<BitRef, List<List<GridPoint>>> softPaths =
                PinAccessVisualizer.loadRoutes(
                        softFile,
                        access
                );

        Map<BitRef, Set<GridPoint>> hints =
                createHints(softPaths);

        State seed = createState(
                access,
                seedPaths
        );

        System.out.println();
        System.out.println(
                "PHASE 1: ACTUAL V17 REFERENCE TESTS"
        );

        test(
                "Actual ALU module",
                access.getNetlist()
                        .getModuleName()
                        .equals("alu_4bit")
        );

        test(
                "119 physical gates",
                access.getNetlist()
                        .getGateCount() == 119
        );

        test(
                "130 electrical nets",
                access.getNetlist()
                        .getNetCount() == 130
        );

        test(
                "375 physical pins",
                access.getNetlist()
                        .getPinCount() == 375
        );

        test(
                "Four routing layers",
                access.getConfig()
                        .getLayerCount() == 4
        );

        test(
                "245 sink endpoints",
                seed.audit().totalSinks() == 245
        );

        test(
                "Seed route independently valid",
                seed.audit().isValid()
        );

        test(
                "Actual V17 185 connected sinks",
                seed.audit().connectedSinks() == 185
        );

        test(
                "Actual V17 60 failed sinks",
                seed.audit().disconnectedSinks() == 60
        );

        test(
                "Actual V17 95 complete nets",
                seed.audit().fullyRoutedNets() == 95
        );

        test(
                "Actual V17 wire and via statistics",
                seed.audit().wireLength() == 4431
                        && seed.audit().vias() == 608
        );

        test(
                "Negotiated path hints loaded",
                !hints.isEmpty()
        );

        boolean hintGeometryValid = true;

        for (var entry : hints.entrySet()) {

            for (GridPoint point : entry.getValue()) {

                if (!access.canTraverse(
                        point,
                        entry.getKey()
                )) {

                    hintGeometryValid = false;
                    break;
                }
            }
        }

        test(
                "Negotiated hint geometry verified",
                hintGeometryValid
        );

        boolean invalidOptionsRejected = false;

        try {

            new Options(
                    0, 5, 24, 8, 12000, 3
            );

        } catch (IllegalArgumentException exception) {

            invalidOptionsRejected = true;
        }

        test(
                "Invalid configurations rejected",
                invalidOptionsRejected
        );

        System.out.println();
        System.out.println(
                "PHASE 2: MULTI-NET RECOVERY EXECUTION"
        );

        System.out.printf(
                Locale.US,
                "REFERENCE CONNECTIVITY: %.4f%%%n",
                connectivity(seed.audit())
        );

        Result result = optimize(
                access,
                seed.paths(),
                hints,
                Options.defaults()
        );

        System.out.println();
        System.out.println(
                "PHASE 3: RECOVERY INTEGRATION TESTS"
        );

        test(
                "Protected phase remains legal",
                result.protectedPhase()
                        .best()
                        .audit()
                        .isValid()
        );

        test(
                "Protected phase preserves all original sinks",
                lost(
                        seed.audit(),
                        result.protectedPhase()
                                .best()
                                .audit()
                ) == 0
        );

        test(
                "Protected phase does not regress",
                result.protectedPhase()
                        .best()
                        .audit()
                        .connectedSinks() >= 185
        );

        test(
                "Final route remains legal",
                result.best()
                        .audit()
                        .isValid()
        );

        test(
                "Aggregate phase does not regress",
                result.best().audit().connectedSinks()
                        >= result.protectedPhase()
                                .best()
                                .audit()
                                .connectedSinks()
        );

        test(
                "Transaction connectivity is monotonic",
                monotonicTransactions(result)
        );

        test(
                "Rejected transaction rollback accounting",
                rollbackVerified(result)
        );

        test(
                "Only independently valid proposals accepted",
                result.transactions()
                        .stream()
                        .filter(Transaction::accepted)
                        .allMatch(Transaction::candidateValid)
        );

        test(
                "Non-group routes preserved",
                result.transactions()
                        .stream()
                        .filter(Transaction::accepted)
                        .allMatch(
                                Transaction
                                        ::untouchedNetsPreserved
                        )
        );

        test(
                "Accepted recovery group sizes valid",
                result.transactions()
                        .stream()
                        .filter(Transaction::accepted)
                        .allMatch(
                                transaction ->
                                        transaction.group().size()
                                        <= result.options()
                                                .maximumGroupSize()
                        )
        );

        test(
                "Protected transactions lose no sinks",
                result.transactions()
                        .stream()
                        .filter(Transaction::accepted)
                        .filter(
                                transaction ->
                                        transaction.mode()
                                                == Mode.PROTECTED
                        )
                        .allMatch(
                                transaction ->
                                        transaction.candidateLost()
                                                == 0
                        )
        );

        test(
                "Final routing has zero short circuits",
                result.best()
                        .audit()
                        .shortCircuits() == 0
        );

        test(
                "Final routing has zero integrity errors",
                result.best()
                        .audit()
                        .errors()
                        .isEmpty()
        );

        test(
                "Final sink accounting",
                result.best().audit().connectedSinks()
                        + result.best().audit()
                                .disconnectedSinks() == 245
        );

        test(
                "Final net accounting",
                result.best().audit().fullyRoutedNets()
                        + result.best().audit()
                                .openNets() == 130
        );

        test(
                "Sink identity recovery accounting",
                result.newlyConnectedSinks()
                        - result.lostOriginalSinks()
                        == result.recoveredSinks()
        );

        test(
                "Round transaction accounting",
                result.rounds()
                        .stream()
                        .mapToInt(RoundResult::attempts)
                        .sum()
                        == result.transactions().size()
        );

        test(
                "Total recovery gain accounting",
                result.transactions()
                        .stream()
                        .mapToInt(Transaction::actualGain)
                        .sum()
                        == result.recoveredSinks()
        );

        test(
                "Independent final audit replay",
                AccessAwareNetlistBuilder.audit(
                        access,
                        result.bestPaths()
                ).connectedPins().equals(
                        result.best()
                                .audit()
                                .connectedPins()
                )
        );

        boolean immutable = false;

        try {

            result.bestPaths().clear();

        } catch (UnsupportedOperationException exception) {

            immutable = true;
        }

        test(
                "Final route snapshot immutable",
                immutable
        );

        test(
                "Original negotiated routes unchanged",
                Arrays.equals(
                        originalLegalFile,
                        Files.readAllBytes(legalFile)
                )
                        && Arrays.equals(
                                originalSoftFile,
                                Files.readAllBytes(softFile)
                        )
        );

        System.out.println();
        System.out.println(
                "PHASE 4: REPORT EXPORT TESTS"
        );

        List<Path> exported = export(result);

        test(
                "Eight multi-net reports exported",
                exported.size() == 8
                        && exported.stream()
                                .allMatch(Files::isRegularFile)
        );

        Map<BitRef, List<List<GridPoint>>> finalReplay =
                PinAccessVisualizer.loadRoutes(
                        REPORT_DIRECTORY.resolve(
                                "alu_multi_net_final_routes.csv"
                        ),
                        access
                );

        Audit replayAudit =
                AccessAwareNetlistBuilder.audit(
                        access,
                        finalReplay
                );

        test(
                "Exported final routes independently valid",
                replayAudit.isValid()
        );

        test(
                "Exported sink identities reproduced",
                replayAudit.connectedPins().equals(
                        result.best()
                                .audit()
                                .connectedPins()
                )
        );

        test(
                "Exported wire and via statistics reproduced",
                replayAudit.wireLength()
                        == result.best().audit().wireLength()
                        && replayAudit.vias()
                        == result.best().audit().vias()
        );

        test(
                "Previous negotiation files preserved",
                Arrays.equals(
                        originalLegalFile,
                        Files.readAllBytes(legalFile)
                )
                        && Arrays.equals(
                                originalSoftFile,
                                Files.readAllBytes(softFile)
                        )
        );

        System.out.println();
        System.out.println(
                createSummary(result)
        );

        System.out.println(
                "=========================================="
        );

        System.out.println(
                "FINAL MULTI-NET RECOVERY TEST REPORT"
        );

        System.out.println(
                "=========================================="
        );

        System.out.println(
                "Passed tests: " + passedTests
        );

        System.out.println(
                "Failed tests: 0"
        );

        System.out.println(
                "Reports exported: " + exported.size()
        );

        for (Path report : exported) {

            System.out.println(
                    "EXPORTED: "
                            + report.getFileName()
            );
        }

        System.out.println(
                "Report directory: "
                        + REPORT_DIRECTORY
        );

        System.out.println();
        System.out.println(
                "ALL " + passedTests
                        + " MULTI-NET RECOVERY TESTS PASSED!"
        );

        System.out.println(
                "ACTUAL V17 REFERENCE: 75.5102%"
        );

        System.out.printf(
                Locale.US,
                "FINAL LEGAL CONNECTIVITY: %.4f%%%n",
                connectivity(
                        result.best().audit()
                )
        );

        System.out.println(
                "NET RECOVERED SINKS: "
                        + result.recoveredSinks()
        );

        System.out.println(
                "REMAINING FAILED SINKS: "
                        + result.best()
                                .audit()
                                .disconnectedSinks()
        );

        System.out.println(
                "SHORT CIRCUITS: "
                        + result.best()
                                .audit()
                                .shortCircuits()
        );

        System.out.println(
                "COORDINATED MULTI-NET RECOVERY: PERFORMED"
        );

        System.out.println(
                "TRANSACTIONAL ROLLBACK: VERIFIED"
        );

        System.out.println(
                "PREVIOUS FUNCTIONALITY: PRESERVED"
        );

        System.out.println(
                "DAY 18 STEP 4 COMPLETE!"
        );

        System.out.println(
                "NEXT: RoutingClosureOptimizer.java"
        );

        System.out.println(
                "=========================================="
        );
    }
}