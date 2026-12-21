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
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

import com.siliconroute.eda.YosysCell.BitRef;
import com.siliconroute.eda.YosysDesign;
import com.siliconroute.eda.YosysNetlistImporter;

import com.siliconroute.realrouting.RoutingConfig;
import com.siliconroute.realrouting.RoutingGrid;
import com.siliconroute.realrouting.RoutingPin.GridPoint;

import com.siliconroute.realrouting.PhysicalNetlistBuilder;
import com.siliconroute.realrouting.PhysicalNetlistBuilder.PhysicalNetlist;

import com.siliconroute.realrouting.MultiLayerRouter;
import com.siliconroute.realrouting.MultiLayerRouter.RouterOptions;
import com.siliconroute.realrouting.MultiLayerRouter.DesignRoutingResult;

import com.siliconroute.optimization.RoutingConflictAnalyzer.ConflictReport;
import com.siliconroute.optimization.RoutingConflictAnalyzer.SinkConflict;
import com.siliconroute.optimization.RoutingConflictAnalyzer.BlockingNetMetrics;
import com.siliconroute.optimization.RoutingConflictAnalyzer.ConflictType;
import com.siliconroute.optimization.RoutingConflictAnalyzer.Severity;

public final class CongestionHistory {

    public static final String VERSION = "V14";

    private static final Path EDA_DIRECTORY = Path.of(
            System.getProperty("user.home"),
            "Documents",
            "SiliconRoute_EDA"
    );

    private static final Path REPORT_DIRECTORY =
            EDA_DIRECTORY.resolve("congestion_history_reports");

    private static int passedTests;
    private static int failedTests;

    // =========================================
    // HISTORY CONFIGURATION
    // =========================================

    public record HistoryOptions(
            double decayFactor,
            double nodePenaltyWeight,
            double netPenaltyWeight,
            double recurrenceWeight,
            double maximumPenalty
    ) {

        public HistoryOptions {

            if (!Double.isFinite(decayFactor)
                    || decayFactor < 0
                    || decayFactor > 1) {

                throw new IllegalArgumentException(
                        "Decay factor must be between 0 and 1"
                );
            }

            if (!Double.isFinite(nodePenaltyWeight)
                    || nodePenaltyWeight < 0
                    || !Double.isFinite(netPenaltyWeight)
                    || netPenaltyWeight < 0
                    || !Double.isFinite(recurrenceWeight)
                    || recurrenceWeight < 0
                    || !Double.isFinite(maximumPenalty)
                    || maximumPenalty <= 0) {

                throw new IllegalArgumentException(
                        "Invalid penalty configuration"
                );
            }
        }

        public static HistoryOptions createDefault() {

            return new HistoryOptions(
                    0.85,
                    2.0,
                    1.5,
                    3.0,
                    500.0
            );
        }
    }

    // =========================================
    // NODE OBSERVATION
    // =========================================

    public record NodeObservation(
            GridPoint location,
            BitRef blockingBit,
            int hits
    ) {

        public NodeObservation {

            Objects.requireNonNull(location);
            Objects.requireNonNull(blockingBit);

            if (hits <= 0) {

                throw new IllegalArgumentException(
                        "Node hits must be positive"
                );
            }
        }
    }

    // =========================================
    // NET OBSERVATION
    // =========================================

    public record NetObservation(
            BitRef bit,
            String netName,
            int affectedSinks,
            int affectedNets,
            long blockedNodeHits,
            int criticalConflicts
    ) {

        public NetObservation {

            Objects.requireNonNull(bit);
            Objects.requireNonNull(netName);

            if (affectedSinks <= 0
                    || affectedNets <= 0
                    || blockedNodeHits <= 0
                    || criticalConflicts < 0
                    || criticalConflicts > affectedSinks
                    || affectedNets > affectedSinks) {

                throw new IllegalArgumentException(
                        "Invalid net observation"
                );
            }
        }
    }

    // =========================================
    // ITERATION OBSERVATION
    // =========================================

    public record IterationObservation(
            String label,
            int connectedSinks,
            int failedSinks,
            int occupancyConflicts,
            int criticalConflicts,
            List<NodeObservation> nodes,
            List<NetObservation> nets
    ) {

        public IterationObservation {

            Objects.requireNonNull(label);

            if (label.isBlank()
                    || connectedSinks < 0
                    || failedSinks < 0
                    || occupancyConflicts < 0
                    || criticalConflicts < 0
                    || occupancyConflicts > failedSinks
                    || criticalConflicts > occupancyConflicts) {

                throw new IllegalArgumentException(
                        "Invalid iteration observation"
                );
            }

            nodes = List.copyOf(nodes);
            nets = List.copyOf(nets);
        }

        public double getConnectivity() {

            long total =
                    (long) connectedSinks + failedSinks;

            return total == 0

                    ? 0.0

                    : connectedSinks * 100.0 / total;
        }

        public long getTotalBlockedNodeHits() {

            return nodes.stream()
                    .mapToLong(NodeObservation::hits)
                    .sum();
        }
    }

    // =========================================
    // HISTORICAL NODE METRICS
    // =========================================

    public record NodeHistory(
            GridPoint location,
            long totalHits,
            int currentHits,
            int observedIterations,
            int consecutiveIterations,
            int firstSeenIteration,
            int lastSeenIteration,
            double historicalPressure,
            double adaptivePenalty,
            Set<BitRef> blockingBits
    ) {

        public NodeHistory {

            blockingBits = Set.copyOf(blockingBits);
        }

        public String getLayerName() {

            return "M" + (location.layer() + 1);
        }

        public boolean isRecurring() {

            return observedIterations >= 2;
        }

        public boolean isCurrentlyActive() {

            return currentHits > 0;
        }
    }

    // =========================================
    // HISTORICAL NET METRICS
    // =========================================

    public record NetHistory(
            BitRef bit,
            String netName,
            long totalAffectedSinks,
            long totalAffectedNets,
            long totalBlockedNodeHits,
            long totalCriticalConflicts,
            int currentAffectedSinks,
            int observedIterations,
            int consecutiveIterations,
            int firstSeenIteration,
            int lastSeenIteration,
            double historicalPressure,
            double adaptivePenalty
    ) {

        public boolean isRecurring() {

            return observedIterations >= 2;
        }

        public boolean isCurrentlyActive() {

            return currentAffectedSinks > 0;
        }

        public String getElectricalName() {

            return electricalName(bit);
        }
    }

    // =========================================
    // LAYER HISTORY
    // =========================================

    public record LayerHistory(
            int layer,
            int historicalHotspots,
            int activeHotspots,
            int recurringHotspots,
            long totalConflictHits,
            long currentConflictHits,
            double totalPenalty,
            double maximumPenalty
    ) {

        public String getLayerName() {

            return "M" + (layer + 1);
        }

        public double getAveragePenalty() {

            return historicalHotspots == 0

                    ? 0.0

                    : totalPenalty / historicalHotspots;
        }
    }

    // =========================================
    // ITERATION SUMMARY
    // =========================================

    public record IterationSummary(
            int iteration,
            String label,
            int connectedSinks,
            int failedSinks,
            double connectivity,
            int occupancyConflicts,
            int criticalConflicts,
            int activeHotspots,
            int activeBlockingNets,
            int recurringHotspots,
            int recurringBlockingNets,
            long blockedNodeHits,
            double totalNodePenalty,
            double totalNetPenalty
    ) {
    }

    // =========================================
    // INTERNAL NODE ACCUMULATOR
    // =========================================

    private static final class MutableNode {

        private final GridPoint location;

        private final Set<BitRef> blockingBits =
                new HashSet<>();

        private long totalHits;

        private int currentHits;

        private int observedIterations;

        private int consecutiveIterations;

        private int firstSeen;

        private int lastSeen;

        private double pressure;

        private MutableNode(GridPoint location) {

            this.location = location;
        }

        private void beginIteration(double decay) {

            currentHits = 0;

            pressure *= decay;
        }

        private void observe(
                NodeObservation observation,
                int iteration) {

            if (lastSeen != iteration) {

                consecutiveIterations =
                        lastSeen > 0
                        && lastSeen == iteration - 1

                        ? consecutiveIterations + 1

                        : 1;

                observedIterations++;

                if (firstSeen == 0) {

                    firstSeen = iteration;
                }

                lastSeen = iteration;
            }

            totalHits += observation.hits();

            currentHits += observation.hits();

            pressure += observation.hits();

            blockingBits.add(
                    observation.blockingBit()
            );
        }

        private NodeHistory snapshot(
                HistoryOptions options,
                int iteration) {

            int streak = lastSeen == iteration

                    ? consecutiveIterations

                    : 0;

            double penalty = Math.min(
                    options.maximumPenalty(),

                    pressure
                            * options.nodePenaltyWeight()

                    + Math.max(0, streak - 1)
                            * options.recurrenceWeight()
            );

            return new NodeHistory(
                    location,
                    totalHits,
                    currentHits,
                    observedIterations,
                    streak,
                    firstSeen,
                    lastSeen,
                    pressure,
                    penalty,
                    blockingBits
            );
        }
    }

    // =========================================
    // INTERNAL NET ACCUMULATOR
    // =========================================

    private static final class MutableNet {

        private final BitRef bit;

        private String name;

        private long totalAffectedSinks;

        private long totalAffectedNets;

        private long totalBlockedNodeHits;

        private long totalCriticalConflicts;

        private int currentAffectedSinks;

        private int observedIterations;

        private int consecutiveIterations;

        private int firstSeen;

        private int lastSeen;

        private double pressure;

        private MutableNet(BitRef bit) {

            this.bit = bit;
        }

        private void beginIteration(double decay) {

            currentAffectedSinks = 0;

            pressure *= decay;
        }

