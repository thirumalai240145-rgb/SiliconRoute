package com.siliconroute.realrouting;

import java.io.IOException;
import java.nio.file.Path;
import java.nio.file.Files;
import java.nio.charset.StandardCharsets;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.HashSet;

import com.siliconroute.eda.YosysCell.BitRef;
import com.siliconroute.eda.YosysDesign;
import com.siliconroute.eda.YosysNetlistImporter;

import com.siliconroute.realrouting.RoutingPin.GridPoint;

import com.siliconroute.realrouting.MultiLayerRouter.DesignRoutingResult;
import com.siliconroute.realrouting.MultiLayerRouter.NetRouteResult;
import com.siliconroute.realrouting.MultiLayerRouter.RouteStatus;
import com.siliconroute.realrouting.MultiLayerRouter.RoutingEdge;

public final class RoutingResult {

    public static final String VERSION = "V13";

    public static final String LENGTH_UNIT =
            "Abstract grid units";

    // =========================================
    // OVERALL ROUTING STATUS
    // =========================================

    public enum OverallStatus {

        COMPLETE,

        PARTIAL,

        FAILED,

        NO_ROUTABLE_NETS,

        INVALID
    }

    // =========================================
    // NET PERFORMANCE METRICS
    // =========================================

    public record NetMetrics(

            String name,

            BitRef bit,

            RouteStatus status,

            boolean routable,

            int pinCount,

            int fanOut,

            int connectedSinks,

            int failedSinks,

            long hpwl,

            long mstEstimate,

            long wireLength,

            int viaCount,

            int occupiedNodes,

            long routingCost,

            long expandedNodes

    ) {

        public NetMetrics {

            Objects.requireNonNull(name);
            Objects.requireNonNull(bit);
            Objects.requireNonNull(status);
        }

        public boolean isFullyRouted() {

            return status == RouteStatus.ROUTED;
        }

        public boolean isIncomplete() {

            return routable && !isFullyRouted();
        }

        public int getTotalSinks() {

            return connectedSinks + failedSinks;
        }

        public double getSinkSuccessRate() {

            return percentage(

                    connectedSinks,

                    getTotalSinks()
            );
        }

        public double getWireToHPWLRatio() {

            if (!isFullyRouted() || hpwl == 0) {

                return Double.NaN;
            }

            return wireLength / (double) hpwl;
        }

        public double getWireToMSTRatio() {

            if (!isFullyRouted() || mstEstimate == 0) {

                return Double.NaN;
            }

            return wireLength / (double) mstEstimate;
        }

        public double getWireLengthPerSink() {

            return divide(

                    wireLength,

                    connectedSinks
            );
        }

        public double getCostPerConnectedSink() {

            return divide(

                    routingCost,

                    connectedSinks
            );
        }

        public String getElectricalName() {

            if (bit.isSignal()) {

                return "SIGNAL("

                        + bit.getSignalId()

                        + ")";
            }

            return "CONSTANT("

                    + bit.getConstant()

                    + ")";
        }
    }

    // =========================================
    // METAL LAYER METRICS
    // =========================================

    public record LayerMetrics(

            int layer,

            long totalNodes,

            long blockedNodes,

            long pinNodes,

            long occupiedNodes,

            long freeNodes,

            long horizontalEdges,

            long verticalEdges

    ) {

        public String getLayerName() {

            return "M" + (layer + 1);
        }

        public long getAvailableNodes() {

            return totalNodes - blockedNodes;
        }

        public long getWireLength() {

            return horizontalEdges + verticalEdges;
        }

        public double getOccupancyPercentage() {

            return percentage(

                    occupiedNodes,

                    getAvailableNodes()
            );
        }

        public long getPreferredDirectionEdges() {

            return layer % 2 == 0

                    ? horizontalEdges

                    : verticalEdges;
        }

        public long getNonPreferredDirectionEdges() {

            return layer % 2 == 0

                    ? verticalEdges

                    : horizontalEdges;
        }

        public double getPreferredDirectionPercentage() {

            return percentage(

                    getPreferredDirectionEdges(),

                    getWireLength()
            );
        }
    }

    // =========================================
    // CONGESTION METRICS
    // =========================================

    public record CongestionMetrics(

            long totalNodes,

            long availableNodes,

            long occupiedNodes,

            long totalWireUsage,

            int maximumUsage,

            int sharedPathNodes,

            int maximumProjectedUsage,

            int activePlanarLocations

    ) {

        public double getOccupancyPercentage() {

            return percentage(

                    occupiedNodes,

                    availableNodes
            );
        }

        public double getSharedPathPercentage() {

            return percentage(

                    sharedPathNodes,

                    occupiedNodes
            );
        }

        public double getAverageOccupiedNodeUsage() {

            return divide(

                    totalWireUsage,

                    occupiedNodes
            );
        }

        public long getRepeatedNodeUsage() {

            return totalWireUsage - occupiedNodes;
        }
    }

    // =========================================
    // COMBINED DESIGN METRICS
    // =========================================

    public record CombinedMetrics(

            int designCount,

            int totalPins,

            int totalSignalNets,

            int totalNets,

            int routableNets,

            int routedNets,

            int incompleteNets,

            int skippedNets,

            int connectedSinks,

            int failedSinks,

            long totalWireLength,

            long totalVias,

            long totalRoutingCost,

            long totalExpandedNodes,

            double totalElapsedMilliseconds

    ) {

        public double getRoutingSuccessRate() {

            return percentage(

                    routedNets,

                    routableNets
            );
        }

        public double getSinkSuccessRate() {

            return percentage(

                    connectedSinks,

                    (long) connectedSinks + failedSinks
            );
        }

        public boolean hasConsistentCounts() {

            return totalNets == routableNets + skippedNets

                    && routableNets ==

                            routedNets + incompleteNets;
        }
    }

    // =========================================
    // IMMUTABLE RESULT FIELDS
    // =========================================

    private final String moduleName;

    private final int gridWidth;

    private final int gridHeight;

    private final int layerCount;

    private final int physicalPinCount;

    private final int signalNetCount;

    private final int routingPasses;

    private final double elapsedMilliseconds;

    private final boolean gridValid;

    private final boolean connectivityValid;

    private final List<NetMetrics> netMetrics;

    private final List<LayerMetrics> layerMetrics;

    private final CongestionMetrics congestionMetrics;

    private final Map<RouteStatus, Integer> statusDistribution;

    private final List<String> errors;

    private final List<String> warnings;

    private final OverallStatus overallStatus;

    // =========================================
    // CONSTRUCTOR
    // =========================================

