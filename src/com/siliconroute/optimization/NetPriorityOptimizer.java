package com.siliconroute.optimization;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import java.util.ArrayList;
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
import com.siliconroute.realrouting.RoutingNet;
import com.siliconroute.realrouting.RoutingPin.GridPoint;
import com.siliconroute.realrouting.PhysicalNetlistBuilder;
import com.siliconroute.realrouting.PhysicalNetlistBuilder.PhysicalNetlist;

import com.siliconroute.realrouting.MultiLayerRouter;
import com.siliconroute.realrouting.MultiLayerRouter.RouterOptions;
import com.siliconroute.realrouting.MultiLayerRouter.NetRouteResult;
import com.siliconroute.realrouting.MultiLayerRouter.DesignRoutingResult;

import com.siliconroute.optimization.CongestionHistory.NetHistory;

import com.siliconroute.optimization.RoutingConflictAnalyzer.ConflictReport;
import com.siliconroute.optimization.RoutingConflictAnalyzer.SinkConflict;
import com.siliconroute.optimization.RoutingConflictAnalyzer.ConflictType;

public final class NetPriorityOptimizer {

    public static final String VERSION = "V14";

    private static final Path EDA_DIRECTORY = Path.of(
            System.getProperty("user.home"),
            "Documents",
            "SiliconRoute_EDA"
    );

    private static final Path REPORT_DIRECTORY =
            EDA_DIRECTORY.resolve("priority_reports");

    private static int passedTests;
    private static int failedTests;

    // =========================================
    // PRIORITY STRATEGIES
    // =========================================

    public enum PriorityStrategy {

        FAILED_NET_FIRST,

        FANOUT_FIRST,

        SHORT_NET_FIRST,

        CONGESTION_AWARE,

        BALANCED_ADAPTIVE
    }

    // =========================================
    // PRIORITY CONFIGURATION
    // =========================================

    public record PriorityOptions(
            double failedSinkWeight,
            double failureRatioWeight,
            double fanoutWeight,
            double shortNetWeight,
            double conflictWeight,
            double historyWeight,
            double recurrenceWeight,
            double blockerImpactWeight,
            double disruptionWeight,
            int maximumBlockersPerTarget
    ) {

        public PriorityOptions {

            double[] weights = {
                    failedSinkWeight,
                    failureRatioWeight,
                    fanoutWeight,
                    shortNetWeight,
                    conflictWeight,
                    historyWeight,
                    recurrenceWeight,
                    blockerImpactWeight,
                    disruptionWeight
            };

            for (double weight : weights) {

                if (!Double.isFinite(weight)
                        || weight < 0
                        || weight > 1000000) {

                    throw new IllegalArgumentException(
                            "Invalid priority weight"
                    );
                }
            }

            if (maximumBlockersPerTarget <= 0
                    || maximumBlockersPerTarget > 1000) {

                throw new IllegalArgumentException(
                        "Invalid blocker selection limit"
                );
            }
        }

        public static PriorityOptions createDefault() {

            return new PriorityOptions(
                    35.0,
                    20.0,
                    10.0,
                    10.0,
                    15.0,
                    10.0,
                    5.0,
                    20.0,
                    15.0,
                    3
            );
        }

        public PriorityOptions withMaximumBlockers(
                int limit) {

            return new PriorityOptions(
                    failedSinkWeight,
                    failureRatioWeight,
                    fanoutWeight,
                    shortNetWeight,
                    conflictWeight,
                    historyWeight,
                    recurrenceWeight,
                    blockerImpactWeight,
                    disruptionWeight,
                    limit
            );
        }
    }

    // =========================================
    // NET PRIORITY RECORD
    // =========================================

    public record NetPriority(
            BitRef bit,
            String netName,
            boolean routable,
            boolean fullyRouted,
            int fanout,
            int connectedSinks,
            int failedSinks,
            long hpwl,
            long wireLength,
            int viaCount,
            int occupancyConflicts,
            int uniqueBlockingNets,
            long blockedNodeHits,
            double targetHotspotPressure,
            double historicalPenalty,
            int historicalObservations,
            double recoveryScore,
            double blockerScore,
            double priorityScore
    ) {

        public NetPriority {

            Objects.requireNonNull(bit);
            Objects.requireNonNull(netName);
        }

        public boolean requiresRecovery() {

            return routable && failedSinks > 0;
        }

        public boolean isHistoricalBlocker() {

            return historicalObservations > 0;
        }

        public int getTotalSinks() {

            return connectedSinks + failedSinks;
        }

        public double getFailureRatio() {

            return getTotalSinks() == 0

                    ? 0.0

                    : failedSinks
                            / (double) getTotalSinks();
        }

        public double getConnectivityPercentage() {

            return getTotalSinks() == 0

                    ? 0.0

                    : connectedSinks * 100.0
                            / getTotalSinks();
        }

        public String getElectricalName() {

            return electricalName(bit);
        }
    }

    // =========================================
    // BLOCKING NET CANDIDATE
    // =========================================

    public record BlockerCandidate(
            BitRef targetBit,
            String targetName,
            BitRef blockerBit,
            String blockerName,
            int affectedTargetSinks,
            long blockedNodeHits,
            int globallyAffectedSinks,
            int connectedSinksAtRisk,
            long existingWireLength,
            int existingVias,
            double historicalPenalty,
            double selectionScore
    ) {

        public BlockerCandidate {

            Objects.requireNonNull(targetBit);
            Objects.requireNonNull(blockerBit);

            Objects.requireNonNull(targetName);
            Objects.requireNonNull(blockerName);

            if (targetBit.equals(blockerBit)) {

                throw new IllegalArgumentException(
                        "A net cannot block itself"
                );
            }
        }
    }

    // =========================================
    // RECOVERY PLAN
    // =========================================

    public record RecoveryPlan(
            NetPriority target,
            List<BlockerCandidate> blockers
    ) {

        public RecoveryPlan {

            Objects.requireNonNull(target);

            blockers = List.copyOf(blockers);

            if (!target.requiresRecovery()) {

                throw new IllegalArgumentException(
                        "Target does not require recovery"
                );
            }
        }

        public int getBlockerCount() {

            return blockers.size();
        }

        public int getConnectedSinksAtRisk() {

            return blockers.stream()
                    .mapToInt(
                            BlockerCandidate
                                    ::connectedSinksAtRisk
                    )
                    .sum();
        }

        public boolean hasBlockers() {

            return !blockers.isEmpty();
        }
    }

    // =========================================
    // INTERNAL CONFLICT ACCUMULATOR
    // =========================================

    private static final class BlockerImpact {

        private int affectedSinks;

        private long blockedNodeHits;

        private void observe(int hits) {

            affectedSinks++;

            blockedNodeHits += hits;
        }
    }

    private static final class TargetImpact {

        private int occupancyConflicts;

        private long blockedNodeHits;

        private double hotspotPressureSum;

        private long hotspotSamples;

        private final Map<BitRef, BlockerImpact> blockers =
                new LinkedHashMap<>();

        private double getAverageHotspotPressure() {

            return hotspotSamples == 0

                    ? 0.0

                    : hotspotPressureSum / hotspotSamples;
        }
    }

    // =========================================
    // OPTIMIZATION RESULT
    // =========================================

    public static final class PriorityResult {

        private final String moduleName;

        private final int layerCount;

        private final PriorityStrategy strategy;

        private final PriorityOptions options;

        private final List<NetPriority> priorities;

        private final Map<BitRef, NetPriority> index;

        private final List<RecoveryPlan> recoveryPlans;

        private final List<NetPriority> blockingNetRanking;

        private final double elapsedMilliseconds;

        private PriorityResult(
                String moduleName,
                int layerCount,
                PriorityStrategy strategy,
                PriorityOptions options,
                List<NetPriority> priorities,
                List<RecoveryPlan> recoveryPlans,
                List<NetPriority> blockingNetRanking,
                double elapsedMilliseconds) {

            this.moduleName = moduleName;

            this.layerCount = layerCount;

            this.strategy = strategy;

            this.options = options;

            this.priorities = List.copyOf(priorities);

            this.recoveryPlans =
                    List.copyOf(recoveryPlans);

            this.blockingNetRanking =
                    List.copyOf(blockingNetRanking);

            this.elapsedMilliseconds =
                    elapsedMilliseconds;

            Map<BitRef, NetPriority> map =
                    new LinkedHashMap<>();

            for (NetPriority priority : priorities) {

                map.put(
                        priority.bit(),
                        priority
                );
            }

            this.index = Map.copyOf(map);
        }

        public String getModuleName() {

            return moduleName;
        }

        public int getLayerCount() {

            return layerCount;
        }

        public PriorityStrategy getStrategy() {

            return strategy;
        }

        public PriorityOptions getOptions() {

            return options;
        }

        public List<NetPriority> getPriorities() {

            return priorities;
        }

        public List<RecoveryPlan> getRecoveryPlans() {

            return recoveryPlans;
        }

        public List<NetPriority> getBlockingNetRanking() {

            return blockingNetRanking;
        }

        public double getElapsedMilliseconds() {

            return elapsedMilliseconds;
        }

        public int getTotalNetCount() {

            return priorities.size();
        }

        public int getRecoveryTargetCount() {

            return recoveryPlans.size();
        }

        public int getBlockingNetCount() {

            return blockingNetRanking.size();
        }

        public int getFailedSinkCount() {

            return priorities.stream()
                    .mapToInt(NetPriority::failedSinks)
                    .sum();
        }