        private void observe(
                NetObservation observation,
                int iteration) {

            name = observation.netName();

            if (lastSeen != iteration) {

                consecutiveIterations =
                        lastSeen > 0
                        && lastSeen == iteration - 1

                        ? consecutiveIterations + 1

                        : 1;

                observedIterations++;

                if (firstSeen == 0) {

                    firstSeen = iteration;
                }

                lastSeen = iteration;
            }

            totalAffectedSinks +=
                    observation.affectedSinks();

            totalAffectedNets +=
                    observation.affectedNets();

            totalBlockedNodeHits +=
                    observation.blockedNodeHits();

            totalCriticalConflicts +=
                    observation.criticalConflicts();

            currentAffectedSinks +=
                    observation.affectedSinks();

            pressure += observation.affectedSinks()

                    + observation.affectedNets() * 0.5

                    + observation.blockedNodeHits() * 0.25

                    + observation.criticalConflicts() * 2.0;
        }

        private NetHistory snapshot(
                HistoryOptions options,
                int iteration) {

            int streak = lastSeen == iteration

                    ? consecutiveIterations

                    : 0;

            double penalty = Math.min(
                    options.maximumPenalty(),

                    pressure
                            * options.netPenaltyWeight()

                    + Math.max(0, streak - 1)
                            * options.recurrenceWeight()
            );

            return new NetHistory(
                    bit,
                    name,
                    totalAffectedSinks,
                    totalAffectedNets,
                    totalBlockedNodeHits,
                    totalCriticalConflicts,
                    currentAffectedSinks,
                    observedIterations,
                    streak,
                    firstSeen,
                    lastSeen,
                    pressure,
                    penalty
            );
        }
    }

    // =========================================
    // HISTORY STATE
    // =========================================

    private final String moduleName;

    private final RoutingConfig config;

    private final HistoryOptions options;

    private final Map<GridPoint, MutableNode> nodeHistory =
            new LinkedHashMap<>();

    private final Map<BitRef, MutableNet> netHistory =
            new LinkedHashMap<>();

    private final List<IterationSummary> iterations =
            new ArrayList<>();

    private int currentIteration;

    // =========================================
    // CONSTRUCTORS
    // =========================================

    public CongestionHistory(
            String moduleName,
            RoutingConfig config) {

        this(
                moduleName,
                config,
                HistoryOptions.createDefault()
        );
    }

    public CongestionHistory(
            String moduleName,
            RoutingConfig config,
            HistoryOptions options) {

        this.moduleName =
                Objects.requireNonNull(moduleName);

        this.config =
                Objects.requireNonNull(config);

        this.options =
                Objects.requireNonNull(options);

        if (moduleName.isBlank()) {

            throw new IllegalArgumentException(
                    "Module name cannot be empty"
            );
        }
    }

    // =========================================
    // BASIC GETTERS
    // =========================================

    public String getModuleName() {

        return moduleName;
    }

    public RoutingConfig getConfig() {

        return config;
    }

    public HistoryOptions getOptions() {

        return options;
    }

    public int getCurrentIteration() {

        return currentIteration;
    }

    public int getIterationCount() {

        return iterations.size();
    }

    public int getHistoricalHotspotCount() {

        return nodeHistory.size();
    }

    public int getHistoricalBlockingNetCount() {

        return netHistory.size();
    }

    public List<IterationSummary> getIterations() {

        return List.copyOf(iterations);
    }

    // =========================================
    // ELECTRICAL IDENTIFICATION
    // =========================================

    private static String electricalName(BitRef bit) {

        return bit.isSignal()

                ? "SIGNAL(" + bit.getSignalId() + ")"

                : "CONSTANT(" + bit.getConstant() + ")";
    }

    // =========================================
    // OBSERVATION VALIDATION
    // =========================================

    private void validateObservation(
            IterationObservation observation) {

        Objects.requireNonNull(observation);

        Map<GridPoint, BitRef> owners =
                new HashMap<>();

        Map<BitRef, Long> nodeHits =
                new HashMap<>();

        Set<BitRef> seenNets =
                new HashSet<>();

        for (NodeObservation node
                : observation.nodes()) {

            if (!node.location().isValid(config)) {

                throw new IllegalArgumentException(
                        "Hotspot outside routing grid"
                );
            }

            BitRef previous = owners.putIfAbsent(
                    node.location(),
                    node.blockingBit()
            );

            if (previous != null
                    && !previous.equals(
                            node.blockingBit())) {

                throw new IllegalArgumentException(
                        "Multiple owners at one hotspot"
                );
            }

            nodeHits.merge(
                    node.blockingBit(),
                    (long) node.hits(),
                    Long::sum
            );
        }

        for (NetObservation net
                : observation.nets()) {

            if (!seenNets.add(net.bit())) {

                throw new IllegalArgumentException(
                        "Duplicate net observation"
                );
            }

            if (net.affectedSinks()
                    > observation.occupancyConflicts()) {

                throw new IllegalArgumentException(
                        "Affected sink count is inconsistent"
                );
            }

            if (net.criticalConflicts()
                    > observation.criticalConflicts()) {

                throw new IllegalArgumentException(
                        "Critical conflict count is inconsistent"
                );
            }

            if (nodeHits.getOrDefault(
                    net.bit(), 0L)

                    != net.blockedNodeHits()) {

                throw new IllegalArgumentException(
                        "Net and node hit counts disagree"
                );
            }
        }

        if (!seenNets.equals(nodeHits.keySet())) {

            throw new IllegalArgumentException(
                    "Missing blocking net observations"
            );
        }

        if (observation.occupancyConflicts() == 0
                && !observation.nodes().isEmpty()) {

            throw new IllegalArgumentException(
                    "Unexpected conflict observations"
            );
        }

        if (observation.occupancyConflicts() > 0
                && observation.nodes().isEmpty()) {

            throw new IllegalArgumentException(
                    "Missing conflict observations"
            );
        }
    }

    // =========================================
    // RECORD ROUTING ITERATION
    // =========================================

    public IterationSummary recordIteration(
            IterationObservation observation) {

        validateObservation(observation);

        currentIteration++;

        for (MutableNode node
                : nodeHistory.values()) {

            node.beginIteration(
                    options.decayFactor()
            );
        }

        for (MutableNet net
                : netHistory.values()) {

            net.beginIteration(
                    options.decayFactor()
            );
        }

        for (NodeObservation node
                : observation.nodes()) {

            MutableNode history =
                    nodeHistory.computeIfAbsent(
                            node.location(),
                            MutableNode::new
                    );

            history.observe(
                    node,
                    currentIteration
            );
        }

        for (NetObservation net
                : observation.nets()) {

            MutableNet history =
                    netHistory.computeIfAbsent(
                            net.bit(),
                            MutableNet::new
                    );

            history.observe(
                    net,
                    currentIteration
            );
        }

        IterationSummary summary =
                new IterationSummary(
                        currentIteration,
                        observation.label(),
                        observation.connectedSinks(),
                        observation.failedSinks(),
                        observation.getConnectivity(),
                        observation.occupancyConflicts(),
                        observation.criticalConflicts(),
                        getActiveHotspotCount(),
                        getActiveBlockingNetCount(),
                        getRecurringHotspotCount(),
                        getRecurringBlockingNetCount(),
                        observation.getTotalBlockedNodeHits(),
                        getTotalNodePenalty(),
                        getTotalNetPenalty()
                );

        iterations.add(summary);

        return summary;
    }

    // =========================================
    // CONVERT REAL CONFLICT REPORT
    // =========================================

    public static IterationObservation createObservation(
            String label,
            DesignRoutingResult routing,
            ConflictReport report) {

        Objects.requireNonNull(routing);
        Objects.requireNonNull(report);

        if (!report.isAnalysisComplete()) {

            throw new IllegalArgumentException(
                    "Conflict analysis is incomplete"
            );
        }

        if (!routing.getModuleName().equals(
                report.getModuleName())

                || routing.getNetlist()
                        .getConfig().getLayerCount()
                        != report.getLayerCount()

                || routing.getConnectedSinkCount()
                        != report.getConnectedSinkCount()

                || routing.getFailedSinkCount()
                        != report.getFailedSinkCount()

                || routing.getTotalNetCount()
                        != report.getTotalNetCount()

                || routing.getRoutedNetCount()
                        != report.getRoutedNetCount()) {

            throw new IllegalArgumentException(
                    "Routing and conflict report mismatch"
            );
        }

        RoutingGrid grid = routing.getGrid();

        if (!grid.isValid()) {

            throw new IllegalArgumentException(
                    "Invalid routing grid"
            );
        }

        Map<GridPoint, Integer> hits =
                new LinkedHashMap<>();

        Map<GridPoint, BitRef> owners =
                new LinkedHashMap<>();

        // Use all diagnostic paths.
        // Do not use the limited top-25 hotspot list.

        for (SinkConflict conflict
                : report.getConflicts()) {

            if (conflict.type()
                    != ConflictType.OCCUPANCY_CONFLICT) {

                continue;
            }

            Map<BitRef, Integer> observedBlockers =
                    new HashMap<>();

            for (GridPoint point
                    : conflict.diagnosticPath().path()) {

                Optional<BitRef> owner =
                        grid.getWireOwner(point);

                if (owner.isPresent()

                        && !owner.get().equals(
                                conflict.netBit())) {

                    hits.merge(
                            point,
                            1,
                            Integer::sum
                    );

                    owners.put(
                            point,
                            owner.get()
                    );

                    observedBlockers.merge(
                            owner.get(),
                            1,
                            Integer::sum
                    );
                }
            }

            if (!observedBlockers.equals(
                    conflict.getBlockingNets())) {

                throw new IllegalArgumentException(
                        "Conflict report no longer matches grid"
                );
            }
        }

        List<NodeObservation> nodes =
                new ArrayList<>();

        for (var entry : hits.entrySet()) {

            nodes.add(
                    new NodeObservation(
                            entry.getKey(),
                            owners.get(entry.getKey()),
                            entry.getValue()
                    )
            );
        }

        List<NetObservation> nets =
                new ArrayList<>();

        for (BlockingNetMetrics metrics
                : report.getBlockingNets()) {

            nets.add(
                    new NetObservation(
                            metrics.bit(),
                            metrics.netName(),
                            metrics.affectedSinkCount(),
                            metrics.affectedNetCount(),
                            metrics.totalBlockedNodeHits(),
                            metrics.criticalConflictCount()
                    )
            );
        }

        IterationObservation observation =
                new IterationObservation(
                        label,
                        report.getConnectedSinkCount(),
                        report.getFailedSinkCount(),
                        report.getOccupancyConflictCount(),
                        report.getCriticalConflictCount(),
                        nodes,
                        nets
                );

        if (observation.getTotalBlockedNodeHits()
                != report.getTotalBlockedNodeHits()) {

            throw new IllegalArgumentException(
                    "Historical conflict hit mismatch"
            );
        }

        return observation;
    }

