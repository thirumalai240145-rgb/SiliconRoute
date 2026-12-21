package com.siliconroute.pinaccess;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;

import java.util.*;
import java.util.stream.Collectors;

import com.siliconroute.eda.YosysCell.BitRef;
import com.siliconroute.eda.YosysDesign;
import com.siliconroute.eda.YosysNetlistImporter;

import com.siliconroute.floorplan.RealGatePlacer.PlacedGate;

import com.siliconroute.realrouting.RoutingConfig;
import com.siliconroute.realrouting.RoutingGrid;
import com.siliconroute.realrouting.RoutingPin;
import com.siliconroute.realrouting.RoutingPin.GridPoint;
import com.siliconroute.realrouting.RoutingPin.PinKey;
import com.siliconroute.realrouting.PhysicalNetlistBuilder;
import com.siliconroute.realrouting.PhysicalNetlistBuilder.PhysicalNetlist;

import com.siliconroute.placementopt.PlacementLegalizer;
import com.siliconroute.placementopt.PlacementRoutingBridge;
import com.siliconroute.placementopt.PlacementOptimizationVisualizer;

import com.siliconroute.pinaccess.PinAccessAnalyzer.PinAccess;
import com.siliconroute.pinaccess.PinAccessAnalyzer.SinkDiagnosis;
import com.siliconroute.pinaccess.PinAccessAnalyzer.FailureType;

public final class PinEscapePlanner {

    private static final Path EDA = Path.of(
            System.getProperty("user.home"),
            "Documents",
            "SiliconRoute_EDA"
    );

    private static final Path JOINT =
            EDA.resolve("joint_optimization_reports");

    private static final Path OUTPUT =
            EDA.resolve("pin_escape_reports");

    private static int passedTests = 0;

    // ==========================================
    // SEARCH OPTIONS
    // ==========================================

    public record Options(
            int maximumMoves,
            int minimumEscapeDistance,
            int maximumExpandedNodes
    ) {

        public Options {

            if (maximumMoves < 1
                    || maximumMoves > 12
                    || minimumEscapeDistance < 1
                    || minimumEscapeDistance > maximumMoves
                    || maximumExpandedNodes < 1) {

                throw new IllegalArgumentException(
                        "Invalid pin escape search options"
                );
            }
        }

        public static Options defaults() {

            return new Options(
                    6,
                    3,
                    40000
            );
        }
    }

    // ==========================================
    // ESCAPE CLASSIFICATION
    // ==========================================

    public enum EscapeStatus {

        AVAILABLE,

        CONDITIONAL_REQUIRES_RIPUP,

        NO_ESCAPE_WITHIN_LIMIT
    }

    // ==========================================
    // ESCAPE CANDIDATE
    // ==========================================

    public record EscapeCandidate(
            PinKey pin,
            BitRef bit,
            List<GridPoint> path,
            Set<BitRef> blockingBits,
            int foreignNodeHits,
            int vias,
            int staticOnwardExits,
            int availableOnwardExits
    ) {

        public EscapeCandidate {

            path = List.copyOf(path);

            blockingBits = Set.copyOf(blockingBits);

            if (path.size() < 2) {

                throw new IllegalArgumentException(
                        "Escape path requires at least two nodes"
                );
            }
        }

        public GridPoint source() {

            return path.get(0);
        }

        public GridPoint firstStep() {

            return path.get(1);
        }

        public GridPoint target() {

            return path.get(path.size() - 1);
        }

        public int moves() {

            return path.size() - 1;
        }

        public int planarMoves() {

            return moves() - vias;
        }

        public int blockerCount() {

            return blockingBits.size();
        }

        public int escapeDistance() {

            return distance(source(), target());
        }

        public EscapeStatus status() {

            return blockingBits.isEmpty()

                    ? EscapeStatus.AVAILABLE

                    : EscapeStatus.CONDITIONAL_REQUIRES_RIPUP;
        }

        public boolean immediatelyAvailable() {

            return blockingBits.isEmpty();
        }
    }

    // ==========================================
    // PIN ESCAPE PLAN
    // ==========================================

    public record PinPlan(
            PinAccess pin,
            List<EscapeCandidate> candidates,
            int expandedNodes,
            boolean searchLimitReached
    ) {

        public PinPlan {

            candidates = List.copyOf(candidates);
        }

        public Optional<EscapeCandidate> best() {

            return candidates.isEmpty()

                    ? Optional.empty()

                    : Optional.of(candidates.get(0));
        }

        public EscapeStatus status() {

            return best()
                    .map(EscapeCandidate::status)
                    .orElse(EscapeStatus.NO_ESCAPE_WITHIN_LIMIT);
        }

        public long availableCandidates() {

            return candidates.stream()

                    .filter(EscapeCandidate::immediatelyAvailable)

                    .count();
        }

        public long conditionalCandidates() {

            return candidates.size() - availableCandidates();
        }
    }

    // ==========================================
    // COMPLETE PLANNING RESULT
    // ==========================================

    public record PlanningResult(
            String module,
            Options options,
            List<PinPlan> plans,
            List<SinkDiagnosis> failedConnections,
            double elapsedMilliseconds
    ) {

        public PlanningResult {

            plans = List.copyOf(plans);

            failedConnections =
                    List.copyOf(failedConnections);
        }

        public Map<PinKey, PinPlan> planIndex() {

            Map<PinKey, PinPlan> result =
                    new LinkedHashMap<>();

            for (PinPlan plan : plans) {

                result.put(plan.pin().key(), plan);
            }

            return Collections.unmodifiableMap(result);
        }

        public long count(EscapeStatus status) {

            return plans.stream()

                    .filter(plan -> plan.status() == status)

                    .count();
        }

        public int totalCandidates() {

            return plans.stream()

                    .mapToInt(plan -> plan.candidates().size())

                    .sum();
        }

        public long availableCandidates() {

            return plans.stream()

                    .mapToLong(PinPlan::availableCandidates)

                    .sum();
        }

        public long conditionalCandidates() {

            return totalCandidates() - availableCandidates();
        }

        public long expandedNodes() {

            return plans.stream()

                    .mapToLong(PinPlan::expandedNodes)

                    .sum();
        }

        public long searchLimitCount() {

            return plans.stream()

                    .filter(PinPlan::searchLimitReached)

                    .count();
        }
    }