        public int getConnectedSinkCount() {

            return priorities.stream()
                    .mapToInt(NetPriority::connectedSinks)
                    .sum();
        }

        public int getFullyRoutedNetCount() {

            return (int) priorities.stream()
                    .filter(NetPriority::fullyRouted)
                    .count();
        }

        public int getTotalSelectedBlockers() {

            return recoveryPlans.stream()
                    .mapToInt(
                            RecoveryPlan::getBlockerCount
                    )
                    .sum();
        }

        public Set<BitRef> getUniqueSelectedBlockers() {

            Set<BitRef> bits = new HashSet<>();

            for (RecoveryPlan plan : recoveryPlans) {

                for (BlockerCandidate candidate
                        : plan.blockers()) {

                    bits.add(candidate.blockerBit());
                }
            }

            return Set.copyOf(bits);
        }

        public Optional<NetPriority> findNet(BitRef bit) {

            return Optional.ofNullable(
                    index.get(bit)
            );
        }

        public Optional<RecoveryPlan> findRecoveryPlan(
                BitRef bit) {

            return recoveryPlans.stream()

                    .filter(plan ->
                            plan.target().bit().equals(bit))

                    .findFirst();
        }

        public List<NetPriority> getTopRecoveryTargets(
                int limit) {

            checkLimit(limit);

            return recoveryPlans.stream()

                    .map(RecoveryPlan::target)

                    .limit(limit)

                    .toList();
        }

        public List<NetPriority> getTopBlockingNets(
                int limit) {

            checkLimit(limit);

            return blockingNetRanking.stream()

                    .limit(limit)

                    .toList();
        }

        public List<String> validateResult() {

            List<String> errors =
                    new ArrayList<>();

            Set<BitRef> seen =
                    new HashSet<>();

            Set<BitRef> recoveryBits =
                    new HashSet<>();

            for (NetPriority priority : priorities) {

                if (!seen.add(priority.bit())) {

                    errors.add(
                            "Duplicate priority net"
                    );
                }

                if (!Double.isFinite(
                        priority.priorityScore())

                        || priority.priorityScore() < 0

                        || !Double.isFinite(
                                priority.recoveryScore())

                        || !Double.isFinite(
                                priority.blockerScore())) {

                    errors.add(
                            "Invalid priority score"
                    );
                }

                if (priority.requiresRecovery()) {

                    recoveryBits.add(priority.bit());
                }
            }

            Set<BitRef> planned =
                    new HashSet<>();

            for (RecoveryPlan plan : recoveryPlans) {

                BitRef targetBit =
                        plan.target().bit();

                if (!planned.add(targetBit)) {

                    errors.add(
                            "Duplicate recovery target"
                    );
                }

                if (!recoveryBits.contains(targetBit)) {

                    errors.add(
                            "Invalid recovery target"
                    );
                }

                if (plan.getBlockerCount()
                        > options.maximumBlockersPerTarget()) {

                    errors.add(
                            "Blocker selection limit exceeded"
                    );
                }

                Set<BitRef> selected =
                        new HashSet<>();

                for (BlockerCandidate candidate
                        : plan.blockers()) {

                    if (!candidate.targetBit()
                            .equals(targetBit)

                            || candidate.blockerBit()
                                    .equals(targetBit)

                            || !index.containsKey(
                                    candidate.blockerBit())

                            || !selected.add(
                                    candidate.blockerBit())

                            || !Double.isFinite(
                                    candidate.selectionScore())) {

                        errors.add(
                                "Invalid blocker candidate"
                        );
                    }
                }
            }

            if (!planned.equals(recoveryBits)) {

                errors.add(
                        "Missing recovery targets"
                );
            }

            return List.copyOf(errors);
        }

        public boolean isValid() {

            return validateResult().isEmpty();
        }