    // =========================================
    // RECORD REAL ROUTING RESULT
    // =========================================

    public IterationSummary recordRouting(
            String label,
            DesignRoutingResult routing,
            ConflictReport report) {

        if (!moduleName.equals(
                routing.getModuleName())) {

            throw new IllegalArgumentException(
                    "Different hardware module"
            );
        }

        if (routing.getNetlist().getConfig()
                != config) {

            throw new IllegalArgumentException(
                    "Use the same routing configuration"
            );
        }

        return recordIteration(
                createObservation(
                        label,
                        routing,
                        report
                )
        );
    }

    // =========================================
    // NODE HISTORY QUERIES
    // =========================================

    public Optional<NodeHistory> findNode(
            GridPoint point) {

        MutableNode node =
                nodeHistory.get(point);

        return node == null

                ? Optional.empty()

                : Optional.of(
                        node.snapshot(
                                options,
                                currentIteration
                        )
                );
    }

    public List<NodeHistory> getNodeHistory() {

        return nodeHistory.values()
                .stream()

                .map(node ->
                        node.snapshot(
                                options,
                                currentIteration
                        ))

                .sorted(
                        Comparator.comparingDouble(
                                NodeHistory::adaptivePenalty
                        ).reversed()

                        .thenComparingInt(
                                node -> node.location().layer()
                        )

                        .thenComparingInt(
                                node -> node.location().y()
                        )

                        .thenComparingInt(
                                node -> node.location().x()
                        )
                )

                .toList();
    }

    // =========================================
    // NET HISTORY QUERIES
    // =========================================

    public Optional<NetHistory> findNet(BitRef bit) {

        MutableNet net =
                netHistory.get(bit);

        return net == null

                ? Optional.empty()

                : Optional.of(
                        net.snapshot(
                                options,
                                currentIteration
                        )
                );
    }

    public List<NetHistory> getNetHistory() {

        return netHistory.values()
                .stream()

                .map(net ->
                        net.snapshot(
                                options,
                                currentIteration
                        ))

                .sorted(
                        Comparator.comparingDouble(
                                NetHistory::adaptivePenalty
                        ).reversed()

                        .thenComparing(
                                Comparator.comparingLong(
                                        NetHistory
                                                ::totalAffectedSinks
                                ).reversed()
                        )

                        .thenComparing(
                                NetHistory::netName
                        )

                        .thenComparing(
                                NetHistory::getElectricalName
                        )
                )

                .toList();
    }

    // =========================================
    // ADAPTIVE PENALTY API
    // =========================================

    public double getNodePenalty(GridPoint point) {

        return findNode(point)

                .map(NodeHistory::adaptivePenalty)

                .orElse(0.0);
    }

    public double getNetPenalty(BitRef bit) {

        return findNet(bit)

                .map(NetHistory::adaptivePenalty)

                .orElse(0.0);
    }

    public long calculateHistoricalMoveCost(
            GridPoint destination,
            long baseCost) {

        if (!destination.isValid(config)
                || baseCost < 0) {

            throw new IllegalArgumentException(
                    "Invalid movement cost request"
            );
        }

        return Math.addExact(
                baseCost,
                (long) Math.ceil(
                        getNodePenalty(destination)
                )
        );
    }

    public double getTotalNodePenalty() {

        return getNodeHistory()
                .stream()

                .mapToDouble(
                        NodeHistory::adaptivePenalty
                )

                .sum();
    }

    public double getTotalNetPenalty() {

        return getNetHistory()
                .stream()

                .mapToDouble(
                        NetHistory::adaptivePenalty
                )

                .sum();
    }

    // =========================================
    // RECURRENCE ANALYSIS
    // =========================================

    public int getActiveHotspotCount() {

        return (int) getNodeHistory()
                .stream()

                .filter(
                        NodeHistory::isCurrentlyActive
                )

                .count();
    }

    public int getActiveBlockingNetCount() {

        return (int) getNetHistory()
                .stream()

                .filter(
                        NetHistory::isCurrentlyActive
                )

                .count();
    }

    public int getRecurringHotspotCount() {

        return (int) getNodeHistory()
                .stream()

                .filter(NodeHistory::isRecurring)

                .count();
    }

    public int getRecurringBlockingNetCount() {

        return (int) getNetHistory()
                .stream()

                .filter(NetHistory::isRecurring)

                .count();
    }

    public List<NetHistory> getRecurringBlockingNets() {

        return getNetHistory()
                .stream()

                .filter(NetHistory::isRecurring)

                .toList();
    }

    public List<NodeHistory> getTopHotspots(int limit) {

        if (limit < 0) {

            throw new IllegalArgumentException(
                    "Invalid ranking limit"
            );
        }

        return getNodeHistory()
                .stream()

                .limit(limit)

                .toList();
    }

    public List<NetHistory> getTopBlockingNets(int limit) {

        if (limit < 0) {

            throw new IllegalArgumentException(
                    "Invalid ranking limit"
            );
        }

        return getNetHistory()
                .stream()

                .limit(limit)

                .toList();
    }

    // =========================================
    // TOTAL CONFLICT STATISTICS
    // =========================================

    public long getTotalConflictHits() {

        return getNodeHistory()
                .stream()

                .mapToLong(NodeHistory::totalHits)

                .sum();
    }

    public long getCurrentConflictHits() {

        return getNodeHistory()
                .stream()

                .mapToLong(NodeHistory::currentHits)

                .sum();
    }

    // =========================================
    // LAYER-WISE HISTORY
    // =========================================

    public List<LayerHistory> getLayerHistory() {

        List<NodeHistory> nodes =
                getNodeHistory();

        List<LayerHistory> layers =
                new ArrayList<>();

        for (int layer = 0;
                layer < config.getLayerCount();
                layer++) {

            int historical = 0;

            int active = 0;

            int recurring = 0;

            long totalHits = 0;

            long currentHits = 0;

            double totalPenalty = 0;

            double maximumPenalty = 0;

            for (NodeHistory node : nodes) {

                if (node.location().layer()
                        != layer) {

                    continue;
                }

                historical++;

                if (node.isCurrentlyActive()) {

                    active++;
                }

                if (node.isRecurring()) {

                    recurring++;
                }

                totalHits += node.totalHits();

                currentHits += node.currentHits();

                totalPenalty +=
                        node.adaptivePenalty();

                maximumPenalty = Math.max(
                        maximumPenalty,
                        node.adaptivePenalty()
                );
            }

            layers.add(
                    new LayerHistory(
                            layer,
                            historical,
                            active,
                            recurring,
                            totalHits,
                            currentHits,
                            totalPenalty,
                            maximumPenalty
                    )
            );
        }

        return List.copyOf(layers);
    }

    public Optional<LayerHistory> getMostConflictedLayer() {

        return getLayerHistory()
                .stream()

                .filter(layer ->
                        layer.totalConflictHits() > 0)

                .max(
                        Comparator.comparingLong(
                                LayerHistory::totalConflictHits
                        )

                        .thenComparingInt(
                                layer -> -layer.layer()
                        )
                );
    }

    // =========================================
    // PENALTY MAP FOR FUTURE ROUTER
    // =========================================

    public double[][] createLayerPenaltyMap(int layer) {

        if (!config.isValidLayer(layer)) {

            throw new IllegalArgumentException(
                    "Invalid routing layer"
            );
        }

        double[][] map = new double[
                config.getGridHeight()
        ][
                config.getGridWidth()
        ];

        for (NodeHistory node
                : getNodeHistory()) {

            GridPoint point =
                    node.location();

            if (point.layer() == layer) {

                map[point.y()][point.x()] =
                        node.adaptivePenalty();
            }
        }

        return map;
    }

    // =========================================
    // HISTORY INTEGRITY VALIDATION
    // =========================================

    public List<String> validateHistory() {

        List<String> errors =
                new ArrayList<>();

        if (currentIteration != iterations.size()) {

            errors.add(
                    "Iteration count mismatch"
            );
        }

        long iterationHits = iterations
                .stream()

                .mapToLong(
                        IterationSummary::blockedNodeHits
                )

                .sum();

        if (iterationHits != getTotalConflictHits()) {

            errors.add(
                    "Historical hit count mismatch"
            );
        }

        long netHits = getNetHistory()
                .stream()

                .mapToLong(
                        NetHistory::totalBlockedNodeHits
                )

                .sum();

        if (netHits != getTotalConflictHits()) {

            errors.add(
                    "Node and net history mismatch"
            );
        }

        long layerHits = getLayerHistory()
                .stream()

                .mapToLong(
                        LayerHistory::totalConflictHits
                )

                .sum();

        if (layerHits != getTotalConflictHits()) {

            errors.add(
                    "Layer hit count mismatch"
            );
        }

        for (NodeHistory node
                : getNodeHistory()) {

            if (!node.location().isValid(config)) {

                errors.add(
                        "Invalid historical node"
                );
            }

            if (node.adaptivePenalty() < 0

                    || node.adaptivePenalty()
                            > options.maximumPenalty()

                    || !Double.isFinite(
                            node.adaptivePenalty())) {

                errors.add(
                        "Invalid node penalty"
                );
            }

            if (node.observedIterations()
                    > currentIteration

                    || node.firstSeenIteration()
                            > node.lastSeenIteration()

                    || node.lastSeenIteration()
                            > currentIteration) {

                errors.add(
                        "Invalid node recurrence history"
                );
            }
        }

        for (NetHistory net
                : getNetHistory()) {

            if (net.adaptivePenalty() < 0

                    || net.adaptivePenalty()
                            > options.maximumPenalty()

                    || !Double.isFinite(
                            net.adaptivePenalty())) {

                errors.add(
                        "Invalid net penalty"
                );
            }

            if (net.observedIterations()
                    > currentIteration

                    || net.firstSeenIteration()
                            > net.lastSeenIteration()

                    || net.lastSeenIteration()
                            > currentIteration) {

                errors.add(
                        "Invalid net recurrence history"
                );
            }
        }

        return List.copyOf(errors);
    }