    // ==========================================
    // DETERMINISTIC RANKING
    // ==========================================

    private static final Comparator<GridPoint> POINT_ORDER =

            Comparator.comparingInt(GridPoint::layer)

                    .thenComparingInt(GridPoint::y)

                    .thenComparingInt(GridPoint::x);

    private static final Comparator<EscapeCandidate>
            CANDIDATE_ORDER =

            Comparator.comparingInt(
                    EscapeCandidate::blockerCount
            )

            .thenComparingInt(
                    EscapeCandidate::foreignNodeHits
            )

            .thenComparingInt(
                    EscapeCandidate::moves
            )

            .thenComparingInt(
                    EscapeCandidate::vias
            )

            .thenComparingInt(
                    candidate ->
                            -candidate.availableOnwardExits()
            )

            .thenComparing(
                    candidate -> candidate.path().toString()
            );

    // ==========================================
    // GEOMETRY UTILITIES
    // ==========================================

    private static int distance(
            GridPoint a,
            GridPoint b
    ) {

        return Math.abs(a.x() - b.x())

                + Math.abs(a.y() - b.y())

                + Math.abs(a.layer() - b.layer());
    }

    private static boolean legalStep(
            RoutingConfig config,
            GridPoint from,
            GridPoint to
    ) {

        return distance(from, to) == 1

                && config.canMove(

                        from.x(),
                        from.y(),
                        from.layer(),

                        to.x(),
                        to.y(),
                        to.layer()
                );
    }

    private static int countVias(
            List<GridPoint> path
    ) {

        int vias = 0;

        for (int i = 1; i < path.size(); i++) {

            if (path.get(i).layer()

                    != path.get(i - 1).layer()) {

                vias++;
            }
        }

        return vias;
    }

    // ==========================================
    // READ-ONLY SEARCH CONTEXT
    // ==========================================

    private static final class SearchContext {

        private final RoutingGrid staticGrid;

        private final RoutingConfig config;

        private final Map<GridPoint, RoutingPin> pins;

        private final Map<GridPoint, BitRef> owners;

        private SearchContext(
                PhysicalNetlist netlist,
                RoutingGrid occupiedGrid
        ) {

            this.staticGrid =
                    RoutingGrid.fromPhysicalNetlist(netlist);

            this.config = netlist.getConfig();

            this.pins =
                    Map.copyOf(netlist.getLocationIndex());

            this.owners =
                    Map.copyOf(occupiedGrid.getWireOwners());
        }

        private boolean permitted(
                GridPoint point,
                PinAccess pin
        ) {

            if (!config.isValidNode(

                    point.x(),
                    point.y(),
                    point.layer())) {

                return false;
            }

            RoutingPin other = pins.get(point);

            // Protect every other physical pin, including
            // same-net pins, during local escape planning.

            if (other != null

                    && !other.getKey().equals(pin.key())) {

                return false;
            }

            return staticGrid.canTraverse(
                    point,
                    pin.bit()
            );
        }

        private boolean foreignWire(
                GridPoint point,
                BitRef bit
        ) {

            BitRef owner = owners.get(point);

            return owner != null

                    && !owner.equals(bit);
        }

        private List<GridPoint> neighbors(
                GridPoint point,
                PinAccess pin
        ) {

            List<GridPoint> result =
                    new ArrayList<>();

            for (GridPoint next :

                    staticGrid.getNeighbors(point)) {

                if (legalStep(config, point, next)

                        && permitted(next, pin)) {

                    result.add(next);
                }
            }

            result.sort(POINT_ORDER);

            return result;
        }
    }

    // ==========================================
    // BOUNDED ESCAPE SEARCH
    // ==========================================

    private static final class LocalSearch {

        private final SearchContext context;

        private final PinAccess pin;

        private final Options options;

        private final Map<GridPoint, EscapeCandidate>
                bestByFirstStep = new LinkedHashMap<>();

        private int expandedNodes;

        private boolean limitReached;

        private LocalSearch(
                SearchContext context,
                PinAccess pin,
                Options options
        ) {

            this.context = context;

            this.pin = pin;

            this.options = options;
        }

        private PinPlan execute() {

            List<GridPoint> path =
                    new ArrayList<>();

            path.add(pin.location());

            if (context.permitted(pin.location(), pin)) {

                visit(path);
            }

            List<EscapeCandidate> candidates =
                    new ArrayList<>(
                            bestByFirstStep.values()
                    );

            candidates.sort(CANDIDATE_ORDER);

            return new PinPlan(

                    pin,

                    candidates,

                    expandedNodes,

                    limitReached
            );
        }