        public String createTextReport() {

            StringBuilder output =
                    new StringBuilder();

            output.append(
                    "SILICONROUTE V14 - NET PRIORITY REPORT\n"
            );

            output.append(
                    "========================================\n"
            );

            output.append("Module: ")
                    .append(moduleName)
                    .append("\n");

            output.append("Metal layers: ")
                    .append(layerCount)
                    .append("\n");

            output.append("Strategy: ")
                    .append(strategy)
                    .append("\n");

            output.append("Total nets: ")
                    .append(getTotalNetCount())
                    .append("\n");

            output.append("Fully routed nets: ")
                    .append(getFullyRoutedNetCount())
                    .append("\n");

            output.append("Recovery targets: ")
                    .append(getRecoveryTargetCount())
                    .append("\n");

            output.append("Failed sinks: ")
                    .append(getFailedSinkCount())
                    .append("\n");

            output.append("Connected sinks: ")
                    .append(getConnectedSinkCount())
                    .append("\n");

            output.append("Historical blocking nets: ")
                    .append(getBlockingNetCount())
                    .append("\n");

            output.append("Selected blocker references: ")
                    .append(getTotalSelectedBlockers())
                    .append("\n");

            output.append("Unique selected blockers: ")
                    .append(getUniqueSelectedBlockers().size())
                    .append("\n");

            output.append(
                    "\nTOP RECOVERY TARGETS\n"
            );

            int rank = 1;

            for (NetPriority net
                    : getTopRecoveryTargets(10)) {

                output.append(String.format(
                        Locale.US,

                        "%d. %s | Failed sinks: %d"
                        + " | Blockers: %d"
                        + " | Score: %.4f%n",

                        rank++,
                        net.netName(),
                        net.failedSinks(),
                        net.uniqueBlockingNets(),
                        net.priorityScore()
                ));
            }

            output.append(
                    "\nTOP GLOBAL BLOCKING NETS\n"
            );

            rank = 1;

            for (NetPriority net
                    : getTopBlockingNets(10)) {

                output.append(String.format(
                        Locale.US,

                        "%d. %s | Historical penalty: %.4f"
                        + " | Blocker score: %.4f%n",

                        rank++,
                        net.netName(),
                        net.historicalPenalty(),
                        net.blockerScore()
                ));
            }

            output.append(
                    "\nTOP RECOVERY PLANS\n"
            );

            for (RecoveryPlan plan
                    : recoveryPlans.stream()
                            .limit(5)
                            .toList()) {

                output.append(
                        plan.target().netName()
                ).append("\n");

                for (BlockerCandidate candidate
                        : plan.blockers()) {

                    output.append(String.format(
                            Locale.US,

                            "  Candidate: %s"
                            + " | Affected sinks: %d"
                            + " | Connected sinks at risk: %d"
                            + " | Score: %.4f%n",

                            candidate.blockerName(),
                            candidate.affectedTargetSinks(),
                            candidate.connectedSinksAtRisk(),
                            candidate.selectionScore()
                    ));
                }
            }

            output.append("\nPriority result valid: ")
                    .append(isValid())
                    .append("\n");

            output.append(String.format(
                    Locale.US,
                    "Priority analysis time: %.3f ms%n",
                    elapsedMilliseconds
            ));

            output.append(
                    "\nScores are heuristic priorities.\n"
            );

            output.append(
                    "Blocking candidates are path-specific.\n"
            );

            output.append(
                    "Routing improvement: NOT MEASURED\n"
            );

            output.append(
                    "Rip-up performed: NO\n"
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

        // =====================================
        // PRIORITY CSV
        // =====================================

        public String createPriorityCSV() {

            StringBuilder output =
                    new StringBuilder();

            output.append(
                    "Rank,Strategy,Net,Electrical_Bit,"
                    + "Routable,Fully_Routed,Fanout,"
                    + "Connected_Sinks,Failed_Sinks,"
                    + "HPWL,Wire_Length,Vias,"
                    + "Occupancy_Conflicts,Unique_Blockers,"
                    + "Blocked_Node_Hits,Hotspot_Pressure,"
                    + "Historical_Penalty,Historical_Observations,"
                    + "Recovery_Score,Blocker_Score,"
                    + "Priority_Score\n"
            );

            int rank = 1;

            for (NetPriority net : priorities) {

                output.append(row(
                        rank++,
                        strategy,
                        net.netName(),
                        net.getElectricalName(),
                        net.routable(),
                        net.fullyRouted(),
                        net.fanout(),
                        net.connectedSinks(),
                        net.failedSinks(),
                        net.hpwl(),
                        net.wireLength(),
                        net.viaCount(),
                        net.occupancyConflicts(),
                        net.uniqueBlockingNets(),
                        net.blockedNodeHits(),
                        decimal(net.targetHotspotPressure()),
                        decimal(net.historicalPenalty()),
                        net.historicalObservations(),
                        decimal(net.recoveryScore()),
                        decimal(net.blockerScore()),
                        decimal(net.priorityScore())
                ));
            }

            return output.toString();
        }

        // =====================================
        // RECOVERY PLAN CSV
        // =====================================

        public String createRecoveryCSV() {

            StringBuilder output =
                    new StringBuilder();

            output.append(
                    "Recovery_Rank,Target_Net,Target_Bit,"
                    + "Failed_Sinks,Connected_Sinks,"
                    + "Priority_Score,Selected_Blockers,"
                    + "Connected_Sinks_At_Risk,"
                    + "Candidate_Names\n"
            );

            int rank = 1;

            for (RecoveryPlan plan : recoveryPlans) {

                List<String> names =
                        plan.blockers().stream()

                                .map(
                                        BlockerCandidate
                                                ::blockerName
                                )

                                .toList();

                output.append(row(
                        rank++,
                        plan.target().netName(),
                        plan.target().getElectricalName(),
                        plan.target().failedSinks(),
                        plan.target().connectedSinks(),
                        decimal(
                                plan.target().priorityScore()
                        ),
                        plan.getBlockerCount(),
                        plan.getConnectedSinksAtRisk(),
                        String.join(";", names)
                ));
            }

            return output.toString();
        }

        // =====================================
        // BLOCKER CANDIDATE CSV
        // =====================================

        public String createBlockerCSV() {

            StringBuilder output =
                    new StringBuilder();

            output.append(
                    "Recovery_Rank,Target_Net,Target_Bit,"
                    + "Candidate_Rank,Blocking_Net,Blocking_Bit,"
                    + "Affected_Target_Sinks,Blocked_Node_Hits,"
                    + "Globally_Affected_Sinks,"
                    + "Connected_Sinks_At_Risk,"
                    + "Existing_Wire_Length,Existing_Vias,"
                    + "Historical_Penalty,Selection_Score\n"
            );

            int recoveryRank = 1;

            for (RecoveryPlan plan : recoveryPlans) {

                int blockerRank = 1;

                for (BlockerCandidate blocker
                        : plan.blockers()) {

                    output.append(row(
                            recoveryRank,
                            blocker.targetName(),
                            electricalName(
                                    blocker.targetBit()
                            ),
                            blockerRank++,
                            blocker.blockerName(),
                            electricalName(
                                    blocker.blockerBit()
                            ),
                            blocker.affectedTargetSinks(),
                            blocker.blockedNodeHits(),
                            blocker.globallyAffectedSinks(),
                            blocker.connectedSinksAtRisk(),
                            blocker.existingWireLength(),
                            blocker.existingVias(),
                            decimal(
                                    blocker.historicalPenalty()
                            ),
                            decimal(
                                    blocker.selectionScore()
                            )
                    ));
                }

                recoveryRank++;
            }

            return output.toString();
        }

        // =====================================
        // GLOBAL BLOCKING NET CSV
        // =====================================

        public String createGlobalBlockerCSV() {

            StringBuilder output =
                    new StringBuilder();

            output.append(
                    "Rank,Net,Electrical_Bit,Fanout,"
                    + "Connected_Sinks,Failed_Sinks,"
                    + "Wire_Length,Vias,Historical_Penalty,"
                    + "Historical_Observations,Blocker_Score\n"
            );

            int rank = 1;

            for (NetPriority net
                    : blockingNetRanking) {

                output.append(row(
                        rank++,
                        net.netName(),
                        net.getElectricalName(),
                        net.fanout(),
                        net.connectedSinks(),
                        net.failedSinks(),
                        net.wireLength(),
                        net.viaCount(),
                        decimal(net.historicalPenalty()),
                        net.historicalObservations(),
                        decimal(net.blockerScore())
                ));
            }

            return output.toString();
        }

        public List<Path> exportReports(String prefix)
                throws IOException {

            validatePrefix(prefix);

            return List.of(

                    writeReport(
                            prefix + "_priority_report.txt",
                            createTextReport()
                    ),

                    writeReport(
                            prefix + "_net_priorities.csv",
                            createPriorityCSV()
                    ),

                    writeReport(
                            prefix + "_recovery_plan.csv",
                            createRecoveryCSV()
                    ),

                    writeReport(
                            prefix + "_blocker_candidates.csv",
                            createBlockerCSV()
                    ),

                    writeReport(
                            prefix + "_global_blockers.csv",
                            createGlobalBlockerCSV()
                    )
            );
        }
    }

    // =========================================
    // OPTIMIZER CONFIGURATION
    // =========================================

    private final PriorityOptions options;

    public NetPriorityOptimizer() {

        this(PriorityOptions.createDefault());
    }

    public NetPriorityOptimizer(
            PriorityOptions options) {

        this.options =
                Objects.requireNonNull(options);
    }

    public PriorityOptions getOptions() {

        return options;
    }

    // =========================================
    // GENERAL UTILITIES
    // =========================================

    private static String electricalName(BitRef bit) {

        return bit.isSignal()

                ? "SIGNAL(" + bit.getSignalId() + ")"

                : "CONSTANT(" + bit.getConstant() + ")";
    }

    private static double normalize(
            double value,
            double maximum) {

        if (maximum <= 0) {

            return 0.0;
        }

        return Math.max(
                0.0,

                Math.min(
                        1.0,
                        value / maximum
                )
        );
    }

    private static void checkLimit(int limit) {

        if (limit < 0) {

            throw new IllegalArgumentException(
                    "Negative ranking limit"
            );
        }
    }

    private static String decimal(double value) {

        return String.format(
                Locale.US,
                "%.4f",
                value
        );
    }

    private static String row(Object... values) {

        StringBuilder output =
                new StringBuilder();

        for (int i = 0; i < values.length; i++) {

            if (i > 0) {

                output.append(",");
            }

            Object value = values[i];

            if (value instanceof Number
                    || value instanceof Boolean) {

                output.append(value);

            } else {

                output.append("\"");

                output.append(
                        String.valueOf(value)
                                .replace("\"", "\"\"")
                );

                output.append("\"");
            }
        }

        output.append("\n");

        return output.toString();
    }

    private static void validatePrefix(String prefix) {

        if (prefix == null

                || !prefix.matches("[A-Za-z0-9_-]+")) {

            throw new IllegalArgumentException(
                    "Invalid report prefix"
            );
        }
    }

    private static Path writeReport(
            String fileName,
            String content) throws IOException {

        Files.createDirectories(REPORT_DIRECTORY);

        Path path =
                REPORT_DIRECTORY.resolve(fileName);

        Files.writeString(
                path,
                content,
                StandardCharsets.UTF_8
        );

        return path;
    }

    // =========================================
    // INPUT VALIDATION
    // =========================================

    private static void validateInputs(
            DesignRoutingResult routing,
            ConflictReport report,
            CongestionHistory history) {

        Objects.requireNonNull(routing);

        Objects.requireNonNull(report);

        Objects.requireNonNull(history);

        if (!routing.getGrid().isValid()) {

            throw new IllegalArgumentException(
                    "Invalid routing grid"
            );
        }

        if (!report.isAnalysisComplete()) {

            throw new IllegalArgumentException(
                    "Incomplete conflict report"
            );
        }

        if (!history.isValid()) {

            throw new IllegalArgumentException(
                    "Invalid congestion history"
            );
        }

        if (!routing.getModuleName().equals(
                history.getModuleName())

                || !routing.getModuleName().equals(
                        report.getModuleName())) {

            throw new IllegalArgumentException(
                    "Hardware module mismatch"
            );
        }

        if (routing.getNetlist().getConfig()
                != history.getConfig()) {

            throw new IllegalArgumentException(
                    "Routing configuration mismatch"
            );
        }

        if (history.getIterationCount() == 0) {

            throw new IllegalArgumentException(
                    "Congestion history is empty"
            );
        }

        // Reuse the Step 2 observation audit.
        // This verifies report/grid consistency.

        CongestionHistory.IterationObservation observation =
                CongestionHistory.createObservation(
                        "PRIORITY_INPUT_AUDIT",
                        routing,
                        report
                );

        if (observation.getTotalBlockedNodeHits()
                != history.getCurrentConflictHits()) {

            throw new IllegalArgumentException(
                    "History does not match current conflicts"
            );
        }

        Map<GridPoint, Integer> expectedHits =
                new HashMap<>();

        for (var node : observation.nodes()) {

            expectedHits.merge(
                    node.location(),
                    node.hits(),
                    Integer::sum
            );
        }

        Map<GridPoint, Integer> actualHits =
                new HashMap<>();

        for (var node : history.getNodeHistory()) {

            if (node.currentHits() > 0) {

                actualHits.put(
                        node.location(),
                        node.currentHits()
                );
            }
        }

        if (!expectedHits.equals(actualHits)) {

            throw new IllegalArgumentException(
                    "Current hotspot history mismatch"
            );
        }

        Map<BitRef, Integer> expectedNets =
                new HashMap<>();

        for (var net : observation.nets()) {

            expectedNets.put(
                    net.bit(),
                    net.affectedSinks()
            );
        }

        Map<BitRef, Integer> actualNets =
                new HashMap<>();

        for (NetHistory net : history.getNetHistory()) {

            if (net.currentAffectedSinks() > 0) {

                actualNets.put(
                        net.bit(),
                        net.currentAffectedSinks()
                );
            }
        }

        if (!expectedNets.equals(actualNets)) {

            throw new IllegalArgumentException(
                    "Current blocker history mismatch"
            );
        }
    }

    // =========================================
    // CONFLICT IMPACT ANALYSIS
    // =========================================

    private static Map<BitRef, TargetImpact>
            collectTargetImpacts(
                    DesignRoutingResult routing,
                    ConflictReport report,
                    CongestionHistory history) {

        Map<BitRef, TargetImpact> impacts =
                new LinkedHashMap<>();

        for (SinkConflict conflict
                : report.getConflicts()) {

            if (conflict.type()
                    != ConflictType.OCCUPANCY_CONFLICT) {

                continue;
            }

            BitRef targetBit =
                    conflict.netBit();

            TargetImpact target =
                    impacts.computeIfAbsent(
                            targetBit,
                            key -> new TargetImpact()
                    );

            target.occupancyConflicts++;

            for (var entry
                    : conflict.getBlockingNets()
                            .entrySet()) {

                BitRef blockerBit =
                        entry.getKey();

                int hits =
                        entry.getValue();

                if (targetBit.equals(blockerBit)) {

                    throw new IllegalArgumentException(
                            "Self-blocking conflict detected"
                    );
                }

                if (hits <= 0) {

                    throw new IllegalArgumentException(
                            "Invalid blocker hit count"
                    );
                }

                target.blockedNodeHits += hits;

                target.blockers.computeIfAbsent(
                        blockerBit,

                        key -> new BlockerImpact()

                ).observe(hits);
            }

            for (GridPoint point
                    : conflict.diagnosticPath().path()) {

                Optional<BitRef> owner =
                        routing.getGrid()
                                .getWireOwner(point);

                if (owner.isPresent()

                        && !owner.get().equals(
                                targetBit)) {

                    target.hotspotPressureSum +=
                            history.getNodePenalty(point);

                    target.hotspotSamples++;
                }
            }
        }

        return impacts;
    }

    // =========================================
    // STRATEGY SCORE
    // =========================================

    private static double calculateStrategyScore(
            PriorityStrategy strategy,
            double failure,
            double failureRatio,
            double fanout,
            double shortness,
            double conflict,
            double pressure,
            double balancedScore) {

        return switch (strategy) {

            case FAILED_NET_FIRST ->

                    70 * failure

                    + 30 * failureRatio;

            case FANOUT_FIRST ->

                    80 * fanout

                    + 20 * failure;

            case SHORT_NET_FIRST ->

                    80 * shortness

                    + 20 * failureRatio;

            case CONGESTION_AWARE ->

                    35 * conflict

                    + 35 * pressure

                    + 20 * failure

                    + 10 * shortness;

            case BALANCED_ADAPTIVE ->

                    balancedScore;
        };
    }

    // =========================================
    // MAIN PRIORITY OPTIMIZATION
    // =========================================

    public PriorityResult optimize(
            DesignRoutingResult routing,
            ConflictReport report,
            CongestionHistory history,
            PriorityStrategy strategy) {

        long start = System.nanoTime();

        Objects.requireNonNull(strategy);

        validateInputs(
                routing,
                report,
                history
        );

        Map<BitRef, TargetImpact> impacts =
                collectTargetImpacts(
                        routing,
                        report,
                        history
                );

        Map<BitRef, NetRouteResult> routes =
                new LinkedHashMap<>();

        Map<BitRef, NetHistory> historicalNets =
                new HashMap<>();

        for (NetHistory net : history.getNetHistory()) {

            historicalNets.put(
                    net.bit(),
                    net
            );
        }

        int maximumFailedSinks = 1;

        int maximumFanout = 1;

        long maximumHPWL = 1;

        long maximumWireLength = 1;

        long maximumConflictHits = 1;

        double maximumPressure = 1;

        double maximumHistoricalPenalty = 1;

        int maximumAffectedSinks = 1;

        int maximumConnectedSinks = 1;

        for (NetRouteResult route
                : routing.getResults()) {

            RoutingNet net = route.net();

            if (routes.put(
                    net.getBit(),
                    route) != null) {

                throw new IllegalArgumentException(
                        "Duplicate routed net"
                );
            }

            maximumFailedSinks = Math.max(
                    maximumFailedSinks,
                    route.getFailedSinkCount()
            );

            maximumFanout = Math.max(
                    maximumFanout,
                    net.getFanOut()
            );

            maximumHPWL = Math.max(
                    maximumHPWL,
                    net.calculateHPWL()
            );

            maximumWireLength = Math.max(
                    maximumWireLength,
                    route.getWireLength()
            );

            maximumConnectedSinks = Math.max(
                    maximumConnectedSinks,
                    route.getConnectedSinkCount()
            );
        }

        for (TargetImpact impact : impacts.values()) {

            maximumConflictHits = Math.max(
                    maximumConflictHits,
                    impact.blockedNodeHits
            );

            maximumPressure = Math.max(
                    maximumPressure,
                    impact.getAverageHotspotPressure()
            );
        }

        for (NetHistory net : historicalNets.values()) {

            maximumHistoricalPenalty = Math.max(
                    maximumHistoricalPenalty,
                    net.adaptivePenalty()
            );

            maximumAffectedSinks = Math.max(
                    maximumAffectedSinks,
                    net.currentAffectedSinks()
            );
        }

        List<NetPriority> priorities =
                new ArrayList<>();

        Map<BitRef, NetPriority> priorityIndex =
                new LinkedHashMap<>();

        // =====================================
        // CALCULATE NET SCORES
        // =====================================

        for (NetRouteResult route
                : routing.getResults()) {

            RoutingNet net = route.net();

            BitRef bit = net.getBit();

            TargetImpact impact =
                    impacts.getOrDefault(
                            bit,
                            new TargetImpact()
                    );

            NetHistory historical =
                    historicalNets.get(bit);

            int failed =
                    route.getFailedSinkCount();

            int connected =
                    route.getConnectedSinkCount();

            long totalSinks =
                    (long) failed + connected;

            double failure =
                    normalize(
                            failed,
                            maximumFailedSinks
                    );

            double failureRatio =
                    totalSinks == 0

                    ? 0.0

                    : failed / (double) totalSinks;

            double fanout =
                    normalize(
                            net.getFanOut(),
                            maximumFanout
                    );

            double shortness =
                    1.0 - normalize(
                            net.calculateHPWL(),
                            maximumHPWL
                    );

            double conflict =
                    normalize(
                            impact.blockedNodeHits,
                            maximumConflictHits
                    );

            double pressure =
                    normalize(
                            impact.getAverageHotspotPressure(),
                            maximumPressure
                    );

            double historicalPenalty =
                    historical == null

                    ? 0.0

                    : historical.adaptivePenalty();

            int historicalObservations =
                    historical == null

                    ? 0

                    : historical.observedIterations();

            double recurrence =
                    historical == null

                    ? 0.0

                    : normalize(
                            Math.max(
                                    0,
                                    historicalObservations - 1
                            ),

                            Math.max(
                                    1,
                                    history.getIterationCount() - 1
                            )
                    );

            double balancedScore =

                    options.failedSinkWeight()
                            * failure

                    + options.failureRatioWeight()
                            * failureRatio

                    + options.fanoutWeight()
                            * fanout

                    + options.shortNetWeight()
                            * shortness

                    + options.conflictWeight()
                            * conflict

                    + options.historyWeight()
                            * pressure

                    + options.recurrenceWeight()
                            * recurrence;

            boolean recoveryRequired =
                    net.isRoutable() && failed > 0;

            double priorityScore =
                    recoveryRequired

                    ? calculateStrategyScore(
                            strategy,
                            failure,
                            failureRatio,
                            fanout,
                            shortness,
                            conflict,
                            pressure,
                            balancedScore
                    )

                    : 0.0;

            double blockerScore = 0.0;

            if (historical != null) {

                double historicalImpact =
                        normalize(
                                historicalPenalty,
                                maximumHistoricalPenalty
                        );

                double globalImpact =
                        normalize(
                                historical.currentAffectedSinks(),
                                maximumAffectedSinks
                        );

                double disruption =

                        0.7 * normalize(
                                connected,
                                maximumConnectedSinks
                        )

                        + 0.3 * normalize(
                                route.getWireLength(),
                                maximumWireLength
                        );

                blockerScore = Math.max(
                        0.0,

                        options.blockerImpactWeight()
                                * globalImpact

                        + options.historyWeight()
                                * historicalImpact

                        + options.recurrenceWeight()
                                * recurrence

                        - options.disruptionWeight()
                                * disruption
                );
            }

            NetPriority priority =
                    new NetPriority(
                            bit,
                            net.getName(),
                            net.isRoutable(),
                            route.isFullyRouted(),
                            net.getFanOut(),
                            connected,
                            failed,
                            net.calculateHPWL(),
                            route.getWireLength(),
                            route.getViaCount(),
                            impact.occupancyConflicts,
                            impact.blockers.size(),
                            impact.blockedNodeHits,
                            impact.getAverageHotspotPressure(),
                            historicalPenalty,
                            historicalObservations,

                            recoveryRequired
                                    ? balancedScore
                                    : 0.0,

                            blockerScore,
                            priorityScore
                    );

            priorities.add(priority);

            priorityIndex.put(
                    bit,
                    priority
            );
        }

        // =====================================
        // SORT RECOVERY PRIORITIES
        // =====================================

        priorities.sort(
                Comparator.comparingInt(
                        (NetPriority net) ->

                                net.requiresRecovery()
                                        ? 0
                                        : 1
                )

                .thenComparing(
                        Comparator.comparingDouble(
                                NetPriority::priorityScore
                        ).reversed()
                )

                .thenComparing(
                        Comparator.comparingInt(
                                NetPriority::failedSinks
                        ).reversed()
                )

                .thenComparingLong(
                        NetPriority::hpwl
                )

                .thenComparing(
                        NetPriority::netName
                )

                .thenComparing(
                        NetPriority::getElectricalName
                )
        );

        // =====================================
        // GLOBAL BLOCKING NET RANKING
        // =====================================

        List<NetPriority> blockingNetRanking =
                priorities.stream()

                        .filter(
                                NetPriority
                                        ::isHistoricalBlocker
                        )

                        .sorted(
                                Comparator.comparingDouble(
                                        NetPriority
                                                ::blockerScore
                                ).reversed()

                                .thenComparing(
                                        Comparator.comparingDouble(
                                                NetPriority
                                                        ::historicalPenalty
                                        ).reversed()
                                )

                                .thenComparing(
                                        NetPriority::netName
                                )

                                .thenComparing(
                                        NetPriority
                                                ::getElectricalName
                                )
                        )

                        .toList();

        // =====================================
        // TARGET-SPECIFIC BLOCKER SELECTION
        // =====================================

        List<RecoveryPlan> plans =
                new ArrayList<>();

        for (NetPriority target : priorities) {

            if (!target.requiresRecovery()) {

                continue;
            }

            TargetImpact impact =
                    impacts.getOrDefault(
                            target.bit(),
                            new TargetImpact()
                    );

            List<BlockerCandidate> candidates =
                    new ArrayList<>();

            for (var entry
                    : impact.blockers.entrySet()) {

                BitRef blockerBit =
                        entry.getKey();

                BlockerImpact blockerImpact =
                        entry.getValue();

                NetPriority blocker =
                        priorityIndex.get(blockerBit);

                NetHistory historical =
                        historicalNets.get(blockerBit);

                if (blocker == null) {

                    throw new IllegalArgumentException(
                            "Unknown blocking net"
                    );
                }

                // A candidate must own existing wire.

                if (routing.getGrid()
                        .getOccupiedPointsForNet(
                                blockerBit
                        ).isEmpty()) {

                    continue;
                }

                double coverage =
                        normalize(
                                blockerImpact.affectedSinks,
                                target.failedSinks()
                        );

                double hitImpact =
                        normalize(
                                blockerImpact.blockedNodeHits,
                                impact.blockedNodeHits
                        );

                double historicalImpact =
                        normalize(
                                blocker.historicalPenalty(),
                                maximumHistoricalPenalty
                        );

                double disruption =

                        0.7 * normalize(
                                blocker.connectedSinks(),
                                maximumConnectedSinks
                        )

                        + 0.3 * normalize(
                                blocker.wireLength(),
                                maximumWireLength
                        );

                double selectionScore =

                        50.0 * coverage

                        + 20.0 * hitImpact

                        + options.historyWeight()
                                * historicalImpact

                        + blocker.blockerScore()

                        - options.disruptionWeight()
                                * disruption;

                candidates.add(
                        new BlockerCandidate(
                                target.bit(),
                                target.netName(),
                                blockerBit,
                                blocker.netName(),
                                blockerImpact.affectedSinks,
                                blockerImpact.blockedNodeHits,

                                historical == null

                                        ? 0

                                        : historical
                                                .currentAffectedSinks(),

                                blocker.connectedSinks(),
                                blocker.wireLength(),
                                blocker.viaCount(),
                                blocker.historicalPenalty(),
                                selectionScore
                        )
                );
            }

            candidates.sort(
                    Comparator.comparingDouble(
                            BlockerCandidate::selectionScore
                    ).reversed()

                    .thenComparing(
                            Comparator.comparingInt(
                                    BlockerCandidate
                                            ::affectedTargetSinks
                            ).reversed()
                    )

                    .thenComparingInt(
                            BlockerCandidate
                                    ::connectedSinksAtRisk
                    )

                    .thenComparing(
                            BlockerCandidate::blockerName
                    )

                    .thenComparing(
                            candidate ->
                                    electricalName(
                                            candidate.blockerBit()
                                    )
                    )
            );

            List<BlockerCandidate> selected =
                    candidates.stream()

                            .limit(
                                    options
                                            .maximumBlockersPerTarget()
                            )

                            .toList();

            plans.add(
                    new RecoveryPlan(
                            target,
                            selected
                    )
            );
        }

        double elapsed =
                (System.nanoTime() - start)
                        / 1_000_000.0;

        PriorityResult result =
                new PriorityResult(
                        routing.getModuleName(),
                        routing.getNetlist()
                                .getConfig()
                                .getLayerCount(),
                        strategy,
                        options,
                        priorities,
                        plans,
                        blockingNetRanking,
                        elapsed
                );

        if (!result.isValid()) {

            throw new IllegalStateException(
                    String.join(
                            "; ",
                            result.validateResult()
                    )
            );
        }

        return result;
    }

    // =========================================
    // DEFAULT ADAPTIVE STRATEGY
    // =========================================

    public PriorityResult optimize(
            DesignRoutingResult routing,
            ConflictReport report,
            CongestionHistory history) {

        return optimize(
                routing,
                report,
                history,
                PriorityStrategy.BALANCED_ADAPTIVE
        );
    }

    // =========================================
    // COMPARE ALL STRATEGIES
    // =========================================

    public List<PriorityResult> compareStrategies(
            DesignRoutingResult routing,
            ConflictReport report,
            CongestionHistory history) {

        List<PriorityResult> results =
                new ArrayList<>();

        for (PriorityStrategy strategy
                : PriorityStrategy.values()) {

            results.add(
                    optimize(
                            routing,
                            report,
                            history,
                            strategy
                    )
            );
        }

        return List.copyOf(results);
    }

    // =========================================
    // STRATEGY COMPARISON CSV
    // =========================================

    public static String createStrategyComparisonCSV(
            List<PriorityResult> results) {

        StringBuilder output =
                new StringBuilder();

        output.append(
                "Module,Layers,Strategy,Total_Nets,"
                + "Recovery_Targets,Failed_Sinks,"
                + "Historical_Blocking_Nets,"
                + "Selected_Blocker_References,"
                + "Unique_Selected_Blockers,"
                + "First_Recovery_Target,"
                + "Top_5_Failed_Sinks,"
                + "Top_5_Connected_Sinks_At_Risk,"
                + "Analysis_ms,Valid\n"
        );

        for (PriorityResult result : results) {

            String firstTarget =
                    result.getRecoveryPlans().isEmpty()

                    ? "NONE"

                    : result.getRecoveryPlans()
                            .get(0)
                            .target()
                            .netName();

            int topFiveFailed =
                    result.getTopRecoveryTargets(5)
                            .stream()

                            .mapToInt(
                                    NetPriority::failedSinks
                            )

                            .sum();

            // Deduplicate blockers across the first
            // five plans before calculating risk.

            Map<BitRef, Integer> risk =
                    new HashMap<>();

            for (RecoveryPlan plan
                    : result.getRecoveryPlans()
                            .stream()
                            .limit(5)
                            .toList()) {

                for (BlockerCandidate blocker
                        : plan.blockers()) {

                    risk.put(
                            blocker.blockerBit(),
                            blocker.connectedSinksAtRisk()
                    );
                }
            }

            int topFiveRisk =
                    risk.values().stream()

                            .mapToInt(Integer::intValue)

                            .sum();

            output.append(row(
                    result.getModuleName(),
                    result.getLayerCount(),
                    result.getStrategy(),
                    result.getTotalNetCount(),
                    result.getRecoveryTargetCount(),
                    result.getFailedSinkCount(),
                    result.getBlockingNetCount(),
                    result.getTotalSelectedBlockers(),
                    result.getUniqueSelectedBlockers().size(),
                    firstTarget,
                    topFiveFailed,
                    topFiveRisk,
                    decimal(
                            result.getElapsedMilliseconds()
                    ),
                    result.isValid()
            ));
        }

        return output.toString();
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
                "Invalid input accepted"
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
    // SYNTHETIC TESTS
    // =========================================

    private static void runSyntheticTests() {

        // TEST 01

        runTest("Default priority configuration", () -> {

            PriorityOptions options =
                    PriorityOptions.createDefault();

            require(
                    options.maximumBlockersPerTarget() == 3

                    && options.failedSinkWeight() == 35,

                    "Incorrect default options"
            );
        });

        // TEST 02

        runTest("Negative weights rejected", () -> {

            expectIllegalArgument(() ->
                    new PriorityOptions(
                            -1, 20, 10, 10, 15,
                            10, 5, 20, 15, 3
                    )
            );
        });

        // TEST 03

        runTest("Non-finite weights rejected", () -> {

            expectIllegalArgument(() ->
                    new PriorityOptions(
                            Double.NaN,
                            20, 10, 10, 15,
                            10, 5, 20, 15, 3
                    )
            );
        });

        // TEST 04

        runTest("Invalid blocker limit rejected", () -> {

            expectIllegalArgument(() ->
                    PriorityOptions.createDefault()
                            .withMaximumBlockers(0)
            );
        });

        // TEST 05

        runTest("Configurable blocker limit", () -> {

            require(
                    PriorityOptions.createDefault()

                            .withMaximumBlockers(5)

                            .maximumBlockersPerTarget() == 5,

                    "Blocker limit not updated"
            );
        });

        // TEST 06

        runTest("Normalization midpoint", () -> {

            require(
                    approximately(
                            normalize(5, 10),
                            0.5
                    ),
                    "Incorrect normalization"
            );
        });

        // TEST 07

        runTest("Normalization bounds", () -> {

            require(
                    normalize(20, 10) == 1

                    && normalize(-5, 10) == 0

                    && normalize(5, 0) == 0,

                    "Normalization bounds failed"
            );
        });

        // TEST 08

        runTest("Failed-net strategy score", () -> {

            double score =
                    calculateStrategyScore(
                            PriorityStrategy.FAILED_NET_FIRST,
                            1, 1, 0, 0, 0, 0, 0
                    );

            require(
                    approximately(score, 100),
                    "Incorrect failed-net score"
            );
        });

        // TEST 09

        runTest("Fanout strategy score", () -> {

            double score =
                    calculateStrategyScore(
                            PriorityStrategy.FANOUT_FIRST,
                            0, 0, 1, 0, 0, 0, 0
                    );

            require(
                    approximately(score, 80),
                    "Incorrect fanout score"
            );
        });

        // TEST 10

        runTest("Short-net strategy score", () -> {

            double score =
                    calculateStrategyScore(
                            PriorityStrategy.SHORT_NET_FIRST,
                            0, 1, 0, 1, 0, 0, 0
                    );

            require(
                    approximately(score, 100),
                    "Incorrect short-net score"
            );
        });

        // TEST 11

        runTest("Congestion-aware strategy score", () -> {

            double score =
                    calculateStrategyScore(
                            PriorityStrategy.CONGESTION_AWARE,
                            1, 1, 1, 1, 1, 1, 0
                    );

            require(
                    approximately(score, 100),
                    "Incorrect congestion score"
            );
        });

        // TEST 12

        runTest("Balanced strategy score", () -> {

            double score =
                    calculateStrategyScore(
                            PriorityStrategy.BALANCED_ADAPTIVE,
                            0, 0, 0, 0, 0, 0, 75
                    );

            require(
                    approximately(score, 75),
                    "Incorrect balanced score"
            );
        });

        // TEST 13

        runTest("Self-blocking candidate rejected", () -> {

            BitRef bit = BitRef.signal(9201);

            expectIllegalArgument(() ->
                    new BlockerCandidate(
                            bit,
                            "target",
                            bit,
                            "blocker",
                            1,
                            1,
                            1,
                            1,
                            10,
                            0,
                            5,
                            20
                    )
            );
        });

        // TEST 14

        runTest("CSV escaping verified", () -> {

            require(
                    row("a,b", "x\"y", 3)
                            .equals(
                                    "\"a,b\",\"x\"\"y\",3\n"
                            ),

                    "CSV escaping failed"
            );
        });

        // TEST 15

        runTest("Five priority strategies available", () -> {

            require(
                    PriorityStrategy.values().length == 5,
                    "Incorrect strategy count"
            );
        });
    }

    // =========================================
    // HARDWARE ROUTING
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

        RouterOptions routerOptions =
                new RouterOptions(
                        250000,
                        4,
                        1,
                        8,
                        3,
                        2,
                        5
                );

        return new MultiLayerRouter(routerOptions)
                .route(netlist);
    }

    // =========================================
    // HISTORY CREATION
    // =========================================

    private static CongestionHistory createHistory(
            DesignRoutingResult routing,
            ConflictReport report,
            String label) {

        CongestionHistory history =
                new CongestionHistory(
                        routing.getModuleName(),

                        routing.getNetlist()
                                .getConfig()
                );

        history.recordRouting(
                label,
                routing,
                report
        );

        return history;
    }

    // =========================================
    // RANKING AUDIT
    // =========================================

    private static boolean auditRanking(
            PriorityResult result) {

        double previous =
                Double.POSITIVE_INFINITY;

        for (RecoveryPlan plan
                : result.getRecoveryPlans()) {

            double score =
                    plan.target().priorityScore();

            if (score > previous) {

                return false;
            }

            previous = score;
        }

        previous = Double.POSITIVE_INFINITY;

        for (NetPriority net
                : result.getBlockingNetRanking()) {

            if (net.blockerScore() > previous) {

                return false;
            }

            previous = net.blockerScore();
        }

        for (RecoveryPlan plan
                : result.getRecoveryPlans()) {

            previous = Double.POSITIVE_INFINITY;

            for (BlockerCandidate candidate
                    : plan.blockers()) {

                if (candidate.selectionScore()
                        > previous) {

                    return false;
                }

                previous =
                        candidate.selectionScore();
            }
        }

        return true;
    }

    // =========================================
    // BLOCKER EVIDENCE AUDIT
    // =========================================

    private static boolean auditCandidates(
            PriorityResult result,
            ConflictReport report,
            DesignRoutingResult routing) {

        Map<BitRef, Map<BitRef, BlockerImpact>> evidence =
                new HashMap<>();

        for (SinkConflict conflict
                : report.getConflicts()) {

            if (conflict.type()
                    != ConflictType.OCCUPANCY_CONFLICT) {

                continue;
            }

            Map<BitRef, BlockerImpact> blockers =
                    evidence.computeIfAbsent(
                            conflict.netBit(),

                            key -> new HashMap<>()
                    );

            for (var entry
                    : conflict.getBlockingNets()
                            .entrySet()) {

                blockers.computeIfAbsent(
                        entry.getKey(),

                        key -> new BlockerImpact()

                ).observe(entry.getValue());
            }
        }

        for (RecoveryPlan plan
                : result.getRecoveryPlans()) {

            for (BlockerCandidate candidate
                    : plan.blockers()) {

                BlockerImpact impact =
                        evidence.getOrDefault(
                                candidate.targetBit(),
                                Map.of()
                        ).get(
                                candidate.blockerBit()
                        );

                if (impact == null

                        || impact.affectedSinks
                                != candidate
                                        .affectedTargetSinks()

                        || impact.blockedNodeHits
                                != candidate
                                        .blockedNodeHits()

                        || routing.getGrid()
                                .getOccupiedPointsForNet(
                                        candidate.blockerBit()
                                ).isEmpty()) {

                    return false;
                }
            }
        }

        return true;
    }

    // =========================================
    // COMPLETE ROUTING STATE SNAPSHOT
    // =========================================

    private record RoutingSnapshot(
            Map<GridPoint, BitRef> owners,
            Map<BitRef, List<List<GridPoint>>> paths,
            Set<GridPoint> vias,
            Set<GridPoint> obstacles,
            int connectedSinks,
            int failedSinks
    ) {
    }

    private static RoutingSnapshot snapshot(
            DesignRoutingResult routing) {

        Map<BitRef, List<List<GridPoint>>> paths =
                new HashMap<>();

        for (BitRef bit
                : routing.getGrid().getRoutedBits()) {

            List<List<GridPoint>> copied =
                    routing.getGrid()
                            .getPathsForNet(bit)
                            .stream()

                            .map(path ->
                                    List.copyOf(path))

                            .toList();

            paths.put(bit, copied);
        }

        return new RoutingSnapshot(
                Map.copyOf(
                        routing.getGrid()
                                .getWireOwners()
                ),

                Map.copyOf(paths),

                Set.copyOf(
                        routing.getGrid()
                                .getViaLocations()
                ),

                Set.copyOf(
                        routing.getGrid()
                                .getObstacles()
                ),

                routing.getConnectedSinkCount(),

                routing.getFailedSinkCount()
        );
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
                "SILICONROUTE V14 - NET PRIORITY OPTIMIZER"
        );

        System.out.println(
                "DAY 15 - STEP 3"
        );

        System.out.println(
                "=========================================="
        );

        System.out.println(
                "\nPHASE 1: SYNTHETIC PRIORITY TESTS"
        );

        runSyntheticTests();

        // =====================================
        // PHASE 2: BASELINE ALU
        // =====================================

        System.out.println(
                "\nPHASE 2: ALU TWO-LAYER PRIORITY ANALYSIS"
        );

        YosysDesign alu = loadALU();

        DesignRoutingResult baseline =
                new MultiLayerRouter()
                        .route(alu);

        RoutingSnapshot baselineSnapshot =
                snapshot(baseline);

        ConflictReport baselineReport =
                RoutingConflictAnalyzer.analyze(
                        baseline
                );

        CongestionHistory baselineHistory =
                createHistory(
                        baseline,
                        baselineReport,
                        "MEASURED_BASELINE"
                );

        NetPriorityOptimizer optimizer =
                new NetPriorityOptimizer();

        PriorityResult baselineResult =
                optimizer.optimize(
                        baseline,
                        baselineReport,
                        baselineHistory
                );

        baselineResult.displaySummary();

        // =====================================
        // PHASE 3: FOUR-LAYER ALU
        // =====================================

        System.out.println(
                "\nPHASE 3: ALU FOUR-LAYER PRIORITY ANALYSIS"
        );

        DesignRoutingResult fourLayers =
                routeFourLayers(
                        alu,
                        baseline
                );

        RoutingSnapshot fourLayerSnapshot =
                snapshot(fourLayers);

        ConflictReport fourLayerReport =
                RoutingConflictAnalyzer.analyze(
                        fourLayers
                );

        CongestionHistory fourLayerHistory =
                createHistory(
                        fourLayers,
                        fourLayerReport,
                        "MEASURED_FOUR_LAYERS"
                );

        PriorityResult fourLayerResult =
                optimizer.optimize(
                        fourLayers,
                        fourLayerReport,
                        fourLayerHistory
                );

        fourLayerResult.displaySummary();

        // =====================================
        // PHASE 4: STRATEGY COMPARISON
        // =====================================

        System.out.println(
                "\nPHASE 4: PRIORITY STRATEGY COMPARISON"
        );

        List<PriorityResult> baselineStrategies =
                optimizer.compareStrategies(
                        baseline,
                        baselineReport,
                        baselineHistory
                );

        List<PriorityResult> fourLayerStrategies =
                optimizer.compareStrategies(
                        fourLayers,
                        fourLayerReport,
                        fourLayerHistory
                );

        List<PriorityResult> allStrategies =
                new ArrayList<>();

        allStrategies.addAll(
                baselineStrategies
        );

        allStrategies.addAll(
                fourLayerStrategies
        );

        System.out.printf(
                "%-23s %-24s %10s %12s%n",

                "Strategy",
                "First target",
                "Failed",
                "Score"
        );

        for (PriorityResult result
                : fourLayerStrategies) {

            if (result.getRecoveryPlans().isEmpty()) {

                continue;
            }

            NetPriority target =
                    result.getRecoveryPlans()
                            .get(0)
                            .target();

            System.out.printf(
                    Locale.US,

                    "%-23s %-24s %10d %12.4f%n",

                    result.getStrategy(),
                    target.netName(),
                    target.failedSinks(),
                    target.priorityScore()
            );
        }

        // =====================================
        // PHASE 5: HARDWARE INTEGRATION TESTS
        // =====================================

        System.out.println(
                "\nPHASE 5: HARDWARE INTEGRATION TESTS"
        );

        // TEST 16

        runTest("ALU hardware counts preserved", () -> {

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

                    "ALU hardware mismatch"
            );
        });