    public boolean isValid() {

        return validateHistory().isEmpty();
    }

    // =========================================
    // RESET HISTORY
    // =========================================

    public void clear() {

        nodeHistory.clear();

        netHistory.clear();

        iterations.clear();

        currentIteration = 0;
    }

    // =========================================
    // TEXT REPORT
    // =========================================

    public String createTextReport() {

        StringBuilder output =
                new StringBuilder();

        output.append(
                "SILICONROUTE V14 - CONGESTION HISTORY\n"
        );

        output.append(
                "========================================\n"
        );

        output.append("Module: ")
                .append(moduleName)
                .append("\n");

        output.append("Grid: ")
                .append(config.getGridWidth())
                .append("x")
                .append(config.getGridHeight())
                .append("\n");

        output.append("Metal layers: ")
                .append(config.getLayerCount())
                .append("\n");

        output.append("Recorded observations: ")
                .append(getIterationCount())
                .append("\n");

        output.append("Historical hotspots: ")
                .append(getHistoricalHotspotCount())
                .append("\n");

        output.append("Active hotspots: ")
                .append(getActiveHotspotCount())
                .append("\n");

        output.append("Historical blocking nets: ")
                .append(getHistoricalBlockingNetCount())
                .append("\n");

        output.append("Recurring blocking nets: ")
                .append(getRecurringBlockingNetCount())
                .append("\n");

        output.append("Recurring hotspots: ")
                .append(getRecurringHotspotCount())
                .append("\n");

        output.append("Historical blocked node hits: ")
                .append(getTotalConflictHits())
                .append("\n");

        output.append("Current blocked node hits: ")
                .append(getCurrentConflictHits())
                .append("\n");

        output.append(String.format(
                Locale.US,
                "Total node penalty: %.3f%n",
                getTotalNodePenalty()
        ));

        output.append(String.format(
                Locale.US,
                "Total net penalty: %.3f%n",
                getTotalNetPenalty()
        ));

        output.append(
                "\nITERATION HISTORY\n"
        );

        for (IterationSummary iteration
                : iterations) {

            output.append(String.format(
                    Locale.US,

                    "%d. %s | Connectivity: %.2f%%"
                    + " | Conflicts: %d"
                    + " | Node hits: %d%n",

                    iteration.iteration(),
                    iteration.label(),
                    iteration.connectivity(),
                    iteration.occupancyConflicts(),
                    iteration.blockedNodeHits()
            ));
        }

        output.append(
                "\nLAYER-WISE CONGESTION HISTORY\n"
        );

        for (LayerHistory layer
                : getLayerHistory()) {

            output.append(String.format(
                    Locale.US,

                    "%s | Hotspots: %d"
                    + " | Hits: %d"
                    + " | Recurring: %d"
                    + " | Penalty: %.3f%n",

                    layer.getLayerName(),
                    layer.historicalHotspots(),
                    layer.totalConflictHits(),
                    layer.recurringHotspots(),
                    layer.totalPenalty()
            ));
        }

        output.append(
                "\nTOP HISTORICAL BLOCKING NETS\n"
        );

        int rank = 1;

        for (NetHistory net
                : getTopBlockingNets(10)) {

            output.append(String.format(
                    Locale.US,

                    "%d. %s | Observations: %d"
                    + " | Affected sinks: %d"
                    + " | Penalty: %.3f%n",

                    rank++,
                    net.netName(),
                    net.observedIterations(),
                    net.totalAffectedSinks(),
                    net.adaptivePenalty()
            ));
        }

        output.append("\nHistory valid: ")
                .append(isValid())
                .append("\n");

        output.append(
                "\nPenalties are heuristic routing costs.\n"
        );

        output.append(
                "Repeated replay is not a new routing solution.\n"
        );

        output.append(
                "Routing penalties applied to router: NO\n"
        );

        output.append(
                "Routing modification: NOT PERFORMED\n"
        );

        return output.toString();
    }

    public void displaySummary() {

        System.out.println(
                createTextReport()
        );
    }

    // =========================================
    // CSV UTILITIES
    // =========================================

    private static String csv(String value) {

        return "\""

                + value.replace("\"", "\"\"")

                + "\"";
    }

    private static String decimal(double value) {

        return String.format(
                Locale.US,
                "%.4f",
                value
        );
    }

    // =========================================
    // ITERATION CSV
    // =========================================

    public String createIterationCSV() {

        StringBuilder output =
                new StringBuilder();

        output.append(
                "Iteration,Label,Connected_Sinks,"
                + "Failed_Sinks,Connectivity_Percent,"
                + "Occupancy_Conflicts,Critical_Conflicts,"
                + "Active_Hotspots,Active_Blocking_Nets,"
                + "Recurring_Hotspots,Recurring_Nets,"
                + "Blocked_Node_Hits,"
                + "Total_Node_Penalty,Total_Net_Penalty\n"
        );

        for (IterationSummary item
                : iterations) {

            output.append(
                    item.iteration()
            ).append(",");

            output.append(
                    csv(item.label())
            ).append(",");

            output.append(
                    item.connectedSinks()
            ).append(",");

            output.append(
                    item.failedSinks()
            ).append(",");

            output.append(
                    decimal(item.connectivity())
            ).append(",");

            output.append(
                    item.occupancyConflicts()
            ).append(",");

            output.append(
                    item.criticalConflicts()
            ).append(",");

            output.append(
                    item.activeHotspots()
            ).append(",");

            output.append(
                    item.activeBlockingNets()
            ).append(",");

            output.append(
                    item.recurringHotspots()
            ).append(",");

            output.append(
                    item.recurringBlockingNets()
            ).append(",");

            output.append(
                    item.blockedNodeHits()
            ).append(",");

            output.append(
                    decimal(item.totalNodePenalty())
            ).append(",");

            output.append(
                    decimal(item.totalNetPenalty())
            ).append("\n");
        }

        return output.toString();
    }

    // =========================================
    // NODE HISTORY CSV
    // =========================================

    public String createNodeHistoryCSV() {

        StringBuilder output =
                new StringBuilder();

        output.append(
                "Rank,X,Y,Layer,Total_Hits,Current_Hits,"
                + "Observed_Iterations,Consecutive_Iterations,"
                + "First_Seen,Last_Seen,Historical_Pressure,"
                + "Adaptive_Penalty,Recurring,Blocking_Bits\n"
        );

        int rank = 1;

        for (NodeHistory node
                : getNodeHistory()) {

            List<String> bits =
                    node.blockingBits()
                            .stream()

                            .map(
                                    CongestionHistory
                                            ::electricalName
                            )

                            .sorted()

                            .toList();

            output.append(rank++).append(",");

            output.append(
                    node.location().x()
            ).append(",");

            output.append(
                    node.location().y()
            ).append(",");

            output.append(
                    node.getLayerName()
            ).append(",");

            output.append(
                    node.totalHits()
            ).append(",");

            output.append(
                    node.currentHits()
            ).append(",");

            output.append(
                    node.observedIterations()
            ).append(",");

            output.append(
                    node.consecutiveIterations()
            ).append(",");

            output.append(
                    node.firstSeenIteration()
            ).append(",");

            output.append(
                    node.lastSeenIteration()
            ).append(",");

            output.append(
                    decimal(node.historicalPressure())
            ).append(",");

            output.append(
                    decimal(node.adaptivePenalty())
            ).append(",");

            output.append(
                    node.isRecurring()
            ).append(",");

            output.append(
                    csv(String.join(";", bits))
            ).append("\n");
        }

        return output.toString();
    }

    // =========================================
    // NET HISTORY CSV
    // =========================================

    public String createNetHistoryCSV() {

        StringBuilder output =
                new StringBuilder();

        output.append(
                "Rank,Net,Electrical_Bit,"
                + "Total_Affected_Sinks,Total_Affected_Nets,"
                + "Total_Blocked_Node_Hits,"
                + "Total_Critical_Conflicts,"
                + "Current_Affected_Sinks,"
                + "Observed_Iterations,Consecutive_Iterations,"
                + "First_Seen,Last_Seen,Historical_Pressure,"
                + "Adaptive_Penalty,Recurring\n"
        );

        int rank = 1;

        for (NetHistory net
                : getNetHistory()) {

            output.append(rank++).append(",");

            output.append(
                    csv(net.netName())
            ).append(",");

            output.append(
                    csv(net.getElectricalName())
            ).append(",");

            output.append(
                    net.totalAffectedSinks()
            ).append(",");

            output.append(
                    net.totalAffectedNets()
            ).append(",");

            output.append(
                    net.totalBlockedNodeHits()
            ).append(",");

            output.append(
                    net.totalCriticalConflicts()
            ).append(",");

            output.append(
                    net.currentAffectedSinks()
            ).append(",");

            output.append(
                    net.observedIterations()
            ).append(",");

            output.append(
                    net.consecutiveIterations()
            ).append(",");

            output.append(
                    net.firstSeenIteration()
            ).append(",");

            output.append(
                    net.lastSeenIteration()
            ).append(",");

            output.append(
                    decimal(net.historicalPressure())
            ).append(",");

            output.append(
                    decimal(net.adaptivePenalty())
            ).append(",");

            output.append(
                    net.isRecurring()
            ).append("\n");
        }

        return output.toString();
    }