        private void visit(
                List<GridPoint> path
        ) {

            if (expandedNodes >=
                    options.maximumExpandedNodes()) {

                limitReached = true;

                return;
            }

            expandedNodes++;

            GridPoint current =
                    path.get(path.size() - 1);

            int moves = path.size() - 1;

            if (moves > 0

                    && distance(pin.location(), current)

                    >= options.minimumEscapeDistance()

                    && !context.pins.containsKey(current)) {

                int staticOnward = 0;

                int availableOnward = 0;

                for (GridPoint next :

                        context.neighbors(current, pin)) {

                    if (path.contains(next)) {

                        continue;
                    }

                    staticOnward++;

                    if (!context.foreignWire(

                            next,
                            pin.bit())) {

                        availableOnward++;
                    }
                }

                if (staticOnward > 0) {

                    registerCandidate(

                            path,

                            staticOnward,

                            availableOnward
                    );

                    // A longer extension cannot improve
                    // blocker count, foreign hits or length.

                    return;
                }
            }

            if (moves >= options.maximumMoves()) {

                return;
            }

            for (GridPoint next :

                    context.neighbors(current, pin)) {

                if (path.contains(next)) {

                    continue;
                }

                path.add(next);

                visit(path);

                path.remove(path.size() - 1);

                if (limitReached) {

                    break;
                }
            }
        }

        private void registerCandidate(
                List<GridPoint> path,
                int staticOnward,
                int availableOnward
        ) {

            Set<BitRef> blockers =
                    new LinkedHashSet<>();

            int hits = 0;

            for (GridPoint point : path) {

                BitRef owner =
                        context.owners.get(point);

                if (owner != null

                        && !owner.equals(pin.bit())) {

                    blockers.add(owner);

                    hits++;
                }
            }

            EscapeCandidate candidate =
                    new EscapeCandidate(

                            pin.key(),

                            pin.bit(),

                            path,

                            blockers,

                            hits,

                            countVias(path),

                            staticOnward,

                            availableOnward
                    );

            GridPoint first =
                    candidate.firstStep();

            EscapeCandidate previous =
                    bestByFirstStep.get(first);

            if (previous == null

                    || CANDIDATE_ORDER.compare(

                            candidate,

                            previous

                    ) < 0) {

                bestByFirstStep.put(
                        first,
                        candidate
                );
            }
        }
    }

    // ==========================================
    // PUBLIC PLANNING API
    // ==========================================

    private final Options options;

    public PinEscapePlanner() {

        this(Options.defaults());
    }

    public PinEscapePlanner(
            Options options
    ) {

        this.options =
                Objects.requireNonNull(options);
    }

    public PlanningResult plan(
            PhysicalNetlist netlist,
            RoutingGrid occupiedGrid,
            PinAccessAnalyzer.Result analysis
    ) {

        Objects.requireNonNull(netlist);

        Objects.requireNonNull(occupiedGrid);

        Objects.requireNonNull(analysis);

        if (!netlist.getModuleName()
                .equals(analysis.module())) {

            throw new IllegalArgumentException(
                    "Pin analysis module mismatch"
            );
        }

        long start = System.nanoTime();

        SearchContext context =
                new SearchContext(
                        netlist,
                        occupiedGrid
                );

        List<SinkDiagnosis> failures =
                analysis.sinks().stream()

                .filter(sink -> !sink.connected())

                .toList();

        Set<PinKey> targets =
                new LinkedHashSet<>();

        for (SinkDiagnosis failure : failures) {

            targets.add(failure.driver());

            targets.add(failure.sink());
        }

        Map<PinKey, PinAccess> pinIndex =
                analysis.pinIndex();

        List<PinAccess> orderedPins =
                new ArrayList<>();

        for (PinKey key : targets) {

            PinAccess pin = pinIndex.get(key);

            if (pin == null) {

                throw new IllegalStateException(
                        "Missing pin access record: " + key
                );
            }

            RoutingPin physicalPin =
                    netlist.getPinIndex().get(key);

            if (physicalPin == null

                    || !physicalPin.getLocation()
                    .equals(pin.location())

                    || !physicalPin.getBit()
                    .equals(pin.bit())) {

                throw new IllegalStateException(
                        "Physical pin identity mismatch: "
                                + key
                );
            }

            orderedPins.add(pin);
        }

        orderedPins.sort(

                Comparator.comparingDouble(
                        PinAccess::priorityScore
                )

                .reversed()

                .thenComparing(
                        pin -> pin.key().toString()
                )
        );

        List<PinPlan> plans =
                new ArrayList<>();

        for (PinAccess pin : orderedPins) {

            LocalSearch search =
                    new LocalSearch(

                            context,

                            pin,

                            options
                    );

            plans.add(search.execute());
        }

        double elapsed =

                (System.nanoTime() - start)

                / 1_000_000.0;

        return new PlanningResult(

                netlist.getModuleName(),

                options,

                plans,

                failures,

                elapsed
        );
    }

    // ==========================================
    // INDEPENDENT PATH VERIFICATION
    // ==========================================

    public static boolean verifyCandidate(
            EscapeCandidate candidate,
            PhysicalNetlist netlist,
            RoutingGrid occupiedGrid,
            Options options
    ) {

        SearchContext context =
                new SearchContext(
                        netlist,
                        occupiedGrid
                );

        return verifyCandidate(
                candidate,
                netlist,
                context,
                options
        );
    }