        // TEST 17

        runTest("Baseline routing results reproduced", () -> {

            require(
                    baselineResult.getFullyRoutedNetCount()
                            == 25

                    && baselineResult.getConnectedSinkCount()
                            == 80

                    && baselineResult.getFailedSinkCount()
                            == 165,

                    "Baseline differs from V13"
            );
        });

        // TEST 18

        runTest("Four-layer routing results reproduced", () -> {

            require(
                    fourLayerResult.getFullyRoutedNetCount()
                            == 36

                    && fourLayerResult.getConnectedSinkCount()
                            == 98

                    && fourLayerResult.getFailedSinkCount()
                            == 147,

                    "Four-layer results differ from V13"
            );
        });

        // TEST 19

        runTest("All baseline nets ranked", () -> {

            require(
                    baselineResult.getTotalNetCount()
                            == 130,

                    "Missing baseline net priorities"
            );
        });

        // TEST 20

        runTest("All four-layer nets ranked", () -> {

            require(
                    fourLayerResult.getTotalNetCount()
                            == 130,

                    "Missing four-layer net priorities"
            );
        });

        // TEST 21

        runTest("Baseline recovery targets verified", () -> {

            require(
                    baselineResult.getRecoveryTargetCount()
                            == 105,

                    "Incorrect baseline recovery count"
            );
        });