    // =========================================
    // LAYER HISTORY CSV
    // =========================================

    public String createLayerHistoryCSV() {

        StringBuilder output =
                new StringBuilder();

        output.append(
                "Layer,Historical_Hotspots,"
                + "Active_Hotspots,Recurring_Hotspots,"
                + "Total_Conflict_Hits,Current_Conflict_Hits,"
                + "Total_Penalty,Maximum_Penalty,"
                + "Average_Penalty\n"
        );

        for (LayerHistory layer
                : getLayerHistory()) {

            output.append(
                    layer.getLayerName()
            ).append(",");

            output.append(
                    layer.historicalHotspots()
            ).append(",");

            output.append(
                    layer.activeHotspots()
            ).append(",");

            output.append(
                    layer.recurringHotspots()
            ).append(",");

            output.append(
                    layer.totalConflictHits()
            ).append(",");

            output.append(
                    layer.currentConflictHits()
            ).append(",");

            output.append(
                    decimal(layer.totalPenalty())
            ).append(",");

            output.append(
                    decimal(layer.maximumPenalty())
            ).append(",");

            output.append(
                    decimal(layer.getAveragePenalty())
            ).append("\n");
        }

        return output.toString();
    }

    // =========================================
    // COMBINED HISTORY CSV
    // =========================================

    public static String createCombinedCSV(
            List<CongestionHistory> histories) {

        StringBuilder output =
                new StringBuilder();

        output.append(
                "Module,Layers,Observations,"
                + "Historical_Hotspots,Active_Hotspots,"
                + "Historical_Blocking_Nets,"
                + "Recurring_Hotspots,Recurring_Nets,"
                + "Total_Conflict_Hits,Current_Conflict_Hits,"
                + "Total_Node_Penalty,Total_Net_Penalty,"
                + "History_Valid\n"
        );

        for (CongestionHistory history
                : histories) {

            output.append(
                    csv(history.getModuleName())
            ).append(",");

            output.append(
                    history.getConfig().getLayerCount()
            ).append(",");

            output.append(
                    history.getIterationCount()
            ).append(",");

            output.append(
                    history.getHistoricalHotspotCount()
            ).append(",");

            output.append(
                    history.getActiveHotspotCount()
            ).append(",");

            output.append(
                    history.getHistoricalBlockingNetCount()
            ).append(",");

            output.append(
                    history.getRecurringHotspotCount()
            ).append(",");

            output.append(
                    history.getRecurringBlockingNetCount()
            ).append(",");

            output.append(
                    history.getTotalConflictHits()
            ).append(",");

            output.append(
                    history.getCurrentConflictHits()
            ).append(",");

            output.append(
                    decimal(history.getTotalNodePenalty())
            ).append(",");

            output.append(
                    decimal(history.getTotalNetPenalty())
            ).append(",");

            output.append(
                    history.isValid()
            ).append("\n");
        }

        return output.toString();
    }

    // =========================================
    // REPORT EXPORT
    // =========================================

    private static Path writeReport(
            String fileName,
            String content) throws IOException {

        Files.createDirectories(
                REPORT_DIRECTORY
        );

        Path path =
                REPORT_DIRECTORY.resolve(fileName);

        Files.writeString(
                path,
                content,
                StandardCharsets.UTF_8
        );

        return path;
    }

    public List<Path> exportReports(
            String prefix) throws IOException {

        if (prefix == null
                || !prefix.matches("[A-Za-z0-9_-]+")) {

            throw new IllegalArgumentException(
                    "Invalid report prefix"
            );
        }

        List<Path> files =
                new ArrayList<>();

        files.add(writeReport(
                prefix + "_history_report.txt",
                createTextReport()
        ));

        files.add(writeReport(
                prefix + "_iterations.csv",
                createIterationCSV()
        ));

        files.add(writeReport(
                prefix + "_node_history.csv",
                createNodeHistoryCSV()
        ));

        files.add(writeReport(
                prefix + "_net_history.csv",
                createNetHistoryCSV()
        ));

        files.add(writeReport(
                prefix + "_layer_history.csv",
                createLayerHistoryCSV()
        ));

        return List.copyOf(files);
    }

    // =========================================
    // TEST UTILITIES
    // =========================================

    private static void require(
            boolean condition,
            String message) {

        if (!condition) {

            throw new AssertionError(message);
        }
    }

    private static boolean approximately(
            double first,
            double second) {

        return Math.abs(first - second)
                < 0.000001;
    }

    private static void expectIllegalArgument(
            Runnable action) {

        boolean rejected = false;

        try {

            action.run();

        } catch (IllegalArgumentException exception) {

            rejected = true;
        }

        require(
                rejected,
                "Invalid input was accepted"
        );
    }

    private static void runTest(
            String name,
            Runnable action) {

        int number =
                passedTests + failedTests + 1;

        try {

            action.run();

            passedTests++;

            System.out.printf(
                    "TEST %02d PASSED | %s%n",
                    number,
                    name
            );

        } catch (Exception | AssertionError exception) {

            failedTests++;

            System.out.printf(
                    "TEST %02d FAILED | %s%n",
                    number,
                    name
            );

            System.out.println(
                    "Reason: " + exception.getMessage()
            );
        }
    }

    // =========================================
    // SYNTHETIC OBSERVATIONS
    // =========================================

    private static IterationObservation synthetic(
            String label,
            GridPoint point,
            BitRef bit,
            int hits) {

        return new IterationObservation(
                label,
                8,
                2,
                2,
                0,

                List.of(
                        new NodeObservation(
                                point,
                                bit,
                                hits
                        )
                ),

                List.of(
                        new NetObservation(
                                bit,
                                "synthetic_net",
                                2,
                                1,
                                hits,
                                0
                        )
                )
        );
    }

    private static IterationObservation emptyObservation() {

        return new IterationObservation(
                "SYNTHETIC_EMPTY",
                10,
                0,
                0,
                0,
                List.of(),
                List.of()
        );
    }

    // =========================================
    // SYNTHETIC TESTS
    // =========================================