    private static boolean verifyCandidate(
            EscapeCandidate candidate,
            PhysicalNetlist netlist,
            SearchContext context,
            Options options
    ) {

        RoutingPin pin =
                netlist.getPinIndex()
                .get(candidate.pin());

        if (pin == null

                || !pin.getBit().equals(candidate.bit())

                || !pin.getLocation()
                .equals(candidate.source())) {

            return false;
        }

        if (candidate.moves() >
                options.maximumMoves()

                || candidate.escapeDistance() <
                options.minimumEscapeDistance()

                || context.pins.containsKey(
                        candidate.target())

                || new HashSet<>(candidate.path()).size()

                != candidate.path().size()) {

            return false;
        }

        Set<BitRef> actualBlockers =
                new HashSet<>();

        int actualHits = 0;

        int actualVias = 0;

        List<GridPoint> path =
                candidate.path();

        for (int i = 0; i < path.size(); i++) {

            GridPoint point = path.get(i);

            if (!context.config.isValidNode(

                    point.x(),
                    point.y(),
                    point.layer())

                    || !context.staticGrid.canTraverse(

                            point,

                            candidate.bit())) {

                return false;
            }

            RoutingPin occupyingPin =
                    context.pins.get(point);

            if (occupyingPin != null

                    && !occupyingPin.getKey()
                    .equals(candidate.pin())) {

                return false;
            }

            BitRef owner =
                    context.owners.get(point);

            if (owner != null

                    && !owner.equals(candidate.bit())) {

                actualBlockers.add(owner);

                actualHits++;
            }

            if (i > 0) {

                GridPoint previous =
                        path.get(i - 1);

                if (!legalStep(

                        context.config,

                        previous,

                        point)) {

                    return false;
                }

                if (previous.layer() != point.layer()) {

                    actualVias++;
                }
            }
        }

        int staticOnward = 0;

        int availableOnward = 0;

        for (GridPoint next :

                context.staticGrid.getNeighbors(
                        candidate.target())) {

            if (path.contains(next)

                    || !legalStep(

                            context.config,

                            candidate.target(),

                            next)

                    || !context.staticGrid.canTraverse(

                            next,

                            candidate.bit())

                    || context.pins.containsKey(next)) {

                continue;
            }

            staticOnward++;

            if (!context.foreignWire(
                    next,
                    candidate.bit())) {

                availableOnward++;
            }
        }

        return actualBlockers.equals(

                        candidate.blockingBits())

                && actualHits ==
                        candidate.foreignNodeHits()

                && actualVias == candidate.vias()

                && staticOnward > 0

                && staticOnward ==
                        candidate.staticOnwardExits()

                && availableOnward ==
                        candidate.availableOnwardExits();
    }

    // ==========================================
    // BLOCKING NET ANALYSIS
    // ==========================================

    private static final class BlockerStatistics {

        private final BitRef bit;

        private final Set<PinKey> affectedPins =
                new LinkedHashSet<>();

        private final Set<PinKey> affectedSinks =
                new LinkedHashSet<>();

        private final Set<PinKey> preferredPins =
                new LinkedHashSet<>();

        private int candidateHits;

        private int foreignNodeHits;

        private BlockerStatistics(BitRef bit) {

            this.bit = bit;
        }
    }

    private static List<BlockerStatistics>
            rankBlockers(
                    PlanningResult result
            ) {

        Map<PinKey, Set<PinKey>> affected =
                new LinkedHashMap<>();

        for (SinkDiagnosis failure :
                result.failedConnections()) {

            affected.computeIfAbsent(

                    failure.driver(),

                    key -> new LinkedHashSet<>()

            ).add(failure.sink());

            affected.computeIfAbsent(

                    failure.sink(),

                    key -> new LinkedHashSet<>()

            ).add(failure.sink());
        }

        Map<BitRef, BlockerStatistics> ranking =
                new LinkedHashMap<>();

        for (PinPlan plan : result.plans()) {

            for (int i = 0;
                    i < plan.candidates().size();
                    i++) {

                EscapeCandidate candidate =
                        plan.candidates().get(i);

                for (BitRef blocker :

                        candidate.blockingBits()) {

                    BlockerStatistics stats =
                            ranking.computeIfAbsent(

                                    blocker,

                                    BlockerStatistics::new
                            );

                    stats.affectedPins.add(

                            plan.pin().key()
                    );

                    stats.affectedSinks.addAll(

                            affected.getOrDefault(

                                    plan.pin().key(),

                                    Collections.emptySet()
                            )
                    );

                    stats.candidateHits++;

                    if (i == 0) {

                        stats.preferredPins.add(

                                plan.pin().key()
                        );
                    }
                }
            }
        }

        List<BlockerStatistics> resultList =
                new ArrayList<>(ranking.values());

        resultList.sort(

                Comparator.comparingInt(

                        (BlockerStatistics stats) ->

                        stats.preferredPins.size()
                )

                .reversed()

                .thenComparing(

                        Comparator.comparingInt(

                                (BlockerStatistics stats) ->

                                stats.affectedSinks.size()
                        )

                        .reversed()
                )

                .thenComparing(

                        stats -> stats.bit.toString()
                )
        );

        return resultList;
    }

    // ==========================================
    // CSV UTILITIES
    // ==========================================

    private static String csv(
            Object... values
    ) {

        StringJoiner line =
                new StringJoiner(",");

        for (Object value : values) {

            String text =
                    String.valueOf(value);

            line.add(

                    "\""

                    + text.replace("\"", "\"\"")

                    + "\""
            );
        }

        return line.toString();
    }

    private static String blockerList(
            Set<BitRef> blockers
    ) {

        return blockers.stream()

                .map(Object::toString)

                .sorted()

                .collect(
                        Collectors.joining(";")
                );
    }

    private static String netName(
            PhysicalNetlist netlist,
            BitRef bit
    ) {

        var net =
                netlist.getNetIndex().get(bit);

        return net == null

                ? bit.toString()

                : net.getName();
    }

    private static String percentage(
            double value
    ) {

        return String.format(

                Locale.US,

                "%.4f%%",

                value
        );
    }

    // ==========================================
    // SUMMARY REPORT
    // ==========================================