        // TEST 22

        runTest("Four-layer recovery targets verified", () -> {

            require(
                    fourLayerResult.getRecoveryTargetCount()
                            == 94,

                    "Incorrect four-layer recovery count"
            );
        });

        // TEST 23

        runTest("Baseline blocking nets verified", () -> {

            require(
                    baselineResult.getBlockingNetCount()
                            == 33,

                    "Incorrect baseline blocker count"
            );
        });

        // TEST 24

        runTest("Four-layer blocking nets verified", () -> {

            require(
                    fourLayerResult.getBlockingNetCount()
                            == 39,

                    "Incorrect four-layer blocker count"
            );
        });

        // TEST 25

        runTest("Baseline historical hits reproduced", () -> {

            require(
                    baselineHistory.getTotalConflictHits()
                            == 883,

                    "Incorrect baseline historical hits"
            );
        });

        // TEST 26

        runTest("Four-layer historical hits reproduced", () -> {

            require(
                    fourLayerHistory.getTotalConflictHits()
                            == 328,

                    "Incorrect four-layer historical hits"
            );
        });

        // TEST 27

        runTest("Baseline priority result valid", () -> {

            require(
                    baselineResult.isValid(),
                    "Invalid baseline priorities"
            );
        });

        // TEST 28

        runTest("Four-layer priority result valid", () -> {

            require(
                    fourLayerResult.isValid(),
                    "Invalid four-layer priorities"
            );
        });