    private static void runSyntheticTests() {

        RoutingConfig config =
                RoutingConfig.createDefault();

        BitRef bit = BitRef.signal(9101);

        GridPoint point =
                new GridPoint(5, 5, 0);

        IterationObservation observation =
                synthetic(
                        "SYNTHETIC_CONFLICT",
                        point,
                        bit,
                        4
                );

        // TEST 01

        runTest("Default history configuration", () -> {

            HistoryOptions options =
                    HistoryOptions.createDefault();

            require(
                    approximately(
                            options.decayFactor(),
                            0.85
                    ),
                    "Incorrect decay factor"
            );
        });

        // TEST 02

        runTest("Invalid decay factor rejected", () -> {

            expectIllegalArgument(() ->
                    new HistoryOptions(
                            1.5, 2, 1.5, 3, 500
                    )
            );
        });

        // TEST 03

        runTest("Negative penalty rejected", () -> {

            expectIllegalArgument(() ->
                    new HistoryOptions(
                            0.85, -2, 1.5, 3, 500
                    )
            );
        });

        // TEST 04

        runTest("Non-finite penalty rejected", () -> {

            expectIllegalArgument(() ->
                    new HistoryOptions(
                            0.85,
                            Double.NaN,
                            1.5,
                            3,
                            500
                    )
            );
        });

        // TEST 05

        runTest("Empty history initialization", () -> {

            CongestionHistory history =
                    new CongestionHistory(
                            "synthetic",
                            config
                    );

            require(
                    history.getIterationCount() == 0

                    && history.getHistoricalHotspotCount()
                            == 0

                    && history.isValid(),

                    "Incorrect empty history"
            );
        });

        // TEST 06

        runTest("Unknown node penalty is zero", () -> {

            CongestionHistory history =
                    new CongestionHistory(
                            "synthetic",
                            config
                    );

            require(
                    history.getNodePenalty(point) == 0,
                    "Unexpected node penalty"
            );
        });

        // TEST 07

        runTest("Unknown net penalty is zero", () -> {

            CongestionHistory history =
                    new CongestionHistory(
                            "synthetic",
                            config
                    );

            require(
                    history.getNetPenalty(bit) == 0,
                    "Unexpected net penalty"
            );
        });

        // TEST 08

        runTest("First observation recorded", () -> {

            CongestionHistory history =
                    new CongestionHistory(
                            "synthetic",
                            config
                    );

            history.recordIteration(observation);

            require(
                    history.getIterationCount() == 1

                    && history.getTotalConflictHits() == 4,

                    "Incorrect first observation"
            );
        });

        // TEST 09

        runTest("Initial node penalty calculation", () -> {

            CongestionHistory history =
                    new CongestionHistory(
                            "synthetic",
                            config
                    );

            history.recordIteration(observation);

            require(
                    approximately(
                            history.getNodePenalty(point),
                            8.0
                    ),
                    "Incorrect node penalty"
            );
        });

        // TEST 10

        runTest("Initial net penalty calculation", () -> {

            CongestionHistory history =
                    new CongestionHistory(
                            "synthetic",
                            config
                    );

            history.recordIteration(observation);

            require(
                    approximately(
                            history.getNetPenalty(bit),
                            5.25
                    ),
                    "Incorrect net penalty"
            );
        });

        // TEST 11

        runTest("Repeated observation accumulates hits", () -> {

            CongestionHistory history =
                    new CongestionHistory(
                            "synthetic",
                            config
                    );

            history.recordIteration(observation);

            history.recordIteration(observation);

            require(
                    history.getTotalConflictHits() == 8,
                    "Historical hits not accumulated"
            );
        });

        // TEST 12

        runTest("Recurring hotspot detected", () -> {

            CongestionHistory history =
                    new CongestionHistory(
                            "synthetic",
                            config
                    );

            history.recordIteration(observation);

            history.recordIteration(observation);

            require(
                    history.getRecurringHotspotCount() == 1,
                    "Recurring hotspot missing"
            );
        });

        // TEST 13

        runTest("Recurring blocking net detected", () -> {

            CongestionHistory history =
                    new CongestionHistory(
                            "synthetic",
                            config
                    );

            history.recordIteration(observation);

            history.recordIteration(observation);

            require(
                    history.getRecurringBlockingNetCount()
                            == 1,

                    "Recurring net missing"
            );
        });

        // TEST 14

        runTest("Adaptive penalty increases", () -> {

            CongestionHistory history =
                    new CongestionHistory(
                            "synthetic",
                            config
                    );

            history.recordIteration(observation);

            history.recordIteration(observation);

            require(
                    approximately(
                            history.getNodePenalty(point),
                            17.8
                    ),
                    "Incorrect accumulated penalty"
            );
        });

        // TEST 15

        runTest("Inactive hotspot penalty decays", () -> {

            CongestionHistory history =
                    new CongestionHistory(
                            "synthetic",
                            config
                    );

            history.recordIteration(observation);

            history.recordIteration(
                    emptyObservation()
            );

            require(
                    approximately(
                            history.getNodePenalty(point),
                            6.8
                    ),
                    "Incorrect penalty decay"
            );
        });

        // TEST 16

        runTest("Inactive net penalty decays", () -> {

            CongestionHistory history =
                    new CongestionHistory(
                            "synthetic",
                            config
                    );

            history.recordIteration(observation);

            history.recordIteration(
                    emptyObservation()
            );

            require(
                    approximately(
                            history.getNetPenalty(bit),
                            4.4625
                    ),
                    "Incorrect net penalty decay"
            );
        });

        // TEST 17

        runTest("Consecutive recurrence resets", () -> {

            CongestionHistory history =
                    new CongestionHistory(
                            "synthetic",
                            config
                    );

            history.recordIteration(observation);

            history.recordIteration(
                    emptyObservation()
            );

            history.recordIteration(observation);

            NodeHistory node =
                    history.findNode(point)
                            .orElseThrow();

            require(
                    node.consecutiveIterations() == 1

                    && node.observedIterations() == 2,

                    "Incorrect recurrence tracking"
            );
        });

        // TEST 18

        runTest("Maximum penalty cap respected", () -> {

            CongestionHistory history =
                    new CongestionHistory(
                            "synthetic",
                            config,

                            new HistoryOptions(
                                    1.0,
                                    100,
                                    100,
                                    100,
                                    10
                            )
                    );

            history.recordIteration(observation);

            require(
                    history.getNodePenalty(point) == 10

                    && history.getNetPenalty(bit) == 10,

                    "Penalty cap exceeded"
            );
        });

        // TEST 19

        runTest("Layer history accounting", () -> {

            CongestionHistory history =
                    new CongestionHistory(
                            "synthetic",
                            config
                    );

            history.recordIteration(observation);

            require(
                    history.getLayerHistory()
                            .get(0)
                            .totalConflictHits() == 4

                    && history.getLayerHistory()
                            .get(1)
                            .totalConflictHits() == 0,

                    "Incorrect layer statistics"
            );
        });

        // TEST 20

        runTest("Layer penalty map coordinates", () -> {

            CongestionHistory history =
                    new CongestionHistory(
                            "synthetic",
                            config
                    );

            history.recordIteration(observation);

            double[][] map =
                    history.createLayerPenaltyMap(0);

            require(
                    approximately(
                            map[5][5],
                            8.0
                    ),
                    "Incorrect penalty map"
            );
        });

        // TEST 21

        runTest("Historical movement cost", () -> {

            CongestionHistory history =
                    new CongestionHistory(
                            "synthetic",
                            config
                    );

            history.recordIteration(observation);

            require(
                    history.calculateHistoricalMoveCost(
                            point,
                            1
                    ) == 9,

                    "Incorrect movement cost"
            );
        });

        // TEST 22

        runTest("Out-of-bounds hotspot rejected", () -> {

            CongestionHistory history =
                    new CongestionHistory(
                            "synthetic",
                            config
                    );

            expectIllegalArgument(() ->
                    history.recordIteration(
                            synthetic(
                                    "INVALID",
                                    new GridPoint(
                                            -1, 5, 0
                                    ),
                                    bit,
                                    4
                            )
                    )
            );

            require(
                    history.getIterationCount() == 0,
                    "Invalid observation modified history"
            );
        });

        // TEST 23

        runTest("Invalid layer rejected", () -> {

            CongestionHistory history =
                    new CongestionHistory(
                            "synthetic",
                            config
                    );

            expectIllegalArgument(() ->
                    history.createLayerPenaltyMap(
                            config.getLayerCount()
                    )
            );
        });

        // TEST 24

        runTest("Mismatched node and net hits rejected", () -> {

            CongestionHistory history =
                    new CongestionHistory(
                            "synthetic",
                            config
                    );

            IterationObservation invalid =
                    new IterationObservation(
                            "INVALID",
                            8,
                            2,
                            2,
                            0,

                            List.of(
                                    new NodeObservation(
                                            point,
                                            bit,
                                            4
                                    )
                            ),

                            List.of(
                                    new NetObservation(
                                            bit,
                                            "test",
                                            2,
                                            1,
                                            5,
                                            0
                                    )
                            )
                    );

            expectIllegalArgument(() ->
                    history.recordIteration(invalid)
            );

            require(
                    history.getIterationCount() == 0,
                    "Invalid observation was recorded"
            );
        });

        // TEST 25

        runTest("History snapshot remains immutable", () -> {

            CongestionHistory history =
                    new CongestionHistory(
                            "synthetic",
                            config
                    );

            history.recordIteration(observation);

            NodeHistory snapshot =
                    history.findNode(point)
                            .orElseThrow();

            history.recordIteration(observation);

            require(
                    snapshot.totalHits() == 4

                    && history.findNode(point)
                            .orElseThrow()
                            .totalHits() == 8,

                    "Previous snapshot changed"
            );
        });

        // TEST 26

        runTest("History integrity validation", () -> {

            CongestionHistory history =
                    new CongestionHistory(
                            "synthetic",
                            config
                    );

            history.recordIteration(observation);

            history.recordIteration(observation);

            history.recordIteration(
                    emptyObservation()
            );

            require(
                    history.isValid(),
                    "History integrity failed"
            );
        });

        // TEST 27

        runTest("History reset", () -> {

            CongestionHistory history =
                    new CongestionHistory(
                            "synthetic",
                            config
                    );

            history.recordIteration(observation);

            history.clear();

            require(
                    history.getIterationCount() == 0

                    && history.getTotalConflictHits() == 0

                    && history.getTotalNodePenalty() == 0

                    && history.getTotalNetPenalty() == 0

                    && history.isValid(),

                    "History reset failed"
            );
        });

        // TEST 28

        runTest("CSV report generation", () -> {

            CongestionHistory history =
                    new CongestionHistory(
                            "synthetic",
                            config
                    );

            history.recordIteration(observation);

            require(
                    history.createIterationCSV()
                            .contains("SYNTHETIC_CONFLICT")

                    && history.createNetHistoryCSV()
                            .contains("synthetic_net")

                    && history.createNodeHistoryCSV()
                            .contains("SIGNAL(9101)")

                    && history.createLayerHistoryCSV()
                            .contains("M1"),

                    "CSV generation failed"
            );
        });
    }

    // =========================================
    // REAL HARDWARE LOADING
    // =========================================

    private static YosysDesign loadALU()
            throws IOException {

        return new YosysNetlistImporter()
                .importNetlist(
                        EDA_DIRECTORY.resolve(
                                "alu_4bit.json"
                        )
                );
    }

    // =========================================
    // FOUR-LAYER ROUTING
    // =========================================

    private static DesignRoutingResult routeFourLayers(
            YosysDesign design,
            DesignRoutingResult baseline) {

        RoutingConfig config =
                baseline.getNetlist()
                        .getConfig()
                        .withLayerCount(4)
                        .withSearchLimits(
                                250000,
                                4
                        );

        PhysicalNetlist netlist =
                PhysicalNetlistBuilder.build(
                        design,
                        config
                );

        RouterOptions options =
                new RouterOptions(
                        250000,
                        4,
                        1,
                        8,
                        3,
                        2,
                        5
                );

        return new MultiLayerRouter(options)
                .route(netlist);
    }

    // =========================================
    // REAL REPORT ACCOUNTING AUDIT
    // =========================================

    private static boolean auditObservation(
            IterationObservation observation,
            ConflictReport report) {

        long netHits =
                observation.nets()
                        .stream()

                        .mapToLong(
                                NetObservation::blockedNodeHits
                        )

                        .sum();

        return observation.getTotalBlockedNodeHits()

                        == report.getTotalBlockedNodeHits()

                && netHits
                        == report.getTotalBlockedNodeHits()

                && observation.nets().size()

                        == report.getUniqueBlockingNetCount()

                && observation.occupancyConflicts()

                        == report.getOccupancyConflictCount();
    }

    // =========================================
    // REAL HISTORY RANKING AUDIT
    // =========================================

    private static boolean auditRanking(
            CongestionHistory history) {

        double previous =
                Double.POSITIVE_INFINITY;

        for (NetHistory net
                : history.getNetHistory()) {

            if (net.adaptivePenalty() > previous) {

                return false;
            }

            previous = net.adaptivePenalty();
        }

        previous = Double.POSITIVE_INFINITY;

        for (NodeHistory node
                : history.getNodeHistory()) {

            if (node.adaptivePenalty() > previous) {

                return false;
            }

            previous = node.adaptivePenalty();
        }

        return true;
    }

    // =========================================
    // CROSS-CONFIGURATION BLOCKER COMPARISON
    // =========================================

    public static Set<BitRef> findCommonBlockingNets(
            CongestionHistory first,
            CongestionHistory second) {

        if (!first.getModuleName().equals(
                second.getModuleName())) {

            throw new IllegalArgumentException(
                    "Cannot compare different modules"
            );
        }

        Set<BitRef> common =
                new HashSet<>();

        for (NetHistory net
                : first.getNetHistory()) {

            if (second.findNet(
                    net.bit()).isPresent()) {

                common.add(net.bit());
            }
        }

        return Set.copyOf(common);
    }