    private RoutingResult(DesignRoutingResult source) {

        Objects.requireNonNull(source);

        RoutingGrid grid = source.getGrid();

        moduleName = source.getModuleName();

        gridWidth = grid.getWidth();

        gridHeight = grid.getHeight();

        layerCount = grid.getLayerCount();

        physicalPinCount =
                source.getNetlist().getPinCount();

        signalNetCount =
                source.getNetlist().getSignalNetCount();

        routingPasses = source.getCompletedPasses();

        elapsedMilliseconds =
                source.getElapsedMilliseconds();

        gridValid = grid.isValid();

        connectivityValid = source.getResults()

                .stream()

                .allMatch(
                        MultiLayerRouter::verifyConnectedSinks
                );

        List<NetMetrics> metrics = new ArrayList<>();

        Map<RouteStatus, Integer> distribution =
                new EnumMap<>(RouteStatus.class);

        for (RouteStatus status : RouteStatus.values()) {

            distribution.put(status, 0);
        }

        long[] horizontalEdges = new long[layerCount];

        long[] verticalEdges = new long[layerCount];

        for (NetRouteResult result : source.getResults()) {

            RoutingNet net = result.net();

            NetMetrics metric = new NetMetrics(

                    net.getName(),

                    net.getBit(),

                    result.status(),

                    net.isRoutable(),

                    net.getPinCount(),

                    net.getFanOut(),

                    result.getConnectedSinkCount(),

                    result.getFailedSinkCount(),

                    net.calculateHPWL(),

                    net.calculateManhattanMSTLength(),

                    result.getWireLength(),

                    result.getViaCount(),

                    result.getOccupiedNodeCount(),

                    result.routingCost(),

                    result.expandedNodes()
            );

            metrics.add(metric);

            distribution.merge(

                    result.status(),

                    1,

                    Integer::sum
            );

            for (RoutingEdge edge : result.getUniqueEdges()) {

                if (edge.isVia()) {

                    continue;
                }

                int layer = edge.first().layer();

                if (edge.first().x() != edge.second().x()) {

                    horizontalEdges[layer]++;

                } else {

                    verticalEdges[layer]++;
                }
            }
        }

        netMetrics = List.copyOf(metrics);

        statusDistribution = Collections.unmodifiableMap(

                new EnumMap<>(distribution)
        );

        List<LayerMetrics> layers = new ArrayList<>();

        long nodesPerLayer =

                (long) gridWidth * gridHeight;

        for (int layer = 0; layer < layerCount; layer++) {

            long blocked = grid.getLayerBlockedCount(layer);

            long pins = grid.getLayerPinCount(layer);

            long occupied = grid.getLayerOccupiedCount(layer);

            long occupiedPins = 0;

            for (GridPoint point : grid.getWireOwners().keySet()) {

                if (point.layer() == layer && grid.isPin(point)) {

                    occupiedPins++;
                }
            }

            long free = nodesPerLayer

                    - blocked

                    - pins

                    - occupied

                    + occupiedPins;

            layers.add(

                    new LayerMetrics(

                            layer,

                            nodesPerLayer,

                            blocked,

                            pins,

                            occupied,

                            free,

                            horizontalEdges[layer],

                            verticalEdges[layer]
                    )
            );
        }

        layerMetrics = List.copyOf(layers);

        int[][] heatmap = grid.createCongestionMap();

        int maximumProjected = 0;

        int activeLocations = 0;

        for (int[] row : heatmap) {

            for (int usage : row) {

                maximumProjected = Math.max(

                        maximumProjected,

                        usage
                );

                if (usage > 0) {

                    activeLocations++;
                }
            }
        }

        congestionMetrics = new CongestionMetrics(

                grid.getTotalNodeCount(),

                grid.getTotalNodeCount()

                        - grid.getBlockedNodeCount(),

                grid.getOccupiedNodeCount(),

                grid.getTotalWireUsage(),

                grid.getMaximumUsage(),

                grid.getCongestedNodeCount(),

                maximumProjected,

                activeLocations
        );

        // =====================================
        // RESULT CONSISTENCY CHECKS
        // =====================================

        List<String> detectedErrors = new ArrayList<>();

        List<String> detectedWarnings = new ArrayList<>();

        if (!gridValid) {

            detectedErrors.addAll(grid.validateGrid());
        }

        if (!connectivityValid) {

            detectedErrors.add(

                    "Reported sink connectivity is inconsistent"
            );
        }

        if (!source.getNetlist().isValid()) {

            detectedErrors.add(

                    "Physical netlist is invalid"
            );
        }

        if (getTotalNetCount()

                != source.getNetlist().getNetCount()) {

            detectedErrors.add(

                    "Missing or extra net results"
            );
        }

        if (getRoutedNetCount() + getIncompleteNetCount()

                != getRoutableNetCount()) {

            detectedErrors.add(

                    "Routable net accounting mismatch"
            );
        }

        if (getRoutableNetCount() + getSkippedNetCount()

                != getTotalNetCount()) {

            detectedErrors.add(

                    "Total net accounting mismatch"
            );
        }

        if (getTotalViaCount() != grid.getViaCount()) {

            detectedErrors.add(

                    "Via accounting mismatch"
            );
        }

        if (getTotalWireLength()

                != layerMetrics.stream()

                        .mapToLong(LayerMetrics::getWireLength)

                        .sum()) {

            detectedErrors.add(

                    "Metal layer wire accounting mismatch"
            );
        }

        Set<BitRef> uniqueBits = new HashSet<>();

        long expectedOccupiedNodes = 0;

        int accountedPins = 0;

        for (NetMetrics metric : netMetrics) {

            if (!uniqueBits.add(metric.bit())) {

                detectedErrors.add(

                        "Duplicate net: " + metric.name()
                );
            }

            accountedPins += metric.pinCount();

            expectedOccupiedNodes += metric.occupiedNodes();

            if (metric.routable()

                    && metric.getTotalSinks() != metric.fanOut()) {

                detectedErrors.add(

                        "Sink accounting mismatch: "

                                + metric.name()
                );
            }

            if (metric.isFullyRouted()

                    && metric.failedSinks() != 0) {

                detectedErrors.add(

                        "Completed net contains failed sinks: "

                                + metric.name()
                );
            }

            if (metric.isFullyRouted()

                    && metric.wireLength() < metric.hpwl()) {

                detectedErrors.add(

                        "Wire length below HPWL: "

                                + metric.name()
                );
            }

            if (metric.routable()

                    && metric.status() == RouteStatus.SKIPPED) {

                detectedErrors.add(

                        "Routable net incorrectly skipped: "

                                + metric.name()
                );
            }
        }

        if (accountedPins != physicalPinCount) {

            detectedErrors.add(

                    "Physical pin accounting mismatch"
            );
        }

        if (expectedOccupiedNodes != grid.getOccupiedNodeCount()) {

            detectedErrors.add(

                    "Occupied node accounting mismatch"
            );
        }

        if (getIncompleteNetCount() > 0) {

            detectedWarnings.add(

                    getIncompleteNetCount()

                            + " supported nets remain incomplete"
            );
        }

        if (getSkippedNetCount() > 0) {

            detectedWarnings.add(

                    getSkippedNetCount()

                            + " nets excluded from supported routing"
            );
        }

        if (getStatusCount(RouteStatus.SEARCH_LIMIT_REACHED) > 0) {

            detectedWarnings.add(

                    "Search limit reached for one or more nets"
            );
        }

        if (getRoutableNetCount() == 0) {

            detectedWarnings.add(

                    "No supported routable nets available"
            );
        }

        errors = List.copyOf(detectedErrors);

        warnings = List.copyOf(detectedWarnings);

        if (!errors.isEmpty()) {

            overallStatus = OverallStatus.INVALID;

        } else if (getRoutableNetCount() == 0) {

            overallStatus = OverallStatus.NO_ROUTABLE_NETS;

        } else if (getIncompleteNetCount() == 0) {

            overallStatus = OverallStatus.COMPLETE;

        } else if (getConnectedSinkCount() > 0) {

            overallStatus = OverallStatus.PARTIAL;

        } else {

            overallStatus = OverallStatus.FAILED;
        }
    }

    // =========================================
    // FACTORY METHODS
    // =========================================

    public static RoutingResult analyze(

            DesignRoutingResult source

    ) {

        return new RoutingResult(source);
    }

    public static RoutingResult routeAndAnalyze(

            YosysDesign design

    ) {

        MultiLayerRouter router = new MultiLayerRouter();

        return analyze(router.route(design));
    }

    // =========================================
    // MATHEMATICAL UTILITIES
    // =========================================

    private static double percentage(

            long numerator,

            long denominator

    ) {

        return denominator == 0

                ? 0.0

                : numerator * 100.0 / denominator;
    }

    private static double divide(

            long numerator,

            long denominator

    ) {

        return denominator == 0

                ? 0.0

                : numerator / (double) denominator;
    }

    private static String formatNumber(double value) {

        if (!Double.isFinite(value)) {

            return "N/A";
        }

        return String.format(

                Locale.US,

                "%.2f",

                value
        );
    }

    // =========================================
    // BASIC GETTERS
    // =========================================

    public String getModuleName() {

        return moduleName;
    }

    public int getGridWidth() {

        return gridWidth;
    }

    public int getGridHeight() {

        return gridHeight;
    }

    public int getLayerCount() {

        return layerCount;
    }

    public int getPhysicalPinCount() {

        return physicalPinCount;
    }

    public int getSignalNetCount() {

        return signalNetCount;
    }

    public int getRoutingPasses() {

        return routingPasses;
    }