    private static String createSummary(
            PlanningResult result,
            PhysicalNetlist netlist,
            PinAccessAnalyzer.Result analysis
    ) {

        StringBuilder report =
                new StringBuilder();

        report.append(
                "==========================================\n"
        );

        report.append(
                "SILICONROUTE V16 - PIN ESCAPE PLANNER\n"
        );

        report.append(
                "==========================================\n\n"
        );

        report.append("Module: ")
                .append(result.module())
                .append('\n');

        report.append("Physical pins: ")
                .append(netlist.getPinCount())
                .append('\n');

        report.append("Electrical nets: ")
                .append(netlist.getNetCount())
                .append('\n');

        report.append("Metal layers: ")
                .append(netlist.getConfig()
                        .getLayerCount())
                .append('\n');

        report.append("Connected sinks: ")
                .append(analysis.connectedSinks())
                .append('\n');

        report.append("Disconnected sinks: ")
                .append(analysis.failedSinks())
                .append('\n');

        report.append("Reference connectivity: ")
                .append(
                        percentage(
                                100.0
                                * analysis.connectedSinks()

                                / analysis.sinks().size()
                        )
                )
                .append("\n\n");

        report.append("SEARCH PARAMETERS\n");

        report.append(
                "------------------------------------------\n"
        );

        report.append("Maximum path moves: ")
                .append(result.options()
                        .maximumMoves())
                .append('\n');

        report.append("Minimum escape distance: ")
                .append(result.options()
                        .minimumEscapeDistance())
                .append('\n');

        report.append("Maximum expansions per pin: ")
                .append(result.options()
                        .maximumExpandedNodes())
                .append("\n\n");

        report.append("PIN ESCAPE RESULTS\n");

        report.append(
                "------------------------------------------\n"
        );

        report.append("Failed connections examined: ")
                .append(result.failedConnections().size())
                .append('\n');

        report.append("Unique target pins: ")
                .append(result.plans().size())
                .append('\n');

        for (EscapeStatus status :
                EscapeStatus.values()) {

            report.append(status)
                    .append(": ")
                    .append(result.count(status))
                    .append('\n');
        }

        report.append("Total directional candidates: ")
                .append(result.totalCandidates())
                .append('\n');

        report.append("Immediately available candidates: ")
                .append(result.availableCandidates())
                .append('\n');

        report.append("Conditional candidates: ")
                .append(result.conditionalCandidates())
                .append('\n');

        report.append("Expanded local search nodes: ")
                .append(result.expandedNodes())
                .append('\n');

        report.append("Search limits reached: ")
                .append(result.searchLimitCount())
                .append("\n\n");

        List<BlockerStatistics> blockers =
                rankBlockers(result);

        report.append("TOP ESCAPE BLOCKING NETS\n");

        report.append(
                "------------------------------------------\n"
        );

        for (int i = 0;

                i < Math.min(10, blockers.size());

                i++) {

            BlockerStatistics stats =
                    blockers.get(i);

            report.append(i + 1)
                    .append(". ")

                    .append(netName(netlist, stats.bit))

                    .append(" | Target pins=")
                    .append(stats.affectedPins.size())

                    .append(" | Associated failures=")
                    .append(stats.affectedSinks.size())

                    .append(" | Preferred paths=")
                    .append(stats.preferredPins.size())

                    .append('\n');
        }

        Map<PinKey, PinPlan> index =
                result.planIndex();

        int bothAvailable = 0;

        int bothHaveCandidates = 0;

        for (SinkDiagnosis sink :
                result.failedConnections()) {

            PinPlan driver = index.get(sink.driver());

            PinPlan receiver = index.get(sink.sink());

            if (driver.best().isPresent()

                    && receiver.best().isPresent()) {

                bothHaveCandidates++;
            }

            if (driver.status() ==
                    EscapeStatus.AVAILABLE

                    && receiver.status() ==
                    EscapeStatus.AVAILABLE) {

                bothAvailable++;
            }
        }

        report.append("\nFAILED CONNECTION COVERAGE\n");

        report.append(
                "------------------------------------------\n"
        );

        report.append("Both endpoints have candidates: ")
                .append(bothHaveCandidates)
                .append('\n');

        report.append("Both endpoints have available paths: ")
                .append(bothAvailable)
                .append('\n');

        report.append("Escapes committed to routing grid: 0\n");

        report.append(
                "\nFINAL PLANNING STATUS\n"
        );

        report.append(
                "------------------------------------------\n"
        );

        report.append(
                "Pin relocation: NOT PERFORMED\n"
        );

        report.append(
                "Foreign wire removal: NOT PERFORMED\n"
        );

        report.append(
                "Original routing: PRESERVED\n"
        );

        report.append(
                "Full sink recovery: NOT PERFORMED\n"
        );

        report.append(
                "Candidates are local paths, not full connections.\n"
        );

        report.append(
                "Conditional paths require blocker removal and revalidation.\n"
        );

        report.append(
                "Search retains the best path per first exit.\n"
        );

        report.append(
                "Manufacturing sign-off: NOT PERFORMED\n"
        );

        report.append(
                String.format(

                        Locale.US,

                        "Planning time: %.3f ms%n",

                        result.elapsedMilliseconds()
                )
        );

        return report.toString();
    }

    // ==========================================
    // EXPORT REPORTS
    // ==========================================