    public static String createCommonBlockingNetCSV(
            CongestionHistory first,
            CongestionHistory second) {

        Set<BitRef> common =
                findCommonBlockingNets(
                        first,
                        second
                );

        StringBuilder output =
                new StringBuilder();

        output.append(
                "Net,Electrical_Bit,"
                + "First_Config_Layers,Second_Config_Layers,"
                + "First_Affected_Sinks,Second_Affected_Sinks,"
                + "First_Penalty,Second_Penalty\n"
        );

        for (NetHistory net
                : second.getNetHistory()) {

            if (!common.contains(net.bit())) {

                continue;
            }

            NetHistory original =
                    first.findNet(net.bit())
                            .orElseThrow();

            output.append(
                    csv(net.netName())
            ).append(",");

            output.append(
                    csv(net.getElectricalName())
            ).append(",");

            output.append(
                    first.getConfig().getLayerCount()
            ).append(",");

            output.append(
                    second.getConfig().getLayerCount()
            ).append(",");

            output.append(
                    original.currentAffectedSinks()
            ).append(",");

            output.append(
                    net.currentAffectedSinks()
            ).append(",");

            output.append(
                    decimal(original.adaptivePenalty())
            ).append(",");

            output.append(
                    decimal(net.adaptivePenalty())
            ).append("\n");
        }

        return output.toString();
    }

    // =========================================
    // MAIN PROGRAM
    // =========================================