        // TEST 29

        runTest("Baseline ranking order verified", () -> {

            require(
                    auditRanking(baselineResult),
                    "Incorrect baseline ranking"
            );
        });

        // TEST 30

        runTest("Four-layer ranking order verified", () -> {

            require(
                    auditRanking(fourLayerResult),
                    "Incorrect four-layer ranking"
            );
        });

        // TEST 31

        runTest("Baseline blocker evidence verified", () -> {

            require(
                    auditCandidates(
                            baselineResult,
                            baselineReport,
                            baseline
                    ),

                    "Invalid baseline blocker evidence"
            );
        });

        // TEST 32

        runTest("Four-layer blocker evidence verified", () -> {

            require(
                    auditCandidates(
                            fourLayerResult,
                            fourLayerReport,
                            fourLayers
                    ),

                    "Invalid four-layer blocker evidence"
            );
        });

        // TEST 33

        runTest("Recovery targets exclude complete nets", () -> {

            for (PriorityResult result
                    : allStrategies) {

                for (RecoveryPlan plan
                        : result.getRecoveryPlans()) {

                    require(
                            !plan.target().fullyRouted()

                            && plan.target().failedSinks() > 0,

                            "Complete net selected for recovery"
                    );
                }
            }
        });

        // TEST 34

        runTest("Default blocker limit respected", () -> {

            for (PriorityResult result
                    : allStrategies) {

                for (RecoveryPlan plan
                        : result.getRecoveryPlans()) {

                    require(
                            plan.getBlockerCount() <= 3,

                            "Blocker limit exceeded"
                    );
                }
            }
        });