    public static List<Path> export(
            PlanningResult result,
            PhysicalNetlist netlist,
            PinAccessAnalyzer.Result analysis
    ) throws IOException {

        Files.createDirectories(OUTPUT);

        List<Path> exported =
                new ArrayList<>();

        Path summary =
                OUTPUT.resolve(
                        "alu_pin_escape_summary.txt"
                );

        Files.writeString(

                summary,

                createSummary(
                        result,
                        netlist,
                        analysis
                ),

                StandardCharsets.UTF_8
        );

        exported.add(summary);

        List<String> plans =
                new ArrayList<>();

        plans.add(

                "Pin_Key,Owner,Net,Source_X,Source_Y,"
                + "Source_Layer,Static_Exits,Available_Exits,"
                + "Status,Candidates,Available_Candidates,"
                + "Conditional_Candidates,Expanded_Nodes,"
                + "Search_Limit"
        );

        List<String> candidates =
                new ArrayList<>();

        candidates.add(

                "Pin_Key,Net,Bit,Candidate_Rank,Status,"
                + "Target_X,Target_Y,Target_Layer,"
                + "Moves,Planar_Moves,Vias,Escape_Distance,"
                + "Blocker_Count,Blocking_Bits,Foreign_Hits,"
                + "Static_Onward_Exits,Available_Onward_Exits"
        );

        List<String> points =
                new ArrayList<>();

        points.add(

                "Pin_Key,Bit,Candidate_Rank,"
                + "Point_Index,X,Y,Layer"
        );

        for (PinPlan plan : result.plans()) {

            PinAccess pin = plan.pin();

            plans.add(

                    csv(

                            pin.key(),

                            pin.owner(),

                            pin.netName(),

                            pin.location().x(),

                            pin.location().y(),

                            pin.location().layer(),

                            pin.staticExits(),

                            pin.availableExits(),

                            plan.status(),

                            plan.candidates().size(),

                            plan.availableCandidates(),

                            plan.conditionalCandidates(),

                            plan.expandedNodes(),

                            plan.searchLimitReached()
                    )
            );

            for (int i = 0;
                    i < plan.candidates().size();
                    i++) {

                EscapeCandidate candidate =
                        plan.candidates().get(i);

                GridPoint target =
                        candidate.target();

                candidates.add(

                        csv(

                                pin.key(),

                                pin.netName(),

                                pin.bit(),

                                i + 1,

                                candidate.status(),

                                target.x(),

                                target.y(),

                                target.layer(),

                                candidate.moves(),

                                candidate.planarMoves(),

                                candidate.vias(),

                                candidate.escapeDistance(),

                                candidate.blockerCount(),

                                blockerList(
                                        candidate.blockingBits()
                                ),

                                candidate.foreignNodeHits(),

                                candidate.staticOnwardExits(),

                                candidate.availableOnwardExits()
                        )
                );

                for (int j = 0;
                        j < candidate.path().size();
                        j++) {

                    GridPoint point =
                            candidate.path().get(j);

                    points.add(

                            csv(

                                    pin.key(),

                                    pin.bit(),

                                    i + 1,

                                    j,

                                    point.x(),

                                    point.y(),

                                    point.layer()
                            )
                    );
                }
            }
        }

        writeCsv(

                exported,

                "alu_pin_escape_plans.csv",

                plans
        );

        writeCsv(

                exported,

                "alu_pin_escape_candidates.csv",

                candidates
        );

        writeCsv(

                exported,

                "alu_pin_escape_path_points.csv",

                points
        );

        List<String> blockerRows =
                new ArrayList<>();

        blockerRows.add(

                "Rank,Bit,Net,Affected_Target_Pins,"
                + "Associated_Failed_Sinks,"
                + "Preferred_Paths,Candidate_Hits"
        );

        List<BlockerStatistics> ranked =
                rankBlockers(result);

        for (int i = 0; i < ranked.size(); i++) {

            BlockerStatistics stats =
                    ranked.get(i);

            blockerRows.add(

                    csv(

                            i + 1,

                            stats.bit,

                            netName(netlist, stats.bit),

                            stats.affectedPins.size(),

                            stats.affectedSinks.size(),

                            stats.preferredPins.size(),

                            stats.candidateHits
                    )
            );
        }

        writeCsv(

                exported,

                "alu_pin_escape_blockers.csv",

                blockerRows
        );

        List<String> connections =
                new ArrayList<>();

        connections.add(

                "Net,Bit,Driver_Pin,Sink_Pin,"
                + "Failure_Type,Driver_Escape_Status,"
                + "Sink_Escape_Status,"
                + "Driver_Candidates,Sink_Candidates"
        );

        Map<PinKey, PinPlan> index =
                result.planIndex();

        for (SinkDiagnosis failure :

                result.failedConnections()) {

            PinPlan driver =
                    index.get(failure.driver());

            PinPlan sink =
                    index.get(failure.sink());

            connections.add(

                    csv(

                            failure.netName(),

                            failure.bit(),

                            failure.driver(),

                            failure.sink(),

                            failure.type(),

                            driver.status(),

                            sink.status(),

                            driver.candidates().size(),

                            sink.candidates().size()
                    )
            );
        }

        writeCsv(

                exported,

                "alu_failed_connection_escape_coverage.csv",

                connections
        );

        return List.copyOf(exported);
    }