    public double getElapsedMilliseconds() {

        return elapsedMilliseconds;
    }

    public OverallStatus getOverallStatus() {

        return overallStatus;
    }

    public List<NetMetrics> getNetMetrics() {

        return netMetrics;
    }

    public List<LayerMetrics> getLayerMetrics() {

        return layerMetrics;
    }

    public CongestionMetrics getCongestionMetrics() {

        return congestionMetrics;
    }

    public Map<RouteStatus, Integer> getStatusDistribution() {

        return statusDistribution;
    }

    public int getStatusCount(RouteStatus status) {

        return statusDistribution.getOrDefault(status, 0);
    }

    // =========================================
    // NET CLASSIFICATION
    // =========================================

    public int getTotalNetCount() {

        return netMetrics.size();
    }

    public int getRoutableNetCount() {

        return (int) netMetrics.stream()

                .filter(NetMetrics::routable)

                .count();
    }

    public int getRoutedNetCount() {

        return getStatusCount(RouteStatus.ROUTED);
    }

    public int getPartiallyRoutedNetCount() {

        return getStatusCount(RouteStatus.PARTIALLY_ROUTED);
    }

    public int getUnroutableNetCount() {

        return getStatusCount(RouteStatus.UNROUTABLE);
    }

    public int getSearchLimitedNetCount() {

        return getStatusCount(RouteStatus.SEARCH_LIMIT_REACHED);
    }

    public int getSkippedNetCount() {

        return getStatusCount(RouteStatus.SKIPPED);
    }

    public int getIncompleteNetCount() {

        return getRoutableNetCount() - getRoutedNetCount();
    }

    public List<NetMetrics> getRoutedNets() {

        return netMetrics.stream()

                .filter(NetMetrics::isFullyRouted)

                .toList();
    }

    public List<NetMetrics> getIncompleteNets() {

        return netMetrics.stream()

                .filter(NetMetrics::isIncomplete)

                .toList();
    }

    public List<NetMetrics> getSkippedNets() {

        return netMetrics.stream()

                .filter(metric ->

                        metric.status() == RouteStatus.SKIPPED
                )

                .toList();
    }

    public Optional<NetMetrics> findNet(BitRef bit) {

        Objects.requireNonNull(bit);

        return netMetrics.stream()

                .filter(metric -> metric.bit().equals(bit))

                .findFirst();
    }

    // =========================================
    // SINK CONNECTIVITY METRICS
    // =========================================

    public int getConnectedSinkCount() {

        return netMetrics.stream()

                .mapToInt(NetMetrics::connectedSinks)

                .sum();
    }

    public int getFailedSinkCount() {

        return netMetrics.stream()

                .mapToInt(NetMetrics::failedSinks)

                .sum();
    }

    public int getTotalSinkCount() {

        return getConnectedSinkCount() + getFailedSinkCount();
    }

    public double getRoutingSuccessRate() {

        return percentage(

                getRoutedNetCount(),

                getRoutableNetCount()
        );
    }

    public double getSinkSuccessRate() {

        return percentage(

                getConnectedSinkCount(),

                getTotalSinkCount()
        );
    }

    public double getSupportedNetPercentage() {

        return percentage(

                getRoutableNetCount(),

                getTotalNetCount()
        );
    }

    // =========================================
    // WIRE LENGTH METRICS
    // =========================================

    public long getTotalWireLength() {

        return netMetrics.stream()

                .mapToLong(NetMetrics::wireLength)

                .sum();
    }

    public long getCompletedNetWireLength() {

        return getRoutedNets()

                .stream()

                .mapToLong(NetMetrics::wireLength)

                .sum();
    }

    public long getIncompleteNetWireLength() {

        return getIncompleteNets()

                .stream()

                .mapToLong(NetMetrics::wireLength)

                .sum();
    }

    public long getTotalRoutableHPWL() {

        return netMetrics.stream()

                .filter(NetMetrics::routable)

                .mapToLong(NetMetrics::hpwl)

                .sum();
    }

    public long getCompletedNetHPWL() {

        return getRoutedNets()

                .stream()

                .mapToLong(NetMetrics::hpwl)

                .sum();
    }

    public long getCompletedNetMSTEstimate() {

        return getRoutedNets()

                .stream()

                .mapToLong(NetMetrics::mstEstimate)

                .sum();
    }

    public double getWireToHPWLRatio() {

        long baseline = getCompletedNetHPWL();

        return baseline == 0

                ? Double.NaN

                : getCompletedNetWireLength()

                        / (double) baseline;
    }

    public double getWireToMSTRatio() {

        long baseline = getCompletedNetMSTEstimate();

        return baseline == 0

                ? Double.NaN

                : getCompletedNetWireLength()

                        / (double) baseline;
    }

    public double getHPWLRelativeEfficiency() {

        long wireLength = getCompletedNetWireLength();

        return wireLength == 0

                ? Double.NaN

                : percentage(

                        getCompletedNetHPWL(),

                        wireLength
                );
    }

    public double getAverageCompletedNetWireLength() {

        return divide(

                getCompletedNetWireLength(),

                getRoutedNetCount()
        );
    }

    public long getMaximumNetWireLength() {

        return netMetrics.stream()

                .mapToLong(NetMetrics::wireLength)

                .max()

                .orElse(0);
    }

    // =========================================
    // VIA ANALYSIS
    // =========================================

    public long getTotalViaCount() {

        return netMetrics.stream()

                .mapToLong(NetMetrics::viaCount)

                .sum();
    }

    public double getViasPer100WireUnits() {

        return percentage(

                getTotalViaCount(),

                getTotalWireLength()
        );
    }

    public int getNetsUsingVias() {

        return (int) netMetrics.stream()

                .filter(metric -> metric.viaCount() > 0)

                .count();
    }

    public int getMaximumNetViaCount() {

        return netMetrics.stream()

                .mapToInt(NetMetrics::viaCount)

                .max()

                .orElse(0);
    }

    // =========================================
    // SEARCH PERFORMANCE
    // =========================================

    public long getTotalRoutingCost() {

        return netMetrics.stream()

                .mapToLong(NetMetrics::routingCost)

                .sum();
    }

    public long getTotalExpandedNodes() {

        return netMetrics.stream()

                .mapToLong(NetMetrics::expandedNodes)

                .sum();
    }

    public double getAverageCostPerConnectedSink() {

        return divide(

                getTotalRoutingCost(),

                getConnectedSinkCount()
        );
    }

    public double getRoutedNetsPerSecond() {

        if (elapsedMilliseconds <= 0) {

            return 0.0;
        }

        return getRoutedNetCount()

                * 1000.0 / elapsedMilliseconds;
    }

    // =========================================
    // METAL DIRECTION ANALYSIS
    // =========================================

    public long getPreferredDirectionWireLength() {

        return layerMetrics.stream()

                .mapToLong(
                        LayerMetrics::getPreferredDirectionEdges
                )

                .sum();
    }

    public long getNonPreferredDirectionWireLength() {

        return layerMetrics.stream()

                .mapToLong(
                        LayerMetrics::getNonPreferredDirectionEdges
                )

                .sum();
    }

    public double getPreferredDirectionPercentage() {

        return percentage(

                getPreferredDirectionWireLength(),

                getTotalWireLength()
        );
    }

    // =========================================
    // NET RANKINGS
    // =========================================

    private static void validateLimit(int limit) {

        if (limit < 0) {

            throw new IllegalArgumentException(

                    "Ranking limit cannot be negative"
            );
        }
    }

    public List<NetMetrics> getLongestNets(int limit) {

        validateLimit(limit);

        return netMetrics.stream()

                .filter(metric -> metric.wireLength() > 0)

                .sorted(

                        Comparator

                                .comparingLong(
                                        NetMetrics::wireLength
                                )

                                .reversed()

                                .thenComparing(NetMetrics::name)
                )

                .limit(limit)

                .toList();
    }

    public List<NetMetrics> getHighestFanOutNets(int limit) {

        validateLimit(limit);

        return netMetrics.stream()

                .sorted(

                        Comparator

                                .comparingInt(NetMetrics::fanOut)

                                .reversed()

                                .thenComparing(NetMetrics::name)
                )

                .limit(limit)

                .toList();
    }