        // TEST 35

        runTest("Custom blocker limit respected", () -> {

            NetPriorityOptimizer limited =
                    new NetPriorityOptimizer(

                            PriorityOptions.createDefault()
                                    .withMaximumBlockers(1)
                    );

            PriorityResult result =
                    limited.optimize(
                            fourLayers,
                            fourLayerReport,
                            fourLayerHistory
                    );

            for (RecoveryPlan plan
                    : result.getRecoveryPlans()) {

                require(
                        plan.getBlockerCount() <= 1,

                        "Custom limit exceeded"
                );
            }
        });

        // TEST 36

        runTest("All ten strategy results valid", () -> {

            require(
                    allStrategies.size() == 10,

                    "Missing strategy results"
            );

            for (PriorityResult result
                    : allStrategies) {

                require(
                        result.isValid()

                        && auditRanking(result),

                        "Invalid strategy result"
                );
            }
        });

        // TEST 37

        runTest("Strategies preserve recovery target sets", () -> {

            Set<BitRef> expected =
                    new HashSet<>();

            for (RecoveryPlan plan
                    : fourLayerResult.getRecoveryPlans()) {

                expected.add(
                        plan.target().bit()
                );
            }

            for (PriorityResult result
                    : fourLayerStrategies) {

                Set<BitRef> actual =
                        new HashSet<>();

                for (RecoveryPlan plan
                        : result.getRecoveryPlans()) {

                    actual.add(
                            plan.target().bit()
                    );
                }

                require(
                        actual.equals(expected),

                        "Strategy lost recovery targets"
                );
            }
        });

        // TEST 38

        runTest("Strategies produce different schedules", () -> {

            Set<List<BitRef>> schedules =
                    new HashSet<>();

            for (PriorityResult result
                    : fourLayerStrategies) {

                schedules.add(
                        result.getRecoveryPlans()
                                .stream()

                                .map(plan ->
                                        plan.target().bit())

                                .toList()
                );
            }

            require(
                    schedules.size() > 1,

                    "All strategies produced identical schedules"
            );
        });

        // TEST 39

        runTest("Historical penalty a[2] reproduced", () -> {

            NetPriority priority =
                    fourLayerResult.findNet(
                            BitRef.signal(4)
                    ).orElseThrow();

            require(
                    priority.netName().equals("a[2]")

                    && approximately(
                            priority.historicalPenalty(),
                            106.875
                    ),

                    "Historical penalty mismatch"
            );
        });

        // TEST 40

        runTest("Historical penalty a[1] reproduced", () -> {

            NetPriority priority =
                    fourLayerResult.findNet(
                            BitRef.signal(3)
                    ).orElseThrow();

            require(
                    priority.netName().equals("a[1]")

                    && approximately(
                            priority.historicalPenalty(),
                            91.5
                    ),

                    "Historical penalty mismatch"
            );
        });

        // TEST 41

        runTest("Historical penalty a[3] reproduced", () -> {

            NetPriority priority =
                    fourLayerResult.findNet(
                            BitRef.signal(5)
                    ).orElseThrow();

            require(
                    priority.netName().equals("a[3]")

                    && approximately(
                            priority.historicalPenalty(),
                            67.875
                    ),

                    "Historical penalty mismatch"
            );
        });

        // TEST 42

        runTest("Adaptive history replay affects scoring", () -> {

            CongestionHistory replay =
                    createHistory(
                            fourLayers,
                            fourLayerReport,
                            "MEASURED_FOUR_LAYERS"
                    );

            replay.recordRouting(
                    "REPLAY_02_SAME_SNAPSHOT",
                    fourLayers,
                    fourLayerReport
            );

            replay.recordRouting(
                    "REPLAY_03_SAME_SNAPSHOT",
                    fourLayers,
                    fourLayerReport
            );

            PriorityResult replayResult =
                    optimizer.optimize(
                            fourLayers,
                            fourLayerReport,
                            replay
                    );

            NetPriority original =
                    fourLayerResult.findNet(
                            BitRef.signal(4)
                    ).orElseThrow();

            NetPriority repeated =
                    replayResult.findNet(
                            BitRef.signal(4)
                    ).orElseThrow();

            require(
                    repeated.historicalObservations() == 3

                    && repeated.historicalPenalty()
                            > original.historicalPenalty()

                    && replayResult.isValid(),

                    "Historical adaptation failed"
            );
        });

        // TEST 43

        runTest("Cross-configuration history rejected", () -> {

            expectIllegalArgument(() ->
                    optimizer.optimize(
                            baseline,
                            baselineReport,
                            fourLayerHistory
                    )
            );
        });

        // TEST 44

        runTest("Empty congestion history rejected", () -> {

            CongestionHistory empty =
                    new CongestionHistory(
                            fourLayers.getModuleName(),

                            fourLayers.getNetlist()
                                    .getConfig()
                    );

            expectIllegalArgument(() ->
                    optimizer.optimize(
                            fourLayers,
                            fourLayerReport,
                            empty
                    )
            );
        });