    private static void writeCsv(
            List<Path> exported,
            String filename,
            List<String> rows
    ) throws IOException {

        Path file =
                OUTPUT.resolve(filename);

        Files.write(

                file,

                rows,

                StandardCharsets.UTF_8
        );

        exported.add(file);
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

    private static boolean immutableList(
            List<?> list
    ) {

        try {

            list.add(null);

            list.remove(list.size() - 1);

            return false;

        } catch (UnsupportedOperationException ex) {

            return true;
        }
    }

    private static boolean validOptionsRejected() {

        try {

            new Options(2, 3, 100);

            return false;

        } catch (IllegalArgumentException ex) {

            return true;
        }
    }

    // ==========================================
    // MAIN INTEGRATION TEST
    // ==========================================

    public static void main(
            String[] args
    ) throws Exception {

        passedTests = 0;

        System.out.println(
                "=========================================="
        );

        System.out.println(
                "SILICONROUTE V16 - PIN ESCAPE PLANNER"
        );

        System.out.println(
                "DAY 17 - STEP 2"
        );

        System.out.println(
                "=========================================="
        );

        long start = System.nanoTime();

        // Preserve the actual V15 report.

        Path previousReport = JOINT.resolve(

                "alu_joint_optimization_summary.txt"
        );

        byte[] previousBytes =
                Files.readAllBytes(previousReport);

        // Load the verified V15 dashboard data.

        PlacementOptimizationVisualizer.Data data =

                PlacementOptimizationVisualizer.loadData();

        // Import actual Yosys hardware.

        YosysDesign alu =

                new YosysNetlistImporter()

                .importNetlist(

                        EDA.resolve("alu_4bit.json")
                );

        PhysicalNetlist automatic =

                PhysicalNetlistBuilder.build(alu);

        RoutingConfig config =

                automatic.getConfig()

                .withLayerCount(4)

                .withSearchLimits(250000, 4);

        PhysicalNetlist reference =

                PhysicalNetlistBuilder.build(
                        alu,
                        config
                );

        // Reconstruct the exact optimized placement.

        List<PlacedGate> selectedPlacement =

                PlacementLegalizer.loadPlacement(

                        JOINT.resolve(
                                "alu_joint_selected_placement.csv"
                        ),

                        reference.getPlacedGates()
                );

        PhysicalNetlist selected =

                new PlacementRoutingBridge()

                .rebuild(

                        alu,

                        reference,

                        selectedPlacement
                );

        // Replay the actual validated V15 routes.

        RoutingGrid occupied =

                PinAccessAnalyzer.replay(

                        selected,

                        data.selected()
                );

        Set<String> connectedNames =

                data.selected()

                .audit()

                .connectedPins();

        Set<PinKey> connected =
                new LinkedHashSet<>();

        for (RoutingPin pin :

                selected.getPins()) {

            if (connectedNames.contains(

                    pin.getKey().toString())) {

                connected.add(pin.getKey());
            }
        }

        Map<GridPoint, BitRef> originalOwners =

                Map.copyOf(
                        occupied.getWireOwners()
                );

        Set<GridPoint> originalObstacles =

                Set.copyOf(
                        occupied.getObstacles()
                );

        Map<PinKey, RoutingPin> originalPins =

                Map.copyOf(
                        selected.getPinIndex()
                );

        PinAccessAnalyzer analyzer =
                new PinAccessAnalyzer();

        PinAccessAnalyzer.Result analysis =

                analyzer.analyze(

                        "OPTIMIZED",

                        selected,

                        occupied,

                        connected
                );

        PinEscapePlanner planner =
                new PinEscapePlanner();

        PlanningResult result =

                planner.plan(

                        selected,

                        occupied,

                        analysis
                );

        System.out.println(
                "\nRUNNING PIN ESCAPE INTEGRATION TESTS\n"
        );

        // TEST 01

        check(

                selected.getGateCount() == 119

                && selected.getNetCount() == 130

                && selected.getPinCount() == 375,

                "Actual ALU physical inventory preserved"
        );

        // TEST 02

        check(

                config.getLayerCount() == 4,

                "Four-layer routing configuration"
        );

        // TEST 03

        check(

                analysis.connectedSinks() == 137

                && analysis.failedSinks() == 108,

                "Actual V15 connectivity reference"
        );

        // TEST 04

        check(

                analysis.count(

                        FailureType.DRIVER_OCCUPANCY_ISOLATED

                ) == 56

                && analysis.count(

                        FailureType.SINK_OCCUPANCY_ISOLATED

                ) == 22

                && analysis.count(

                        FailureType.GLOBAL_OCCUPANCY_CONFLICT

                ) == 30,

                "Actual failure classification reproduced"
        );

        // TEST 05

        check(

                analysis.staticIsolatedPins() == 0

                && analysis.occupancyIsolatedPins() == 71,

                "Actual pin isolation statistics"
        );

        // TEST 06

        check(

                analysis.sinks().stream()

                .filter(sink -> !sink.connected())

                .allMatch(SinkDiagnosis::staticReachable),

                "All failed sinks statically reachable"
        );

        // TEST 07

        check(

                occupied.validateGrid().isEmpty(),

                "Reference routing grid valid"
        );

        // TEST 08

        check(

                validOptionsRejected(),

                "Invalid search parameters rejected"
        );

        // TEST 09

        check(

                result.failedConnections().size() == 108,

                "All 108 failed connections examined"
        );

        Set<PinKey> expectedTargets =
                new HashSet<>();

        for (SinkDiagnosis failure :

                result.failedConnections()) {

            expectedTargets.add(failure.driver());

            expectedTargets.add(failure.sink());
        }

        Map<PinKey, PinPlan> index =
                result.planIndex();

        // TEST 10

        check(

                index.keySet().equals(expectedTargets),

                "Every failed endpoint included"
        );

        // TEST 11

        check(

                result.plans().size() ==
                        expectedTargets.size(),

                "Duplicate target pins eliminated"
        );

        // TEST 12

        check(

                result.plans().stream()

                .allMatch(plan ->

                        selected.getPinIndex()

                        .containsKey(plan.pin().key())),

                "Physical pin identities preserved"
        );

        // TEST 13

        check(

                result.plans().stream()

                .allMatch(plan ->

                        plan.candidates().stream()

                        .map(EscapeCandidate::firstStep)

                        .distinct()

                        .count()

                        == plan.candidates().size()),

                "Distinct first-exit alternatives"
        );

        // TEST 14

        boolean rankingValid = true;

        for (PinPlan plan : result.plans()) {

            for (int i = 1;
                    i < plan.candidates().size();
                    i++) {

                if (CANDIDATE_ORDER.compare(

                        plan.candidates().get(i - 1),

                        plan.candidates().get(i)

                ) > 0) {

                    rankingValid = false;
                }
            }
        }

        check(

                rankingValid,

                "Candidate ranking order verified"
        );

        // TEST 15

        SearchContext validationContext =

                new SearchContext(
                        selected,
                        occupied
                );

        boolean candidatesValid = true;

        for (PinPlan plan : result.plans()) {

            for (EscapeCandidate candidate :

                    plan.candidates()) {

                if (!verifyCandidate(

                        candidate,

                        selected,

                        validationContext,

                        result.options())) {

                    candidatesValid = false;
                }
            }
        }

        check(

                candidatesValid

                && result.totalCandidates() > 0,

                "Independent escape path validation"
        );

        // TEST 16

        check(

                result.plans().stream()

                .flatMap(plan ->
                        plan.candidates().stream())

                .noneMatch(candidate ->

                        candidate.blockingBits()

                        .contains(candidate.bit())),

                "Same-net wires never classified as blockers"
        );

        // TEST 17

        check(

                result.plans().stream()

                .filter(plan ->

                        plan.pin().availableExits() == 0)

                .noneMatch(plan ->

                        plan.status() ==
                                EscapeStatus.AVAILABLE),

                "Occupancy-isolated pins require recovery"
        );

        // TEST 18

        check(

                result.availableCandidates()

                + result.conditionalCandidates()

                == result.totalCandidates(),

                "Candidate classification accounting"
        );

        // TEST 19

        long classifiedPlans = 0;

        for (EscapeStatus status :
                EscapeStatus.values()) {

            classifiedPlans += result.count(status);
        }

        check(

                classifiedPlans ==
                        result.plans().size(),

                "Target pin classification accounting"
        );

        // TEST 20

        check(

                result.plans().stream()

                .allMatch(plan ->

                        plan.expandedNodes()

                        <= result.options()

                        .maximumExpandedNodes()),

                "Bounded search expansion limits"
        );

        // TEST 21

        check(

                result.conditionalCandidates() > 0

                && !rankBlockers(result).isEmpty(),

                "Actual escape blocking nets identified"
        );

        // TEST 22

        PinPlan sample =
                result.plans().get(0);

        PinPlan repeated =

                new LocalSearch(

                        validationContext,

                        sample.pin(),

                        result.options()

                ).execute();

        check(

                sample.equals(repeated),

                "Deterministic escape planning"
        );

        // TEST 23

        check(

                immutableList(result.plans())

                && immutableList(sample.candidates()),

                "Immutable planning results"
        );

        // TEST 24

        check(

                originalOwners.equals(

                        occupied.getWireOwners())

                && originalObstacles.equals(

                        occupied.getObstacles()),

                "Original wire ownership and obstacles preserved"
        );

        // TEST 25

        check(

                originalPins.equals(

                        selected.getPinIndex())

                && occupied.validateGrid().isEmpty(),

                "Physical pins and routing integrity preserved"
        );

        List<Path> reports =

                export(

                        result,

                        selected,

                        analysis
                );

        // TEST 26

        check(

                reports.size() == 6

                && reports.stream()

                .allMatch(Files::isRegularFile),

                "Six new escape reports exported"
        );

        // TEST 27

        check(

                Files.readAllLines(

                        OUTPUT.resolve(

                            "alu_failed_connection_escape_coverage.csv"

                        )

                ).size() == 109,

                "All failed connection export records verified"
        );

        // TEST 28

        check(

                Arrays.equals(

                        previousBytes,

                        Files.readAllBytes(previousReport)),

                "Previous V15 reports preserved"
        );

        System.out.println();

        System.out.println(

                createSummary(

                        result,

                        selected,

                        analysis
                )
        );

        System.out.println(
                "=========================================="
        );

        System.out.println(
                "FINAL PIN ESCAPE VERIFICATION REPORT"
        );

        System.out.println(
                "=========================================="
        );

        System.out.println(

                "ALL " + passedTests

                + " PIN ESCAPE TESTS PASSED!"
        );

        System.out.println(
                "108 FAILED ALU CONNECTIONS ANALYZED!"
        );

        System.out.println(
                "ACTUAL 55.9184% ALU REFERENCE: VERIFIED"
        );

        System.out.println(
                "LOCAL ESCAPE CANDIDATE GENERATION: VERIFIED"
        );

        System.out.println(
                "FOREIGN PIN PROTECTION: VERIFIED"
        );

        System.out.println(
                "BLOCKING NET IDENTIFICATION: VERIFIED"
        );

        System.out.println(
                "INDEPENDENT PATH VALIDATION: VERIFIED"
        );

        System.out.println(
                "ORIGINAL ROUTING: PRESERVED"
        );

        System.out.println(
                "ROUTING MODIFICATION: NOT PERFORMED"
        );

        System.out.println(

                "REPORTS EXPORTED: " + reports.size()
        );

        for (Path report : reports) {

            System.out.println(

                    "EXPORTED: " + report.getFileName()
            );
        }

        System.out.println(

                "REPORT DIRECTORY: " + OUTPUT
        );

        double seconds =

                (System.nanoTime() - start)

                / 1_000_000_000.0;

        System.out.printf(

                Locale.US,

                "TOTAL EXECUTION TIME: %.3f seconds%n",

                seconds
        );

        System.out.println(
                "=========================================="
        );

        System.out.println(
                "PIN ESCAPE PLANNING ENGINE READY!"
        );

        System.out.println(
                "DAY 17 STEP 2 COMPLETE!"
        );

        System.out.println(
                "NEXT: RoutingResourcePlanner.java"
        );

        System.out.println(
                "=========================================="
        );
    }
}