    public List<NetMetrics> getHighestViaNets(int limit) {

        validateLimit(limit);

        return netMetrics.stream()

                .filter(metric -> metric.viaCount() > 0)

                .sorted(

                        Comparator

                                .comparingInt(NetMetrics::viaCount)

                                .reversed()

                                .thenComparing(NetMetrics::name)
                )

                .limit(limit)

                .toList();
    }

    public List<NetMetrics> getMostExpensiveNets(int limit) {

        validateLimit(limit);

        return netMetrics.stream()

                .filter(metric -> metric.routingCost() > 0)

                .sorted(

                        Comparator

                                .comparingLong(
                                        NetMetrics::routingCost
                                )

                                .reversed()

                                .thenComparing(NetMetrics::name)
                )

                .limit(limit)

                .toList();
    }

    // =========================================
    // VALIDATION STATUS
    // =========================================

    public boolean isGridValid() {

        return gridValid;
    }

    public boolean isConnectivityValid() {

        return connectivityValid;
    }

    public boolean isValid() {

        return errors.isEmpty();
    }

    public boolean isFullyRouted() {

        return overallStatus == OverallStatus.COMPLETE;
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

    // =========================================
    // TEXT REPORT GENERATION
    // =========================================

    public String createTextReport() {

        StringBuilder report = new StringBuilder();

        report.append(
                "==========================================\n"
        );

        report.append(
                "SILICONROUTE V13 - ROUTING ANALYSIS\n"
        );

        report.append(
                "==========================================\n"
        );

        report.append("Hardware: ")

                .append(moduleName)

                .append("\n");

        report.append("Overall status: ")

                .append(overallStatus)

                .append("\n");

        report.append("Grid: ")

                .append(gridWidth)

                .append(" x ")

                .append(gridHeight)

                .append("\n");

        report.append("Metal layers: ")

                .append(layerCount)

                .append("\n");

        report.append("Length unit: ")

                .append(LENGTH_UNIT)

                .append("\n\n");

        report.append("NET CONNECTIVITY\n");

        report.append("------------------------------------------\n");

        report.append("Physical pins: ")

                .append(physicalPinCount)

                .append("\n");

        report.append("Signal nets: ")

                .append(signalNetCount)

                .append("\n");

        report.append("Total electrical nets: ")

                .append(getTotalNetCount())

                .append("\n");

        report.append("Routable nets: ")

                .append(getRoutableNetCount())

                .append("\n");

        report.append("Fully routed nets: ")

                .append(getRoutedNetCount())

                .append("\n");

        report.append("Partially routed nets: ")

                .append(getPartiallyRoutedNetCount())

                .append("\n");

        report.append("Incomplete nets: ")

                .append(getIncompleteNetCount())

                .append("\n");

        report.append("Skipped nets: ")

                .append(getSkippedNetCount())

                .append("\n");

        report.append("Connected sinks: ")

                .append(getConnectedSinkCount())

                .append("\n");

        report.append("Failed sinks: ")

                .append(getFailedSinkCount())

                .append("\n");

        report.append("Routing success rate: ")

                .append(formatNumber(getRoutingSuccessRate()))

                .append("%\n");

        report.append("Sink success rate: ")

                .append(formatNumber(getSinkSuccessRate()))

                .append("%\n\n");

        report.append("WIRE LENGTH AND VIA ANALYSIS\n");

        report.append("------------------------------------------\n");

        report.append("Total unique wire length: ")

                .append(getTotalWireLength())

                .append("\n");

        report.append("Completed-net wire length: ")

                .append(getCompletedNetWireLength())

                .append("\n");

        report.append("Incomplete-net wire length: ")

                .append(getIncompleteNetWireLength())

                .append("\n");

        report.append("Completed-net HPWL: ")

                .append(getCompletedNetHPWL())

                .append("\n");

        report.append("Completed-net MST estimate: ")

                .append(getCompletedNetMSTEstimate())

                .append("\n");

        report.append("Wire / HPWL ratio: ")

                .append(formatNumber(getWireToHPWLRatio()))

                .append("\n");

        report.append("Wire / MST ratio: ")

                .append(formatNumber(getWireToMSTRatio()))

                .append("\n");

        report.append("HPWL relative efficiency: ")

                .append(formatNumber(getHPWLRelativeEfficiency()))

                .append("%\n");

        report.append("Total unique vias: ")

                .append(getTotalViaCount())

                .append("\n");

        report.append("Vias per 100 wire units: ")

                .append(formatNumber(getViasPer100WireUnits()))

                .append("\n");

        report.append("Preferred-direction wire: ")

                .append(formatNumber(

                        getPreferredDirectionPercentage()
                ))

                .append("%\n\n");

        report.append("GRID USAGE ANALYSIS\n");

        report.append("------------------------------------------\n");

        report.append("Total grid nodes: ")

                .append(congestionMetrics.totalNodes())

                .append("\n");

        report.append("Available grid nodes: ")

                .append(congestionMetrics.availableNodes())

                .append("\n");

        report.append("Occupied nodes: ")

                .append(congestionMetrics.occupiedNodes())

                .append("\n");

        report.append("Grid occupancy: ")

                .append(formatNumber(

                        congestionMetrics.getOccupancyPercentage()
                ))

                .append("%\n");

        report.append("Shared-path nodes: ")

                .append(congestionMetrics.sharedPathNodes())

                .append("\n");

        report.append("Maximum node usage: ")

                .append(congestionMetrics.maximumUsage())

                .append("\n");

        report.append("Maximum projected usage: ")

                .append(congestionMetrics.maximumProjectedUsage())

                .append("\n\n");

        report.append("METAL LAYER PERFORMANCE\n");

        report.append("------------------------------------------\n");

        report.append(String.format(

                Locale.US,

                "%-8s %8s %8s %8s %10s%n",

                "Layer",

                "Wire",

                "H-Edges",

                "V-Edges",

                "Occupancy"
        ));

        for (LayerMetrics layer : layerMetrics) {

            report.append(String.format(

                    Locale.US,

                    "%-8s %8d %8d %8d %9.2f%%%n",

                    layer.getLayerName(),

                    layer.getWireLength(),

                    layer.horizontalEdges(),

                    layer.verticalEdges(),

                    layer.getOccupancyPercentage()
            ));
        }

        report.append("\nSEARCH PERFORMANCE\n");

        report.append("------------------------------------------\n");

        report.append("Routing passes attempted: ")

                .append(routingPasses)

                .append("\n");

        report.append("Selected-pass routing cost: ")

                .append(getTotalRoutingCost())

                .append("\n");

        report.append("Selected-pass expanded states: ")

                .append(getTotalExpandedNodes())

                .append("\n");

        report.append("Elapsed milliseconds: ")

                .append(formatNumber(elapsedMilliseconds))

                .append("\n");

        report.append("Routed nets per second: ")

                .append(formatNumber(getRoutedNetsPerSecond()))

                .append("\n\n");

        report.append("VALIDATION SUMMARY\n");

        report.append("------------------------------------------\n");

        report.append("Grid integrity: ")

                .append(gridValid ? "VALID" : "INVALID")

                .append("\n");

        report.append("Reported connectivity: ")

                .append(connectivityValid ? "VALID" : "INVALID")

                .append("\n");

        report.append("Analysis errors: ")

                .append(getErrorCount())

                .append("\n");

        report.append("Analysis warnings: ")

                .append(getWarningCount())

                .append("\n");

        for (String error : errors) {

            report.append("ERROR: ")

                    .append(error)

                    .append("\n");
        }

        for (String warning : warnings) {

            report.append("WARNING: ")

                    .append(warning)

                    .append("\n");
        }

        report.append("\n");

        report.append(

                "Independent routing validation: NOT PERFORMED\n"
        );

        report.append(

                "Manufacturing sign-off: NOT PERFORMED\n"
        );

        return report.toString();
    }

    public void displaySummary() {

        System.out.println(createTextReport());
    }

    // =========================================
    // NET RANKING DISPLAY
    // =========================================

    public void displayNetRanking(

            String title,

            List<NetMetrics> ranking

    ) {

        System.out.println();

        System.out.println(title);

        System.out.println(
                "------------------------------------------------------------"
        );

        System.out.printf(

                Locale.US,

                "%-5s %-16s %8s %8s %8s %8s%n",

                "Rank",

                "Electrical ID",

                "Fanout",

                "Wire",

                "Vias",

                "Cost"
        );

        int rank = 1;

        for (NetMetrics metric : ranking) {

            System.out.printf(

                    Locale.US,

                    "%-5d %-16s %8d %8d %8d %8d%n",

                    rank++,

                    metric.getElectricalName(),

                    metric.fanOut(),

                    metric.wireLength(),

                    metric.viaCount(),

                    metric.routingCost()
            );
        }
    }

    public void displayIncompleteNets() {

        System.out.println();

        System.out.println(

                "INCOMPLETE NETS: " + getIncompleteNetCount()
        );

        if (getIncompleteNets().isEmpty()) {

            System.out.println(

                    "No incomplete supported nets"
            );

            return;
        }

        for (NetMetrics metric : getIncompleteNets()) {

            System.out.printf(

                    Locale.US,

                    "%s | %s | Connected: %d | Failed: %d%n",

                    metric.getElectricalName(),

                    metric.status(),

                    metric.connectedSinks(),

                    metric.failedSinks()
            );
        }
    }

    // =========================================
    // CSV EXPORT UTILITIES
    // =========================================

    private static String csv(String value) {

        return "\""

                + value.replace("\"", "\"\"")

                + "\"";
    }

    public String createNetCSV() {

        StringBuilder output = new StringBuilder();

        output.append(

                "Module,Net,Electrical_ID,Status,Routable,"

                + "Pins,Fanout,Connected_Sinks,Failed_Sinks,"

                + "HPWL,MST_Estimate,Wire_Length,Vias,"

                + "Occupied_Nodes,Routing_Cost,Expanded_States\n"
        );

        for (NetMetrics metric : netMetrics) {

            output.append(csv(moduleName)).append(",");

            output.append(csv(metric.name())).append(",");

            output.append(csv(metric.getElectricalName())).append(",");

            output.append(metric.status()).append(",");

            output.append(metric.routable()).append(",");

            output.append(metric.pinCount()).append(",");

            output.append(metric.fanOut()).append(",");

            output.append(metric.connectedSinks()).append(",");

            output.append(metric.failedSinks()).append(",");

            output.append(metric.hpwl()).append(",");

            output.append(metric.mstEstimate()).append(",");

            output.append(metric.wireLength()).append(",");

            output.append(metric.viaCount()).append(",");

            output.append(metric.occupiedNodes()).append(",");

            output.append(metric.routingCost()).append(",");

            output.append(metric.expandedNodes()).append("\n");
        }

        return output.toString();
    }

    public String createLayerCSV() {

        StringBuilder output = new StringBuilder();

        output.append(

                "Module,Layer,Total_Nodes,Blocked_Nodes,"

                + "Pin_Nodes,Occupied_Nodes,Free_Nodes,"

                + "Horizontal_Edges,Vertical_Edges,"

                + "Wire_Length,Occupancy_Percent,"

                + "Preferred_Direction_Percent\n"
        );

        for (LayerMetrics layer : layerMetrics) {

            output.append(csv(moduleName)).append(",");

            output.append(layer.getLayerName()).append(",");

            output.append(layer.totalNodes()).append(",");

            output.append(layer.blockedNodes()).append(",");

            output.append(layer.pinNodes()).append(",");

            output.append(layer.occupiedNodes()).append(",");

            output.append(layer.freeNodes()).append(",");

            output.append(layer.horizontalEdges()).append(",");

            output.append(layer.verticalEdges()).append(",");

            output.append(layer.getWireLength()).append(",");

            output.append(formatNumber(

                    layer.getOccupancyPercentage()

            )).append(",");

            output.append(formatNumber(

                    layer.getPreferredDirectionPercentage()

            )).append("\n");
        }

        return output.toString();
    }

    // =========================================
    // REPORT FILE EXPORT
    // =========================================

    private static Path writeReport(

            Path path,

            String content

    ) throws IOException {

        Path absolutePath = path.toAbsolutePath();

        Files.createDirectories(absolutePath.getParent());

        Files.writeString(

                absolutePath,

                content,

                StandardCharsets.UTF_8
        );

        return absolutePath;
    }

    public Path exportTextReport(Path path)

            throws IOException {

        return writeReport(path, createTextReport());
    }

    public Path exportNetCSV(Path path)

            throws IOException {

        return writeReport(path, createNetCSV());
    }

    public Path exportLayerCSV(Path path)

            throws IOException {

        return writeReport(path, createLayerCSV());
    }

    // =========================================
    // COMBINED HARDWARE ANALYSIS
    // =========================================

    public static CombinedMetrics combine(

            List<RoutingResult> results

    ) {

        Objects.requireNonNull(results);

        int pins = 0;

        int signals = 0;

        int nets = 0;

        int routable = 0;

        int routed = 0;

        int incomplete = 0;

        int skipped = 0;

        int connected = 0;

        int failed = 0;

        long wire = 0;

        long vias = 0;

        long cost = 0;

        long expanded = 0;

        double elapsed = 0;

        for (RoutingResult result : results) {

            Objects.requireNonNull(result);

            pins += result.getPhysicalPinCount();

            signals += result.getSignalNetCount();

            nets += result.getTotalNetCount();

            routable += result.getRoutableNetCount();

            routed += result.getRoutedNetCount();

            incomplete += result.getIncompleteNetCount();

            skipped += result.getSkippedNetCount();

            connected += result.getConnectedSinkCount();

            failed += result.getFailedSinkCount();

            wire += result.getTotalWireLength();

            vias += result.getTotalViaCount();

            cost += result.getTotalRoutingCost();

            expanded += result.getTotalExpandedNodes();

            elapsed += result.getElapsedMilliseconds();
        }

        return new CombinedMetrics(

                results.size(),

                pins,

                signals,

                nets,

                routable,

                routed,

                incomplete,

                skipped,

                connected,

                failed,

                wire,

                vias,

                cost,

                expanded,

                elapsed
        );
    }

    public static String createCombinedCSV(

            List<RoutingResult> results

    ) {

        StringBuilder output = new StringBuilder();

        output.append(

                "Module,Status,Pins,Signal_Nets,Total_Nets,"

                + "Routable,Routed,Incomplete,Skipped,"

                + "Connected_Sinks,Failed_Sinks,Wire_Length,"

                + "Vias,Routing_Cost,Expanded_States,"

                + "Net_Success_Percent,Sink_Success_Percent,"

                + "Elapsed_ms,Errors,Warnings\n"
        );

        for (RoutingResult result : results) {

            output.append(csv(result.getModuleName())).append(",");

            output.append(result.getOverallStatus()).append(",");

            output.append(result.getPhysicalPinCount()).append(",");

            output.append(result.getSignalNetCount()).append(",");

            output.append(result.getTotalNetCount()).append(",");

            output.append(result.getRoutableNetCount()).append(",");

            output.append(result.getRoutedNetCount()).append(",");

            output.append(result.getIncompleteNetCount()).append(",");

            output.append(result.getSkippedNetCount()).append(",");

            output.append(result.getConnectedSinkCount()).append(",");

            output.append(result.getFailedSinkCount()).append(",");

            output.append(result.getTotalWireLength()).append(",");

            output.append(result.getTotalViaCount()).append(",");

            output.append(result.getTotalRoutingCost()).append(",");

            output.append(result.getTotalExpandedNodes()).append(",");

            output.append(formatNumber(

                    result.getRoutingSuccessRate()

            )).append(",");

            output.append(formatNumber(

                    result.getSinkSuccessRate()

            )).append(",");

            output.append(formatNumber(

                    result.getElapsedMilliseconds()

            )).append(",");

            output.append(result.getErrorCount()).append(",");

            output.append(result.getWarningCount()).append("\n");
        }

        return output.toString();
    }

    public static Path exportCombinedCSV(

            List<RoutingResult> results,

            Path path

    ) throws IOException {

        return writeReport(

                path,

                createCombinedCSV(results)
        );
    }

    public static void displayCombinedSummary(

            List<RoutingResult> results

    ) {

        CombinedMetrics combined = combine(results);

        System.out.println();

        System.out.println(
                "=========================================================================="
        );

        System.out.println(
                "COMBINED HARDWARE ROUTING PERFORMANCE"
        );

        System.out.println(
                "=========================================================================="
        );

        System.out.printf(

                Locale.US,

                "%-22s %6s %6s %6s %8s %6s %9s%n",

                "Hardware",

                "Nets",

                "Routed",

                "Failed",

                "Wire",

                "Vias",

                "Success"
        );

        for (RoutingResult result : results) {

            System.out.printf(

                    Locale.US,

                    "%-22s %6d %6d %6d %8d %6d %8.2f%%%n",

                    result.getModuleName(),

                    result.getRoutableNetCount(),

                    result.getRoutedNetCount(),

                    result.getIncompleteNetCount(),

                    result.getTotalWireLength(),

                    result.getTotalViaCount(),

                    result.getRoutingSuccessRate()
            );
        }

        System.out.println();

        System.out.println(

                "Hardware designs: " + combined.designCount()
        );

        System.out.println(

                "Physical pins: " + combined.totalPins()
        );

        System.out.println(

                "Signal nets: " + combined.totalSignalNets()
        );

        System.out.println(

                "Routable nets: " + combined.routableNets()
        );

        System.out.println(

                "Fully routed nets: " + combined.routedNets()
        );

        System.out.println(

                "Incomplete nets: " + combined.incompleteNets()
        );

        System.out.println(

                "Skipped nets: " + combined.skippedNets()
        );

        System.out.println(

                "Connected sinks: " + combined.connectedSinks()
        );

        System.out.println(

                "Failed sinks: " + combined.failedSinks()
        );

        System.out.println(

                "Total wire length: " + combined.totalWireLength()
        );

        System.out.println(

                "Total vias: " + combined.totalVias()
        );

        System.out.printf(

                Locale.US,

                "Combined net success rate: %.2f%%%n",

                combined.getRoutingSuccessRate()
        );

        System.out.printf(

                Locale.US,

                "Combined sink success rate: %.2f%%%n",

                combined.getSinkSuccessRate()
        );

        System.out.printf(

                Locale.US,

                "Combined elapsed time: %.3f ms%n",

                combined.totalElapsedMilliseconds()
        );
    }

    // =========================================
    // TEST UTILITIES
    // =========================================

    private static int passedTests;

    private static int failedTests;

    private static void require(

            boolean condition,

            String message

    ) {

        if (!condition) {

            throw new AssertionError(message);
        }
    }

    private static void runTest(

            String name,

            Runnable action

    ) {

        int number = passedTests + failedTests + 1;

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

        require(rejected, "Mutable result collection");
    }

    private static YosysDesign loadDesign(String module)

            throws IOException {

        Path path = Path.of(

                System.getProperty("user.home"),

                "Documents",

                "SiliconRoute_EDA",

                module + ".json"
        );

        return new YosysNetlistImporter()

                .importNetlist(path);
    }

    // =========================================
    // MAIN TEST PROGRAM
    // =========================================

    public static void main(String[] args)

            throws IOException {

        passedTests = 0;

        failedTests = 0;

        System.out.println(
                "=========================================="
        );

        System.out.println(
                "SILICONROUTE V13 - ROUTING RESULT ENGINE"
        );

        System.out.println(
                "Development: Day 14 - Step 7"
        );

        System.out.println(
                "=========================================="
        );

        String[] modules = {

                "simple_and",

                "half_adder",

                "full_adder",

                "ripple_carry_adder",

                "alu_4bit"
        };

        int[] expectedPins = {

                6, 10, 20, 74, 375
        };

        int[] expectedSignals = {

                3, 4, 8, 29, 130
        };

        MultiLayerRouter router = new MultiLayerRouter();

        Map<String, DesignRoutingResult> rawResults =
                new LinkedHashMap<>();

        Map<String, RoutingResult> analyzedResults =
                new LinkedHashMap<>();

        // =====================================
        // ROUTE AND ANALYZE ALL FIVE DESIGNS
        // =====================================

        for (String module : modules) {

            System.out.println();

            System.out.println(

                    "Routing and analyzing: " + module
            );

            YosysDesign design = loadDesign(module);

            DesignRoutingResult raw = router.route(design);

            RoutingResult result = analyze(raw);

            rawResults.put(module, raw);

            analyzedResults.put(module, result);

            result.displaySummary();
        }

        List<RoutingResult> results =

                List.copyOf(analyzedResults.values());

        RoutingResult alu = analyzedResults.get("alu_4bit");

        RoutingResult and = analyzedResults.get("simple_and");

        CombinedMetrics combined = combine(results);

        // =====================================
        // TESTS 1-5: REAL HARDWARE ANALYSIS
        // =====================================

        for (int i = 0; i < modules.length; i++) {

            final int index = i;

            runTest(

                    modules[index] + " analysis integration",

                    () -> {

                RoutingResult result =

                        analyzedResults.get(modules[index]);

                require(

                        result.isValid(),

                        result.getErrors().toString()
                );

                require(

                        result.getPhysicalPinCount()

                                == expectedPins[index],

                        "Physical pin mismatch"
                );

                require(

                        result.getSignalNetCount()

                                == expectedSignals[index],

                        "Signal net mismatch"
                );
            });
        }

        // =====================================
        // TEST 6
        // =====================================

        runTest("Simple AND completion status", () -> {

            require(

                    and.getOverallStatus()

                            == OverallStatus.COMPLETE,

                    "Simple AND incomplete"
            );

            require(

                    and.getRoutingSuccessRate() == 100.0,

                    "Simple AND success rate mismatch"
            );
        });

        // =====================================
        // TEST 7
        // =====================================

        runTest("ALU physical design preservation", () -> {

            require(

                    alu.getGridWidth() == 64

                            && alu.getGridHeight() == 45,

                    "ALU grid dimensions mismatch"
            );

            require(

                    alu.getPhysicalPinCount() == 375,

                    "ALU physical pin mismatch"
            );

            require(

                    alu.getSignalNetCount() == 130,

                    "ALU signal count mismatch"
            );
        });

        // =====================================
        // TEST 8
        // =====================================

        runTest("Total net accounting", () -> {

            for (RoutingResult result : results) {

                require(

                        result.getTotalNetCount()

                                == result.getRoutableNetCount()

                                + result.getSkippedNetCount(),

                        "Net accounting mismatch"
                );
            }
        });

        // =====================================
        // TEST 9
        // =====================================

        runTest("Incomplete net accounting", () -> {

            for (RoutingResult result : results) {

                require(

                        result.getIncompleteNetCount()

                                == result.getPartiallyRoutedNetCount()

                                + result.getUnroutableNetCount()

                                + result.getSearchLimitedNetCount(),

                        "Incomplete net mismatch"
                );
            }
        });

        // =====================================
        // TEST 10
        // =====================================

        runTest("Routing success percentage", () -> {

            for (RoutingResult result : results) {

                require(

                        result.getRoutingSuccessRate() >= 0

                                && result.getRoutingSuccessRate() <= 100,

                        "Invalid routing success percentage"
                );

                require(

                        Math.abs(

                                result.getRoutingSuccessRate()

                                - rawResults.get(

                                        result.getModuleName()

                                ).getRoutingSuccessRate()

                        ) < 0.000001,

                        "Raw routing success mismatch"
                );
            }
        });

        // =====================================
        // TEST 11
        // =====================================

        runTest("Sink connectivity accounting", () -> {

            for (RoutingResult result : results) {

                int expected = result.getNetMetrics()

                        .stream()

                        .filter(NetMetrics::routable)

                        .mapToInt(NetMetrics::fanOut)

                        .sum();

                require(

                        expected == result.getTotalSinkCount(),

                        "Sink accounting mismatch"
                );

                require(

                        result.isConnectivityValid(),

                        "Reported connectivity invalid"
                );
            }
        });

        // =====================================
        // TEST 12
        // =====================================

        runTest("Wire length preservation", () -> {

            for (RoutingResult result : results) {

                require(

                        result.getTotalWireLength()

                                == rawResults.get(

                                        result.getModuleName()

                                ).getTotalWireLength(),

                        "Wire length mismatch"
                );
            }
        });

        // =====================================
        // TEST 13
        // =====================================

        runTest("Completed and incomplete wire accounting", () -> {

            for (RoutingResult result : results) {

                require(

                        result.getTotalWireLength()

                                == result.getCompletedNetWireLength()

                                + result.getIncompleteNetWireLength(),

                        "Wire classification mismatch"
                );
            }
        });

        // =====================================
        // TEST 14
        // =====================================

        runTest("Completed-net HPWL lower bound", () -> {

            for (RoutingResult result : results) {

                for (NetMetrics metric : result.getRoutedNets()) {

                    require(

                            metric.wireLength() >= metric.hpwl(),

                            "Wire length below HPWL"
                    );
                }
            }
        });

        // =====================================
        // TEST 15
        // =====================================

        runTest("HPWL relative efficiency range", () -> {

            for (RoutingResult result : results) {

                double efficiency =

                        result.getHPWLRelativeEfficiency();

                if (Double.isFinite(efficiency)) {

                    require(

                            efficiency >= 0

                                    && efficiency <= 100.000001,

                            "Invalid HPWL efficiency"
                    );
                }
            }
        });

        // =====================================
        // TEST 16
        // =====================================

        runTest("Unique via accounting", () -> {

            for (RoutingResult result : results) {

                require(

                        result.getTotalViaCount()

                                == rawResults.get(

                                        result.getModuleName()

                                ).getGrid().getViaCount(),

                        "Via accounting mismatch"
                );
            }
        });

        // =====================================
        // TEST 17
        // =====================================

        runTest("Metal layer wire accounting", () -> {

            for (RoutingResult result : results) {

                long layerWire = result.getLayerMetrics()

                        .stream()

                        .mapToLong(LayerMetrics::getWireLength)

                        .sum();

                require(

                        layerWire == result.getTotalWireLength(),

                        "Layer wire mismatch"
                );
            }
        });

        // =====================================
        // TEST 18
        // =====================================

        runTest("Preferred direction accounting", () -> {

            for (RoutingResult result : results) {

                require(

                        result.getPreferredDirectionWireLength()

                                + result.getNonPreferredDirectionWireLength()

                                == result.getTotalWireLength(),

                        "Direction accounting mismatch"
                );
            }
        });

        // =====================================
        // TEST 19
        // =====================================

        runTest("Metal layer node accounting", () -> {

            for (RoutingResult result : results) {

                long total = result.getLayerMetrics()

                        .stream()

                        .mapToLong(LayerMetrics::totalNodes)

                        .sum();

                require(

                        total == (long) result.getGridWidth()

                                * result.getGridHeight()

                                * result.getLayerCount(),

                        "Layer node count mismatch"
                );
            }
        });

        // =====================================
        // TEST 20
        // =====================================

        runTest("Grid occupancy range", () -> {

            for (RoutingResult result : results) {

                double occupancy = result.getCongestionMetrics()

                        .getOccupancyPercentage();

                require(

                        occupancy >= 0 && occupancy <= 100,

                        "Invalid grid occupancy"
                );
            }
        });

        // =====================================
        // TEST 21
        // =====================================

        runTest("Shared-path usage accounting", () -> {

            for (RoutingResult result : results) {

                CongestionMetrics metrics =

                        result.getCongestionMetrics();

                require(

                        metrics.totalWireUsage()

                                >= metrics.occupiedNodes(),

                        "Invalid total usage"
                );

                require(

                        metrics.sharedPathNodes()

                                <= metrics.occupiedNodes(),

                        "Invalid shared-path count"
                );
            }
        });

        // =====================================
        // TEST 22
        // =====================================

        runTest("Longest net ranking", () -> {

            List<NetMetrics> ranking = alu.getLongestNets(5);

            require(ranking.size() <= 5, "Ranking limit ignored");

            for (int i = 1; i < ranking.size(); i++) {

                require(

                        ranking.get(i - 1).wireLength()

                                >= ranking.get(i).wireLength(),

                        "Incorrect wire ranking"
                );
            }
        });

        // =====================================
        // TEST 23
        // =====================================

        runTest("Highest fanout ranking", () -> {

            List<NetMetrics> ranking =

                    alu.getHighestFanOutNets(5);

            require(!ranking.isEmpty(), "Empty fanout ranking");

            require(

                    ranking.get(0).fanOut() == 9,

                    "ALU maximum fanout mismatch"
            );

            for (int i = 1; i < ranking.size(); i++) {

                require(

                        ranking.get(i - 1).fanOut()

                                >= ranking.get(i).fanOut(),

                        "Incorrect fanout ranking"
                );
            }
        });

        // =====================================
        // TEST 24
        // =====================================

        runTest("Highest via ranking", () -> {

            List<NetMetrics> ranking = alu.getHighestViaNets(5);

            for (int i = 1; i < ranking.size(); i++) {

                require(

                        ranking.get(i - 1).viaCount()

                                >= ranking.get(i).viaCount(),

                        "Incorrect via ranking"
                );
            }
        });

        // =====================================
        // TEST 25
        // =====================================

        runTest("Net lookup by electrical bit", () -> {

            for (NetMetrics metric : alu.getNetMetrics()) {

                require(

                        alu.findNet(metric.bit())

                                .orElseThrow()

                                .equals(metric),

                        "Net lookup failed"
                );
            }
        });

        // =====================================
        // TEST 26
        // =====================================

        runTest("Immutable analysis collections", () -> {

            expectImmutable(() -> alu.getNetMetrics().clear());

            expectImmutable(() -> alu.getLayerMetrics().clear());

            expectImmutable(() -> alu.getStatusDistribution().clear());

            expectImmutable(() -> alu.getErrors().clear());

            expectImmutable(() -> alu.getWarnings().clear());
        });

        // =====================================
        // TEST 27
        // =====================================

        runTest("Routing cost preservation", () -> {

            for (RoutingResult result : results) {

                require(

                        result.getTotalRoutingCost()

                                == rawResults.get(

                                        result.getModuleName()

                                ).getTotalRoutingCost(),

                        "Routing cost mismatch"
                );
            }
        });

        // =====================================
        // TEST 28
        // =====================================

        runTest("Search performance accounting", () -> {

            for (RoutingResult result : results) {

                require(

                        result.getTotalExpandedNodes()

                                == rawResults.get(

                                        result.getModuleName()

                                ).getTotalExpandedNodes(),

                        "Expanded node count mismatch"
                );

                require(

                        result.getElapsedMilliseconds() >= 0,

                        "Negative elapsed time"
                );
            }
        });

        // =====================================
        // TEST 29
        // =====================================

        runTest("Combined hardware metrics", () -> {

            require(

                    combined.designCount() == 5,

                    "Hardware count mismatch"
            );

            require(

                    combined.totalPins() == 485,

                    "Combined physical pin mismatch"
            );

            require(

                    combined.totalSignalNets() == 174,

                    "Combined signal net mismatch"
            );

            require(

                    combined.hasConsistentCounts(),

                    "Combined accounting mismatch"
            );
        });

        // =====================================
        // TEST 30
        // =====================================

        runTest("Empty combined result handling", () -> {

            CombinedMetrics empty = combine(List.of());

            require(

                    empty.designCount() == 0,

                    "Empty design count mismatch"
            );

            require(

                    empty.getRoutingSuccessRate() == 0,

                    "Invalid empty success rate"
            );

            require(

                    empty.hasConsistentCounts(),

                    "Invalid empty accounting"
            );
        });

        // =====================================
        // TEST 31
        // =====================================

        runTest("Text report generation", () -> {

            String report = alu.createTextReport();

            require(

                    report.contains("alu_4bit"),

                    "Missing module name"
            );

            require(

                    report.contains("WIRE LENGTH AND VIA ANALYSIS"),

                    "Missing wire analysis"
            );

            require(

                    report.contains("Manufacturing sign-off: NOT PERFORMED"),

                    "Missing sign-off limitation"
            );
        });

        // =====================================
        // TEST 32
        // =====================================

        runTest("Net CSV generation", () -> {

            String csv = alu.createNetCSV();

            require(

                    csv.lines().count()

                            == alu.getTotalNetCount() + 1L,

                    "CSV net row count mismatch"
            );
        });

        // =====================================
        // TEST 33
        // =====================================

        runTest("Metal layer CSV generation", () -> {

            require(

                    alu.createLayerCSV().lines().count()

                            == alu.getLayerCount() + 1L,

                    "Layer CSV row count mismatch"
            );
        });

        // =====================================
        // TEST 34
        // =====================================

        runTest("Combined CSV generation", () -> {

            require(

                    createCombinedCSV(results).lines().count() == 6,

                    "Combined CSV row count mismatch"
            );
        });

        // =====================================
        // REPORT EXPORT DIRECTORY
        // =====================================

        Path reportDirectory = Path.of(

                System.getProperty("user.home"),

                "Documents",

                "SiliconRoute_EDA",

                "routing_reports"
        );

        List<Path> exportedFiles = new ArrayList<>();

        for (RoutingResult result : results) {

            String module = result.getModuleName();

            exportedFiles.add(

                    result.exportTextReport(

                            reportDirectory.resolve(

                                    module + "_routing_report.txt"
                            )
                    )
            );

            exportedFiles.add(

                    result.exportNetCSV(

                            reportDirectory.resolve(

                                    module + "_routing_nets.csv"
                            )
                    )
            );

            exportedFiles.add(

                    result.exportLayerCSV(

                            reportDirectory.resolve(

                                    module + "_routing_layers.csv"
                            )
                    )
            );
        }

        exportedFiles.add(

                exportCombinedCSV(

                        results,

                        reportDirectory.resolve(

                                "combined_routing_summary.csv"
                        )
                )
        );

        // =====================================
        // TEST 35
        // =====================================

        runTest("Report file export verification", () -> {

            require(

                    exportedFiles.size() == 16,

                    "Exported file count mismatch"
            );

            for (Path path : exportedFiles) {

                require(

                        Files.isRegularFile(path),

                        "Missing exported file: " + path
                );

                try {

                    require(

                            Files.size(path) > 0,

                            "Empty exported file: " + path
                    );

                } catch (IOException exception) {

                    throw new AssertionError(exception);
                }
            }
        });

        // =====================================
        // TEST 36
        // =====================================

        runTest("Immutable result after grid modification", () -> {

            DesignRoutingResult temporary =

                    router.route(loadDesignUnchecked("simple_and"));

            RoutingResult snapshot = analyze(temporary);

            long originalWire = snapshot.getTotalWireLength();

            long originalOccupied = snapshot

                    .getCongestionMetrics()

                    .occupiedNodes();

            temporary.getGrid().clearRouting();

            require(

                    snapshot.getTotalWireLength() == originalWire,

                    "Snapshot wire length changed"
            );

            require(

                    snapshot.getCongestionMetrics().occupiedNodes()

                            == originalOccupied,

                    "Snapshot occupancy changed"
            );

            require(

                    snapshot.isFullyRouted(),

                    "Snapshot status changed"
            );
        });

        // =====================================
        // TEST 37
        // =====================================

        runTest("Previous routing results preserved", () -> {

            for (DesignRoutingResult raw : rawResults.values()) {

                require(

                        raw.isGridValid(),

                        "Original routing grid invalid"
                );

                require(

                        raw.getNetlist().isValid(),

                        "Original physical netlist invalid"
                );
            }
        });

        // =====================================
        // ADVANCED ALU ANALYSIS
        // =====================================

        System.out.println();

        System.out.println(
                "=========================================="
        );

        System.out.println(
                "ADVANCED 4-BIT ALU ROUTING ANALYSIS"
        );

        System.out.println(
                "=========================================="
        );

        alu.displayNetRanking(

                "TOP 5 LONGEST NETS",

                alu.getLongestNets(5)
        );

        alu.displayNetRanking(

                "TOP 5 HIGHEST FANOUT NETS",

                alu.getHighestFanOutNets(5)
        );

        alu.displayNetRanking(

                "TOP 5 VIA-INTENSIVE NETS",

                alu.getHighestViaNets(5)
        );

        alu.displayNetRanking(

                "TOP 5 MOST EXPENSIVE NETS",

                alu.getMostExpensiveNets(5)
        );

        alu.displayIncompleteNets();

        displayCombinedSummary(results);

        // =====================================
        // EXPORT SUMMARY
        // =====================================

        System.out.println();

        System.out.println(
                "=========================================="
        );

        System.out.println(
                "ROUTING REPORT EXPORT SUMMARY"
        );

        System.out.println(
                "=========================================="
        );

        System.out.println(

                "Report directory: " + reportDirectory
        );

        System.out.println(

                "Exported files: " + exportedFiles.size()
        );

        for (Path path : exportedFiles) {

            System.out.println(

                    "EXPORTED: " + path.getFileName()
            );
        }

        // =====================================
        // FINAL TEST REPORT
        // =====================================

        System.out.println();

        System.out.println(
                "=========================================="
        );

        System.out.println(
                "FINAL ROUTING RESULT TEST REPORT"
        );

        System.out.println(
                "=========================================="
        );

        int totalTests = passedTests + failedTests;

        System.out.println("Total tests: " + totalTests);

        System.out.println("Passed tests: " + passedTests);

        System.out.println("Failed tests: " + failedTests);

        System.out.printf(

                Locale.US,

                "Pass rate: %.2f%%%n",

                percentage(passedTests, totalTests)
        );

        if (failedTests == 0) {

            System.out.println();

            System.out.println(
                    "ALL 37 ROUTING RESULT TESTS PASSED!"
            );

            System.out.println(
                    "ROUTING PERFORMANCE ANALYSIS: VERIFIED"
            );

            System.out.println(
                    "NET CLASSIFICATION: VERIFIED"
            );

            System.out.println(
                    "SINK CONNECTIVITY METRICS: VERIFIED"
            );

            System.out.println(
                    "WIRE LENGTH ANALYSIS: VERIFIED"
            );

            System.out.println(
                    "HPWL AND MST COMPARISON: VERIFIED"
            );

            System.out.println(
                    "VIA ACCOUNTING: VERIFIED"
            );

            System.out.println(
                    "METAL LAYER ANALYSIS: VERIFIED"
            );

            System.out.println(
                    "SHARED-PATH USAGE ANALYSIS: VERIFIED"
            );

            System.out.println(
                    "NET PERFORMANCE RANKINGS: VERIFIED"
            );

            System.out.println(
                    "IMMUTABLE ROUTING SNAPSHOTS: VERIFIED"
            );

            System.out.println(
                    "ALL FIVE HARDWARE DESIGNS: ANALYZED"
            );

            System.out.println(
                    "174 SIGNAL NETS: PRESERVED"
            );

            System.out.println(
                    "485 PHYSICAL PINS: PRESERVED"
            );

            System.out.println(
                    "16 ROUTING REPORT FILES: EXPORTED"
            );

            System.out.println(
                    "INDEPENDENT ROUTING VALIDATION: NOT PERFORMED"
            );

            System.out.println();

            System.out.println(
                    "DAY 14 STEP 7 COMPLETE!"
            );

            System.out.println();

            System.out.println(
                    "NEXT: RoutingValidator.java"
            );

        } else {

            throw new AssertionError(

                    "Routing result tests failed"
            );
        }

        System.out.println(
                "=========================================="
        );
    }

    private static YosysDesign loadDesignUnchecked(

            String module

    ) {

        try {

            return loadDesign(module);

        } catch (IOException exception) {

            throw new IllegalStateException(

                    "Unable to load design: " + module,

                    exception
            );
        }
    }
}