    public static void main(String[] args)
            throws IOException {

        passedTests = 0;

        failedTests = 0;

        long start = System.nanoTime();

        System.out.println(
                "=========================================="
        );

        System.out.println(
                "SILICONROUTE V14 - CONGESTION HISTORY"
        );

        System.out.println(
                "DAY 15 - STEP 2"
        );

        System.out.println(
                "=========================================="
        );

        System.out.println(
                "\nPHASE 1: SYNTHETIC HISTORY TESTS"
        );

        runSyntheticTests();

        // =====================================
        // PHASE 2: BASELINE HARDWARE
        // =====================================

        System.out.println(
                "\nPHASE 2: ALU TWO-LAYER HISTORY"
        );

        YosysDesign alu = loadALU();

        DesignRoutingResult baseline =
                new MultiLayerRouter()
                        .route(alu);

        Map<GridPoint, BitRef> baselineOwners =
                new LinkedHashMap<>(
                        baseline.getGrid()
                                .getWireOwners()
                );

        int baselinePaths =
                baseline.getGrid()
                        .getReservedPathCount();

        int baselineVias =
                baseline.getGrid()
                        .getViaCount();

        ConflictReport baselineReport =
                RoutingConflictAnalyzer.analyze(
                        baseline
                );

        CongestionHistory baselineHistory =
                new CongestionHistory(
                        baseline.getModuleName(),
                        baseline.getNetlist()
                                .getConfig()
                );

        IterationObservation baselineObservation =
                createObservation(
                        "MEASURED_BASELINE",
                        baseline,
                        baselineReport
                );

        baselineHistory.recordRouting(
                "MEASURED_BASELINE",
                baseline,
                baselineReport
        );

        baselineHistory.displaySummary();

        // =====================================
        // PHASE 3: FOUR-LAYER HARDWARE
        // =====================================

        System.out.println(
                "\nPHASE 3: ALU FOUR-LAYER HISTORY"
        );

        DesignRoutingResult fourLayers =
                routeFourLayers(
                        alu,
                        baseline
                );

        Map<GridPoint, BitRef> fourLayerOwners =
                new LinkedHashMap<>(
                        fourLayers.getGrid()
                                .getWireOwners()
                );

        int fourLayerPaths =
                fourLayers.getGrid()
                        .getReservedPathCount();

        int fourLayerVias =
                fourLayers.getGrid()
                        .getViaCount();

        ConflictReport fourLayerReport =
                RoutingConflictAnalyzer.analyze(
                        fourLayers
                );

        CongestionHistory fourLayerHistory =
                new CongestionHistory(
                        fourLayers.getModuleName(),
                        fourLayers.getNetlist()
                                .getConfig()
                );

        IterationObservation fourLayerObservation =
                createObservation(
                        "MEASURED_FOUR_LAYERS",
                        fourLayers,
                        fourLayerReport
                );

        fourLayerHistory.recordRouting(
                "MEASURED_FOUR_LAYERS",
                fourLayers,
                fourLayerReport
        );

        fourLayerHistory.displaySummary();

        // =====================================
        // PHASE 4: CONTROLLED HISTORY REPLAY
        // =====================================

        System.out.println(
                "\nPHASE 4: CONTROLLED HISTORY REPLAY"
        );

        System.out.println(
                "Replay uses the same measured conflict snapshot."
        );

        System.out.println(
                "No new routing solution is generated."
        );

        CongestionHistory replayHistory =
                new CongestionHistory(
                        fourLayers.getModuleName(),
                        fourLayers.getNetlist()
                                .getConfig()
                );

        replayHistory.recordRouting(
                "MEASURED_FOUR_LAYERS",
                fourLayers,
                fourLayerReport
        );

        double initialPenalty =
                replayHistory.getTotalNodePenalty();

        replayHistory.recordRouting(
                "REPLAY_02_SAME_SNAPSHOT",
                fourLayers,
                fourLayerReport
        );

        replayHistory.recordRouting(
                "REPLAY_03_SAME_SNAPSHOT",
                fourLayers,
                fourLayerReport
        );

        double repeatedPenalty =
                replayHistory.getTotalNodePenalty();

        replayHistory.displaySummary();

        System.out.printf(
                Locale.US,

                "Initial total node penalty: %.3f%n",

                initialPenalty
        );

        System.out.printf(
                Locale.US,

                "Repeated total node penalty: %.3f%n",

                repeatedPenalty
        );

        // =====================================
        // PHASE 5: INTEGRATION TESTS
        // =====================================

        System.out.println(
                "\nPHASE 5: HARDWARE INTEGRATION TESTS"
        );

        // TEST 29

        runTest("ALU hardware preserved", () -> {

            require(
                    baseline.getNetlist()
                            .getGateCount() == 119

                    && fourLayers.getNetlist()
                            .getGateCount() == 119

                    && baseline.getTotalNetCount() == 130

                    && fourLayers.getTotalNetCount() == 130

                    && baseline.getNetlist()
                            .getPinCount() == 375

                    && fourLayers.getNetlist()
                            .getPinCount() == 375,

                    "Hardware count mismatch"
            );
        });

        // TEST 30

        runTest("Baseline conflict results reproduced", () -> {

            require(
                    baselineReport
                            .getOccupancyConflictCount()
                            == 165

                    && baselineReport
                            .getUniqueBlockingNetCount()
                            == 33

                    && baselineReport
                            .getCriticalConflictCount()
                            == 61

                    && baselineReport
                            .getTotalBlockedNodeHits()
                            == 883,

                    "Baseline differs from Step 1"
            );
        });

        // TEST 31

        runTest("Four-layer conflict results reproduced", () -> {

            require(
                    fourLayerReport
                            .getOccupancyConflictCount()
                            == 147

                    && fourLayerReport
                            .getUniqueBlockingNetCount()
                            == 39

                    && fourLayerReport
                            .getCriticalConflictCount()
                            == 1

                    && fourLayerReport
                            .getTotalBlockedNodeHits()
                            == 328,

                    "Four-layer results differ from Step 1"
            );
        });

        // TEST 32

        runTest("Baseline observation accounting", () -> {

            require(
                    auditObservation(
                            baselineObservation,
                            baselineReport
                    ),

                    "Baseline accounting mismatch"
            );
        });

        // TEST 33

        runTest("Four-layer observation accounting", () -> {

            require(
                    auditObservation(
                            fourLayerObservation,
                            fourLayerReport
                    ),

                    "Four-layer accounting mismatch"
            );
        });

        // TEST 34

        runTest("Baseline historical hits verified", () -> {

            require(
                    baselineHistory
                            .getTotalConflictHits() == 883,

                    "Incorrect baseline hit count"
            );
        });

        // TEST 35

        runTest("Four-layer historical hits verified", () -> {

            require(
                    fourLayerHistory
                            .getTotalConflictHits() == 328,

                    "Incorrect four-layer hit count"
            );
        });

        // TEST 36

        runTest("All baseline blockers recorded", () -> {

            require(
                    baselineHistory
                            .getHistoricalBlockingNetCount()
                            == 33,

                    "Missing baseline blocking nets"
            );
        });

        // TEST 37

        runTest("All four-layer blockers recorded", () -> {

            require(
                    fourLayerHistory
                            .getHistoricalBlockingNetCount()
                            == 39,

                    "Missing four-layer blocking nets"
            );
        });

        // TEST 38

        runTest("Single observation is not recurrence", () -> {

            require(
                    baselineHistory
                            .getRecurringBlockingNetCount()
                            == 0

                    && fourLayerHistory
                            .getRecurringBlockingNetCount()
                            == 0,

                    "False recurrence detected"
            );
        });

        // TEST 39

        runTest("Replay historical hit accumulation", () -> {

            require(
                    replayHistory
                            .getTotalConflictHits()
                            == 984,

                    "Incorrect replay hit accumulation"
            );
        });

        // TEST 40

        runTest("Replay recurring nets detected", () -> {

            require(
                    replayHistory
                            .getRecurringBlockingNetCount()
                            == 39,

                    "Missing recurring blocking nets"
            );
        });

        // TEST 41

        runTest("Replay recurring hotspots detected", () -> {

            require(
                    replayHistory
                            .getRecurringHotspotCount()

                    == fourLayerHistory
                            .getHistoricalHotspotCount(),

                    "Missing recurring hotspots"
            );
        });

        // TEST 42

        runTest("Historical penalties accumulate", () -> {

            require(
                    repeatedPenalty > initialPenalty,

                    "Adaptive penalties did not increase"
            );
        });

        // TEST 43

        runTest("Layer histories remain separate", () -> {

            require(
                    baselineHistory
                            .getLayerHistory().size() == 2

                    && fourLayerHistory
                            .getLayerHistory().size() == 4,

                    "Layer histories incorrectly combined"
            );
        });

        // TEST 44

        runTest("Common blocking nets identified", () -> {

            Set<BitRef> common =
                    findCommonBlockingNets(
                            baselineHistory,
                            fourLayerHistory
                    );

            require(
                    !common.isEmpty()

                    && common.size() <= 33,

                    "Common blocker accounting failed"
            );
        });

        // TEST 45

        runTest("Historical ranking verified", () -> {

            require(
                    auditRanking(baselineHistory)

                    && auditRanking(fourLayerHistory)

                    && auditRanking(replayHistory),

                    "Historical ranking incorrect"
            );
        });

        // TEST 46

        runTest("All history integrity checks passed", () -> {

            require(
                    baselineHistory.isValid()

                    && fourLayerHistory.isValid()

                    && replayHistory.isValid(),

                    "Invalid historical state"
            );
        });

        // TEST 47

        runTest("Baseline routing remains unchanged", () -> {

            require(
                    baselineOwners.equals(
                            baseline.getGrid()
                                    .getWireOwners()
                    )

                    && baselinePaths
                            == baseline.getGrid()
                                    .getReservedPathCount()

                    && baselineVias
                            == baseline.getGrid()
                                    .getViaCount(),

                    "Baseline routing modified"
            );
        });

        // TEST 48

        runTest("Four-layer routing remains unchanged", () -> {

            require(
                    fourLayerOwners.equals(
                            fourLayers.getGrid()
                                    .getWireOwners()
                    )

                    && fourLayerPaths
                            == fourLayers.getGrid()
                                    .getReservedPathCount()

                    && fourLayerVias
                            == fourLayers.getGrid()
                                    .getViaCount(),

                    "Four-layer routing modified"
            );
        });

        // TEST 49

        runTest("Both routing grids remain valid", () -> {

            require(
                    baseline.getGrid().isValid()

                    && fourLayers.getGrid().isValid(),

                    "Routing grid corrupted"
            );
        });

        // TEST 50

        runTest("Different configurations rejected", () -> {

            expectIllegalArgument(() ->
                    baselineHistory.recordRouting(
                            "INVALID_CONFIGURATION",
                            fourLayers,
                            fourLayerReport
                    )
            );

            require(
                    baselineHistory
                            .getIterationCount() == 1,

                    "Invalid configuration changed history"
            );
        });

        // =====================================
        // PHASE 6: EXPORT REPORTS
        // =====================================

        System.out.println(
                "\nPHASE 6: HISTORY REPORT EXPORT"
        );

        List<Path> exported =
                new ArrayList<>();

        exported.addAll(
                baselineHistory.exportReports(
                        "alu_baseline"
                )
        );

        exported.addAll(
                fourLayerHistory.exportReports(
                        "alu_four_layers"
                )
        );

        exported.addAll(
                replayHistory.exportReports(
                        "alu_four_layers_replay"
                )
        );

        exported.add(
                writeReport(
                        "combined_history_summary.csv",

                        createCombinedCSV(
                                List.of(
                                        baselineHistory,
                                        fourLayerHistory
                                )
                        )
                )
        );

        exported.add(
                writeReport(
                        "alu_common_blocking_nets.csv",

                        createCommonBlockingNetCSV(
                                baselineHistory,
                                fourLayerHistory
                        )
                )
        );

        // TEST 51

        runTest("Seventeen history reports exported", () -> {

            require(
                    exported.size() == 17,

                    "Incorrect report count"
            );

            for (Path path : exported) {

                require(
                        Files.isRegularFile(path),

                        "Missing report: " + path
                );

                try {

                    require(
                            Files.size(path) > 0,

                            "Empty report: " + path
                    );

                } catch (IOException exception) {

                    throw new AssertionError(exception);
                }
            }
        });

        // TEST 52

        runTest("Previous report folders preserved", () -> {

            for (String folder : List.of(
                    "routing_reports",
                    "validation_reports",
                    "routing_images",
                    "benchmark_reports",
                    "conflict_reports"
            )) {

                require(
                        Files.isDirectory(
                                EDA_DIRECTORY.resolve(folder)
                        ),

                        "Missing previous folder: " + folder
                );
            }
        });

        // =====================================
        // FINAL COMPARISON
        // =====================================

        System.out.println(
                "\n============================================================"
        );

        System.out.println(
                "ALU CONGESTION HISTORY COMPARISON"
        );

        System.out.println(
                "============================================================"
        );

        System.out.printf(
                "%-32s %12s %12s%n",

                "Metric",
                "Baseline",
                "Four Layers"
        );

        System.out.printf(
                "%-32s %12d %12d%n",

                "Historical blocking nets",

                baselineHistory
                        .getHistoricalBlockingNetCount(),

                fourLayerHistory
                        .getHistoricalBlockingNetCount()
        );

        System.out.printf(
                "%-32s %12d %12d%n",

                "Historical hotspots",

                baselineHistory
                        .getHistoricalHotspotCount(),

                fourLayerHistory
                        .getHistoricalHotspotCount()
        );

        System.out.printf(
                "%-32s %12d %12d%n",

                "Blocked node hits",

                baselineHistory
                        .getTotalConflictHits(),

                fourLayerHistory
                        .getTotalConflictHits()
        );

        System.out.printf(
                Locale.US,

                "%-32s %12.2f %12.2f%n",

                "Total node penalty",

                baselineHistory
                        .getTotalNodePenalty(),

                fourLayerHistory
                        .getTotalNodePenalty()
        );

        System.out.printf(
                Locale.US,

                "%-32s %12.2f %12.2f%n",

                "Total net penalty",

                baselineHistory
                        .getTotalNetPenalty(),

                fourLayerHistory
                        .getTotalNetPenalty()
        );

        Set<BitRef> common =
                findCommonBlockingNets(
                        baselineHistory,
                        fourLayerHistory
                );

        System.out.println(
                "\nCommon blocking nets: "
                        + common.size()
        );

        System.out.println(
                "\nFOUR-LAYER HISTORICAL NET RANKING"
        );

        System.out.printf(
                "%-5s %-28s %10s %12s%n",

                "Rank",
                "Net",
                "Hits",
                "Penalty"
        );

        int rank = 1;

        for (NetHistory net
                : fourLayerHistory
                        .getTopBlockingNets(10)) {

            System.out.printf(
                    Locale.US,

                    "%-5d %-28s %10d %12.3f%n",

                    rank++,
                    net.netName(),
                    net.totalBlockedNodeHits(),
                    net.adaptivePenalty()
            );
        }

        System.out.println(
                "\nFOUR-LAYER LAYER-WISE HOTSPOTS"
        );

        System.out.printf(
                "%-8s %12s %12s %14s%n",

                "Layer",
                "Hotspots",
                "Hits",
                "Penalty"
        );

        for (LayerHistory layer
                : fourLayerHistory
                        .getLayerHistory()) {

            System.out.printf(
                    Locale.US,

                    "%-8s %12d %12d %14.3f%n",

                    layer.getLayerName(),
                    layer.historicalHotspots(),
                    layer.totalConflictHits(),
                    layer.totalPenalty()
            );
        }

        // =====================================
        // FINAL TEST REPORT
        // =====================================

        System.out.println(
                "\n=========================================="
        );

        System.out.println(
                "FINAL CONGESTION HISTORY TEST REPORT"
        );

        System.out.println(
                "=========================================="
        );

        System.out.println(
                "Total tests: "
                        + (passedTests + failedTests)
        );

        System.out.println(
                "Passed tests: "
                        + passedTests
        );

        System.out.println(
                "Failed tests: "
                        + failedTests
        );

        System.out.printf(
                Locale.US,

                "Pass rate: %.2f%%%n",

                passedTests * 100.0

                        / (passedTests + failedTests)
        );

        System.out.println(
                "\nHistory reports exported: "
                        + exported.size()
        );

        for (Path path : exported) {

            System.out.println(
                    "EXPORTED: "
                            + path.getFileName()
            );
        }

        System.out.println(
                "\nReport directory: "
                        + REPORT_DIRECTORY
        );

        double elapsed =
                (System.nanoTime() - start)
                        / 1_000_000_000.0;

        System.out.printf(
                Locale.US,

                "Total execution time: %.3f seconds%n",

                elapsed
        );

        if (failedTests == 0) {

            System.out.println(
                    "\nALL 52 CONGESTION HISTORY TESTS PASSED!"
            );

            System.out.println(
                    "HISTORICAL CONGESTION TRACKING: VERIFIED"
            );

            System.out.println(
                    "ADAPTIVE PENALTIES: VERIFIED"
            );

            System.out.println(
                    "PENALTY DECAY: VERIFIED"
            );

            System.out.println(
                    "RECURRING BLOCKING NETS: VERIFIED"
            );

            System.out.println(
                    "LAYER-WISE HOTSPOT ANALYSIS: VERIFIED"
            );

            System.out.println(
                    "17 HISTORY REPORTS: EXPORTED"
            );

            System.out.println(
                    "PREVIOUS ROUTING STATE: PRESERVED"
            );

            System.out.println(
                    "ROUTING MODIFICATION: NOT PERFORMED"
            );

            System.out.println(
                    "\nDAY 15 STEP 2 COMPLETE!"
            );

            System.out.println(
                    "NEXT: NetPriorityOptimizer.java"
            );

        } else {

            System.out.println(
                    "\nCONGESTION HISTORY TEST FAILURES"
            );

            throw new AssertionError(
                    "Congestion history verification failed"
            );
        }

        System.out.println(
                "=========================================="
        );
    }
}