        // TEST 45

        runTest("Deterministic priority ranking", () -> {

            PriorityResult repeated =
                    optimizer.optimize(
                            fourLayers,
                            fourLayerReport,
                            fourLayerHistory
                    );

            require(
                    repeated.getPriorities().equals(
                            fourLayerResult.getPriorities()
                    )

                    && repeated.getRecoveryPlans().equals(
                            fourLayerResult.getRecoveryPlans()
                    ),

                    "Priority ranking is not deterministic"
            );
        });

        // TEST 46

        runTest("Baseline routing remains unchanged", () -> {

            require(
                    baselineSnapshot.equals(
                            snapshot(baseline)
                    ),

                    "Baseline routing was modified"
            );
        });

        // TEST 47

        runTest("Four-layer routing remains unchanged", () -> {

            require(
                    fourLayerSnapshot.equals(
                            snapshot(fourLayers)
                    ),

                    "Four-layer routing was modified"
            );
        });

        // TEST 48

        runTest("Both routing grids remain valid", () -> {

            require(
                    baseline.getGrid().isValid()

                    && fourLayers.getGrid().isValid(),

                    "Routing grid integrity failure"
            );
        });

        // TEST 49

        runTest("Original congestion histories preserved", () -> {

            require(
                    baselineHistory.getIterationCount() == 1

                    && fourLayerHistory.getIterationCount() == 1

                    && baselineHistory.isValid()

                    && fourLayerHistory.isValid(),

                    "Original congestion history modified"
            );
        });

        // TEST 50

        runTest("CSV report generation verified", () -> {

            require(
                    fourLayerResult.createPriorityCSV()
                            .contains("Priority_Score")

                    && fourLayerResult.createRecoveryCSV()
                            .contains("Recovery_Rank")

                    && fourLayerResult.createBlockerCSV()
                            .contains("Selection_Score")

                    && fourLayerResult.createGlobalBlockerCSV()
                            .contains("Historical_Penalty"),

                    "CSV generation failed"
            );
        });

        // =====================================
        // PHASE 6: REPORT EXPORT
        // =====================================

        System.out.println(
                "\nPHASE 6: PRIORITY REPORT EXPORT"
        );

        List<Path> exported =
                new ArrayList<>();

        exported.addAll(
                baselineResult.exportReports(
                        "alu_baseline"
                )
        );

        exported.addAll(
                fourLayerResult.exportReports(
                        "alu_four_layers"
                )
        );

        exported.add(
                writeReport(
                        "combined_strategy_comparison.csv",

                        createStrategyComparisonCSV(
                                allStrategies
                        )
                )
        );

        for (PriorityResult result
                : fourLayerStrategies) {

            String prefix =
                    "alu_four_layers_"

                    + result.getStrategy()
                            .name()
                            .toLowerCase(Locale.ROOT);

            exported.add(
                    writeReport(
                            prefix + "_ranking.csv",

                            result.createPriorityCSV()
                    )
            );
        }

        // TEST 51

        runTest("Sixteen priority reports exported", () -> {

            require(
                    exported.size() == 16,

                    "Incorrect export count"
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
                    "conflict_reports",
                    "congestion_history_reports"
            )) {

                require(
                        Files.isDirectory(
                                EDA_DIRECTORY.resolve(folder)
                        ),

                        "Missing folder: " + folder
                );
            }
        });

        // =====================================
        // FINAL ALU COMPARISON
        // =====================================

        System.out.println(
                "\n============================================================"
        );

        System.out.println(
                "ALU NET PRIORITY COMPARISON"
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

        printComparison(
                "Total ranked nets",
                baselineResult.getTotalNetCount(),
                fourLayerResult.getTotalNetCount()
        );

        printComparison(
                "Recovery targets",
                baselineResult.getRecoveryTargetCount(),
                fourLayerResult.getRecoveryTargetCount()
        );

        printComparison(
                "Failed sinks",
                baselineResult.getFailedSinkCount(),
                fourLayerResult.getFailedSinkCount()
        );

        printComparison(
                "Historical blocking nets",
                baselineResult.getBlockingNetCount(),
                fourLayerResult.getBlockingNetCount()
        );

        printComparison(
                "Selected blocker references",
                baselineResult.getTotalSelectedBlockers(),
                fourLayerResult.getTotalSelectedBlockers()
        );

        printComparison(
                "Unique selected blockers",

                baselineResult
                        .getUniqueSelectedBlockers()
                        .size(),

                fourLayerResult
                        .getUniqueSelectedBlockers()
                        .size()
        );

        // =====================================
        // TOP RECOVERY TARGETS
        // =====================================

        System.out.println(
                "\nFOUR-LAYER TOP 10 RECOVERY TARGETS"
        );

        System.out.printf(
                "%-5s %-25s %8s %10s %12s%n",

                "Rank",
                "Net",
                "Failed",
                "Blockers",
                "Score"
        );

        int rank = 1;

        for (NetPriority net
                : fourLayerResult
                        .getTopRecoveryTargets(10)) {

            System.out.printf(
                    Locale.US,

                    "%-5d %-25s %8d %10d %12.4f%n",

                    rank++,
                    net.netName(),
                    net.failedSinks(),
                    net.uniqueBlockingNets(),
                    net.priorityScore()
            );
        }

        // =====================================
        // TOP BLOCKING NETS
        // =====================================

        System.out.println(
                "\nFOUR-LAYER TOP 10 BLOCKING NETS"
        );

        System.out.printf(
                "%-5s %-25s %12s %12s%n",

                "Rank",
                "Net",
                "History",
                "Score"
        );

        rank = 1;

        for (NetPriority net
                : fourLayerResult
                        .getTopBlockingNets(10)) {

            System.out.printf(
                    Locale.US,

                    "%-5d %-25s %12.4f %12.4f%n",

                    rank++,
                    net.netName(),
                    net.historicalPenalty(),
                    net.blockerScore()
            );
        }

        // =====================================
        // FIRST RECOVERY PLAN
        // =====================================

        System.out.println(
                "\nFIRST ADAPTIVE RECOVERY PLAN"
        );

        if (!fourLayerResult
                .getRecoveryPlans().isEmpty()) {

            RecoveryPlan plan =
                    fourLayerResult
                            .getRecoveryPlans()
                            .get(0);

            System.out.println(
                    "Target: "
                    + plan.target().netName()
            );

            System.out.println(
                    "Failed sinks: "
                    + plan.target().failedSinks()
            );

            System.out.println(
                    "Selected blockers: "
                    + plan.getBlockerCount()
            );

            for (BlockerCandidate candidate
                    : plan.blockers()) {

                System.out.printf(
                        Locale.US,

                        "Candidate: %s"
                        + " | Risk: %d"
                        + " | Score: %.4f%n",

                        candidate.blockerName(),
                        candidate.connectedSinksAtRisk(),
                        candidate.selectionScore()
                );
            }

            System.out.println(
                    "Connected sinks at risk: "
                    + plan.getConnectedSinksAtRisk()
            );
        }

        // =====================================
        // FINAL TEST REPORT
        // =====================================

        System.out.println(
                "\n=========================================="
        );

        System.out.println(
                "FINAL NET PRIORITY OPTIMIZER TEST REPORT"
        );

        System.out.println(
                "=========================================="
        );

        System.out.println(
                "Total tests: "
                + (passedTests + failedTests)
        );

        System.out.println(
                "Passed tests: " + passedTests
        );

        System.out.println(
                "Failed tests: " + failedTests
        );

        System.out.printf(
                Locale.US,

                "Pass rate: %.2f%%%n",

                passedTests * 100.0

                / (passedTests + failedTests)
        );

        System.out.println(
                "\nPriority reports exported: "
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

        System.out.printf(
                Locale.US,

                "Total execution time: %.3f seconds%n",

                (System.nanoTime() - start)
                        / 1_000_000_000.0
        );

        if (failedTests == 0) {

            System.out.println(
                    "\nALL 52 NET PRIORITY TESTS PASSED!"
            );

            System.out.println(
                    "DYNAMIC NET PRIORITY SCORING: VERIFIED"
            );

            System.out.println(
                    "HISTORICAL CONGESTION RANKING: VERIFIED"
            );

            System.out.println(
                    "FAILED-NET RECOVERY SCHEDULING: VERIFIED"
            );

            System.out.println(
                    "BLOCKING NET SELECTION: VERIFIED"
            );

            System.out.println(
                    "FIVE PRIORITY STRATEGIES: VERIFIED"
            );

            System.out.println(
                    "16 PRIORITY REPORTS: EXPORTED"
            );

            System.out.println(
                    "PREVIOUS ROUTING STATE: PRESERVED"
            );

            System.out.println(
                    "RIP-UP PERFORMED: NO"
            );

            System.out.println(
                    "ROUTING MODIFICATION: NOT PERFORMED"
            );

            System.out.println(
                    "\nDAY 15 STEP 3 COMPLETE!"
            );

            System.out.println(
                    "NEXT: RipUpRerouteEngine.java"
            );

        } else {

            System.out.println(
                    "\nNET PRIORITY OPTIMIZER TEST FAILURES"
            );

            throw new AssertionError(
                    "Net priority verification failed"
            );
        }

        System.out.println(
                "=========================================="
        );
    }

    private static void printComparison(
            String label,
            int baseline,
            int fourLayers) {

        System.out.printf(
                "%-32s %12d %12d%n",

                label,
                baseline,
                fourLayers
        );
    }
}