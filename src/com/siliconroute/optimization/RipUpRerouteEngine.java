package com.siliconroute.optimization;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import com.siliconroute.eda.YosysCell.BitRef;
import com.siliconroute.eda.YosysDesign;
import com.siliconroute.eda.YosysNetlistImporter;

import com.siliconroute.realrouting.RoutingConfig;
import com.siliconroute.realrouting.RoutingGrid;
import com.siliconroute.realrouting.RoutingNet;
import com.siliconroute.realrouting.RoutingPin;
import com.siliconroute.realrouting.RoutingPin.GridPoint;
import com.siliconroute.realrouting.RoutingPin.PinKey;

import com.siliconroute.realrouting.PhysicalNetlistBuilder;
import com.siliconroute.realrouting.PhysicalNetlistBuilder.PhysicalNetlist;

import com.siliconroute.realrouting.MultiLayerRouter;
import com.siliconroute.realrouting.MultiLayerRouter.RouterOptions;
import com.siliconroute.realrouting.MultiLayerRouter.NetRouteResult;
import com.siliconroute.realrouting.MultiLayerRouter.DesignRoutingResult;
import com.siliconroute.realrouting.MultiLayerRouter.RoutingEdge;

import com.siliconroute.realrouting.RoutingValidator;

import com.siliconroute.optimization.RoutingConflictAnalyzer.ConflictReport;

import com.siliconroute.optimization.NetPriorityOptimizer.PriorityResult;
import com.siliconroute.optimization.NetPriorityOptimizer.RecoveryPlan;
import com.siliconroute.optimization.NetPriorityOptimizer.BlockerCandidate;

public final class RipUpRerouteEngine {

    public static final String VERSION = "V14";

    private static final Path EDA_DIRECTORY = Path.of(
            System.getProperty("user.home"),
            "Documents",
            "SiliconRoute_EDA"
    );

    private static final Path REPORT_DIRECTORY =
            EDA_DIRECTORY.resolve("ripup_reports");

    private static int passedTests;
    private static int failedTests;

    // =========================================
    // RECOVERY STRATEGIES
    // =========================================

    public enum RecoveryStrategy {

        TARGET_FIRST,

        BLOCKER_FIRST,

        ADAPTIVE
    }

    public enum TransactionStatus {

        ACCEPTED,

        REJECTED_NO_IMPROVEMENT,

        REJECTED_CONNECTION_LOSS,

        REJECTED_VALIDATION,

        REJECTED_EXCEPTION
    }

    // =========================================
    // ENGINE OPTIONS
    // =========================================

    public record RecoveryOptions(
            int maximumIterations,
            int maximumAttempts,
            int maximumTargetsPerIteration,
            int maximumBlockers,
            int maximumSearchNodes,
            boolean protectExistingConnections,
            boolean protectFullyRoutedNets,
            RecoveryStrategy strategy
    ) {

        public RecoveryOptions {

            Objects.requireNonNull(strategy);

            if (maximumIterations < 1
                    || maximumAttempts < 1
                    || maximumTargetsPerIteration < 1
                    || maximumBlockers < 0
                    || maximumBlockers > 10
                    || maximumSearchNodes < 1) {

                throw new IllegalArgumentException(
                        "Invalid recovery configuration"
                );
            }
        }

        public static RecoveryOptions createDefault() {

            return new RecoveryOptions(
                    3,
                    120,
                    20,
                    3,
                    250000,
                    true,
                    true,
                    RecoveryStrategy.ADAPTIVE
            );
        }

        public RecoveryOptions withStrategy(
                RecoveryStrategy newStrategy) {

            return new RecoveryOptions(
                    maximumIterations,
                    maximumAttempts,
                    maximumTargetsPerIteration,
                    maximumBlockers,
                    maximumSearchNodes,
                    protectExistingConnections,
                    protectFullyRoutedNets,
                    newStrategy
            );
        }

        public RecoveryOptions withAttemptLimit(
                int limit) {

            return new RecoveryOptions(
                    maximumIterations,
                    limit,
                    maximumTargetsPerIteration,
                    maximumBlockers,
                    maximumSearchNodes,
                    protectExistingConnections,
                    protectFullyRoutedNets,
                    strategy
            );
        }
    }

    // =========================================
    // ROUTING METRICS
    // =========================================

    public record RoutingMetrics(
            int totalNets,
            int routableNets,
            int fullyRoutedNets,
            int connectedSinks,
            int failedSinks,
            long wireLength,
            long viaCount
    ) {

        public int getOpenNetCount() {

            return routableNets - fullyRoutedNets;
        }

        public int getTotalSinks() {

            return connectedSinks + failedSinks;
        }

        public double getConnectivityPercentage() {

            return getTotalSinks() == 0

                    ? 100.0

                    : connectedSinks * 100.0
                            / getTotalSinks();
        }
    }

    // =========================================
    // INDEPENDENT VALIDATION REPORT
    // =========================================

    public record IntegrityReport(
            int shortCircuits,
            int illegalSteps,
            int obstacleViolations,
            int ownershipErrors,
            int connectivityErrors,
            int accountingErrors,
            int openNets,
            int disconnectedSinks,
            List<String> errors
    ) {

        public IntegrityReport {

            errors = List.copyOf(errors);
        }

        public boolean isIntegrityValid() {

            return errors.isEmpty()

                    && shortCircuits == 0

                    && illegalSteps == 0

                    && obstacleViolations == 0

                    && ownershipErrors == 0

                    && connectivityErrors == 0

                    && accountingErrors == 0;
        }

        public boolean isFullyConnected() {

            return isIntegrityValid()

                    && openNets == 0

                    && disconnectedSinks == 0;
        }

        public String getStatus() {

            if (!isIntegrityValid()) {

                return "INTEGRITY_FAILURE";
            }

            if (!isFullyConnected()) {

                return "INCOMPLETE";
            }

            return "COMPLETE";
        }
    }

    // =========================================
    // ROUTING STATE
    // =========================================

    public static final class RoutingState {

        private final PhysicalNetlist netlist;

        private final RoutingGrid grid;

        private final Map<BitRef, NetRouteResult> routes;

        private RoutingState(
                PhysicalNetlist netlist,
                RoutingGrid grid,
                Map<BitRef, NetRouteResult> routes) {

            this.netlist =
                    Objects.requireNonNull(netlist);

            this.grid =
                    Objects.requireNonNull(grid);

            this.routes =
                    new LinkedHashMap<>(routes);
        }

        public static RoutingState from(
                DesignRoutingResult original) {

            Objects.requireNonNull(original);

            Map<BitRef, NetRouteResult> routes =
                    new LinkedHashMap<>();

            for (NetRouteResult route
                    : original.getResults()) {

                if (routes.put(
                        route.net().getBit(),
                        route) != null) {

                    throw new IllegalArgumentException(
                            "Duplicate electrical net"
                    );
                }
            }

            return rebuild(
                    original.getNetlist(),
                    routes
            );
        }

        private static RoutingState rebuild(
                PhysicalNetlist netlist,
                Map<BitRef, NetRouteResult> routes) {

            RoutingGrid grid =
                    RoutingGrid.fromPhysicalNetlist(
                            netlist
                    );

            RoutingConfig config =
                    netlist.getConfig();

            for (NetRouteResult route
                    : routes.values()) {

                BitRef bit =
                        route.net().getBit();

                for (List<GridPoint> path
                        : route.paths()) {

                    for (int i = 1;
                            i < path.size();
                            i++) {

                        GridPoint first =
                                path.get(i - 1);

                        GridPoint second =
                                path.get(i);

                        if (!config.canMove(
                                first.x(),
                                first.y(),
                                first.layer(),
                                second.x(),
                                second.y(),
                                second.layer())) {

                            throw new IllegalStateException(
                                    "Illegal replay movement"
                            );
                        }
                    }

                    if (!grid.reservePath(bit, path)) {

                        throw new IllegalStateException(
                                "Unable to restore net: "
                                + route.net().getName()
                        );
                    }
                }
            }

            return new RoutingState(
                    netlist,
                    grid,
                    routes
            );
        }

        public RoutingState copy() {

            return rebuild(
                    netlist,
                    routes
            );
        }

        public PhysicalNetlist getNetlist() {

            return netlist;
        }

        public List<NetRouteResult> getResults() {

            return List.copyOf(
                    routes.values()
            );
        }

        public NetRouteResult getRoute(BitRef bit) {

            return routes.get(bit);
        }

        public Map<GridPoint, BitRef> getWireOwners() {

            return Map.copyOf(
                    grid.getWireOwners()
            );
        }

        public RoutingMetrics getMetrics() {

            int routable = 0;
            int complete = 0;
            int connected = 0;
            int failed = 0;

            long wireLength = 0;
            long vias = 0;

            for (NetRouteResult route
                    : routes.values()) {

                if (route.net().isRoutable()) {

                    routable++;

                    if (route.isFullyRouted()) {

                        complete++;
                    }

                    connected +=
                            route.getConnectedSinkCount();

                    failed +=
                            route.getFailedSinkCount();
                }

                wireLength +=
                        route.getWireLength();

                vias +=
                        route.getViaCount();
            }

            return new RoutingMetrics(
                    routes.size(),
                    routable,
                    complete,
                    connected,
                    failed,
                    wireLength,
                    vias
            );
        }

        public Set<PinKey> getConnectedPins() {

            Set<PinKey> pins =
                    new HashSet<>();

            for (NetRouteResult route
                    : routes.values()) {

                if (!route.net().isRoutable()) {

                    continue;
                }

                for (RoutingPin pin
                        : route.connectedSinks()) {

                    pins.add(pin.getKey());
                }
            }

            return Set.copyOf(pins);
        }

        public Set<BitRef> getFullyRoutedBits() {

            Set<BitRef> bits =
                    new HashSet<>();

            for (NetRouteResult route
                    : routes.values()) {

                if (route.net().isRoutable()

                        && route.isFullyRouted()) {

                    bits.add(
                            route.net().getBit()
                    );
                }
            }

            return Set.copyOf(bits);
        }

        private void removeWires(BitRef bit) {

            grid.releaseNet(bit);
        }

        private void replaceRoute(
                NetRouteResult route) {

            routes.put(
                    route.net().getBit(),
                    route
            );
        }
    }

    // =========================================
    // TRANSACTION RECORD
    // =========================================

    public record RecoveryTransaction(
            int attempt,
            int iteration,
            String target,
            BitRef targetBit,
            List<String> blockers,
            RecoveryStrategy strategy,
            TransactionStatus status,
            RoutingMetrics before,
            RoutingMetrics proposed,
            int lostExistingConnections,
            int lostFullyRoutedNets,
            double elapsedMilliseconds,
            String message
    ) {

        public RecoveryTransaction {

            blockers = List.copyOf(blockers);
        }

        public boolean isAccepted() {

            return status
                    == TransactionStatus.ACCEPTED;
        }

        public int getProposedSinkGain() {

            return proposed.connectedSinks()

                    - before.connectedSinks();
        }

        public int getCommittedSinkGain() {

            return isAccepted()

                    ? getProposedSinkGain()

                    : 0;
        }

        public boolean isRolledBack() {

            return !isAccepted();
        }
    }

    private record TrialResult(
            RoutingState state,
            RecoveryTransaction transaction
    ) {
    }

    // =========================================
    // ITERATION RECORD
    // =========================================

    public record IterationMetrics(
            int iteration,
            int attemptedTransactions,
            int acceptedTransactions,
            int rejectedTransactions,
            int connectedSinks,
            int failedSinks,
            int fullyRoutedNets,
            double connectivity,
            long wireLength,
            long vias
    ) {
    }

    // =========================================
    // OPTIMIZATION RESULT
    // =========================================

    public static final class RecoveryResult {

        private final RoutingState initialState;

        private final RoutingState finalState;

        private final List<RecoveryTransaction>
                transactions;

        private final List<IterationMetrics>
                iterations;

        private final IntegrityReport validation;

        private final double elapsedMilliseconds;

        private RecoveryResult(
                RoutingState initialState,
                RoutingState finalState,
                List<RecoveryTransaction> transactions,
                List<IterationMetrics> iterations,
                IntegrityReport validation,
                double elapsedMilliseconds) {

            this.initialState = initialState;

            this.finalState = finalState;

            this.transactions =
                    List.copyOf(transactions);

            this.iterations =
                    List.copyOf(iterations);

            this.validation = validation;

            this.elapsedMilliseconds =
                    elapsedMilliseconds;
        }

        public RoutingState getInitialState() {

            return initialState;
        }

        public RoutingState getFinalState() {

            return finalState;
        }

        public RoutingMetrics getBeforeMetrics() {

            return initialState.getMetrics();
        }

        public RoutingMetrics getAfterMetrics() {

            return finalState.getMetrics();
        }

        public List<RecoveryTransaction>
                getTransactions() {

            return transactions;
        }

        public List<IterationMetrics>
                getIterations() {

            return iterations;
        }

        public IntegrityReport getValidation() {

            return validation;
        }

        public int getAttemptCount() {

            return transactions.size();
        }

        public int getAcceptedCount() {

            return (int) transactions.stream()

                    .filter(
                            RecoveryTransaction
                                    ::isAccepted
                    )

                    .count();
        }

        public int getRollbackCount() {

            return getAttemptCount()
                    - getAcceptedCount();
        }

        public int getRecoveredSinkCount() {

            return getAfterMetrics()
                    .connectedSinks()

                    - getBeforeMetrics()
                            .connectedSinks();
        }

        public int getRecoveredNetCount() {

            return getAfterMetrics()
                    .fullyRoutedNets()

                    - getBeforeMetrics()
                            .fullyRoutedNets();
        }

        public double getConnectivityGain() {

            return getAfterMetrics()
                    .getConnectivityPercentage()

                    - getBeforeMetrics()
                            .getConnectivityPercentage();
        }

        public double getOpenNetReduction() {

            int before =
                    getBeforeMetrics()
                            .getOpenNetCount();

            if (before == 0) {

                return 0;
            }

            return 100.0

                    * (before
                            - getAfterMetrics()
                                    .getOpenNetCount())

                    / before;
        }

        public double getElapsedMilliseconds() {

            return elapsedMilliseconds;
        }

        public boolean hasImprovement() {

            return getRecoveredSinkCount() > 0

                    || getRecoveredNetCount() > 0;
        }

        public boolean isValid() {

            return validation.isIntegrityValid();
        }

        public String getModuleName() {

            return finalState
                    .getNetlist()
                    .getModuleName();
        }

        public int getLayerCount() {

            return finalState
                    .getNetlist()
                    .getConfig()
                    .getLayerCount();
        }

        public String createTextReport() {

            RoutingMetrics before =
                    getBeforeMetrics();

            RoutingMetrics after =
                    getAfterMetrics();

            StringBuilder out =
                    new StringBuilder();

            out.append(
                    "SILICONROUTE V14 - RIP-UP AND REROUTE\n"
            );

            out.append(
                    "========================================\n"
            );

            out.append("Module: ")
                    .append(getModuleName())
                    .append("\n");

            out.append("Metal layers: ")
                    .append(getLayerCount())
                    .append("\n\n");

            out.append(String.format(
                    Locale.US,
                    "%-30s %12s %12s%n",
                    "Metric",
                    "Before",
                    "After"
            ));

            appendComparison(
                    out,
                    "Fully routed nets",
                    before.fullyRoutedNets(),
                    after.fullyRoutedNets()
            );

            appendComparison(
                    out,
                    "Connected sinks",
                    before.connectedSinks(),
                    after.connectedSinks()
            );

            appendComparison(
                    out,
                    "Failed sinks",
                    before.failedSinks(),
                    after.failedSinks()
            );

            appendComparison(
                    out,
                    "Open nets",
                    before.getOpenNetCount(),
                    after.getOpenNetCount()
            );

            appendComparison(
                    out,
                    "Wire length",
                    before.wireLength(),
                    after.wireLength()
            );

            appendComparison(
                    out,
                    "Vias",
                    before.viaCount(),
                    after.viaCount()
            );

            out.append(String.format(
                    Locale.US,

                    "%-30s %11.2f%% %11.2f%%%n",

                    "Sink connectivity",

                    before.getConnectivityPercentage(),

                    after.getConnectivityPercentage()
            ));

            out.append("\nRECOVERY ANALYSIS\n");

            out.append("Attempts: ")
                    .append(getAttemptCount())
                    .append("\n");

            out.append("Accepted transactions: ")
                    .append(getAcceptedCount())
                    .append("\n");

            out.append("Rolled back transactions: ")
                    .append(getRollbackCount())
                    .append("\n");

            out.append("Recovered sinks: ")
                    .append(getRecoveredSinkCount())
                    .append("\n");

            out.append("Recovered nets: ")
                    .append(getRecoveredNetCount())
                    .append("\n");

            out.append(String.format(
                    Locale.US,

                    "Connectivity gain: %.4f percentage points%n",

                    getConnectivityGain()
            ));

            out.append(String.format(
                    Locale.US,

                    "Open-net reduction: %.4f%%%n",

                    getOpenNetReduction()
            ));

            out.append("\nINDEPENDENT VALIDATION\n");

            out.append("Short circuits: ")
                    .append(validation.shortCircuits())
                    .append("\n");

            out.append("Illegal steps: ")
                    .append(validation.illegalSteps())
                    .append("\n");

            out.append("Obstacle violations: ")
                    .append(validation.obstacleViolations())
                    .append("\n");

            out.append("Ownership errors: ")
                    .append(validation.ownershipErrors())
                    .append("\n");

            out.append("Connectivity errors: ")
                    .append(validation.connectivityErrors())
                    .append("\n");

            out.append("Accounting errors: ")
                    .append(validation.accountingErrors())
                    .append("\n");

            out.append("Integrity valid: ")
                    .append(validation.isIntegrityValid())
                    .append("\n");

            out.append("Routing completion: ")
                    .append(validation.getStatus())
                    .append("\n");

            out.append("Measured improvement: ")
                    .append(hasImprovement())
                    .append("\n");

            out.append(String.format(
                    Locale.US,

                    "Recovery elapsed time: %.3f ms%n",

                    elapsedMilliseconds
            ));

            out.append(
                    "\nManufacturing sign-off: NOT PERFORMED\n"
            );

            return out.toString();
        }

        public void displaySummary() {

            System.out.println(
                    createTextReport()
            );
        }

        public String createTransactionCSV() {

            StringBuilder out =
                    new StringBuilder();

            out.append(
                    "Attempt,Iteration,Target,Electrical_Bit,"
                    + "Blockers,Strategy,Status,"
                    + "Before_Connected,Proposed_Connected,"
                    + "Proposed_Gain,Committed_Gain,"
                    + "Before_Routed_Nets,Proposed_Routed_Nets,"
                    + "Lost_Existing_Connections,"
                    + "Lost_Fully_Routed_Nets,"
                    + "Before_Wire,Proposed_Wire,"
                    + "Before_Vias,Proposed_Vias,"
                    + "Elapsed_ms,Message\n"
            );

            for (RecoveryTransaction t
                    : transactions) {

                out.append(row(
                        t.attempt(),
                        t.iteration(),
                        t.target(),
                        electricalName(t.targetBit()),
                        String.join(";", t.blockers()),
                        t.strategy(),
                        t.status(),
                        t.before().connectedSinks(),
                        t.proposed().connectedSinks(),
                        t.getProposedSinkGain(),
                        t.getCommittedSinkGain(),
                        t.before().fullyRoutedNets(),
                        t.proposed().fullyRoutedNets(),
                        t.lostExistingConnections(),
                        t.lostFullyRoutedNets(),
                        t.before().wireLength(),
                        t.proposed().wireLength(),
                        t.before().viaCount(),
                        t.proposed().viaCount(),
                        decimal(t.elapsedMilliseconds()),
                        t.message()
                ));
            }

            return out.toString();
        }

        public String createIterationCSV() {

            StringBuilder out =
                    new StringBuilder();

            out.append(
                    "Iteration,Attempts,Accepted,Rejected,"
                    + "Connected_Sinks,Failed_Sinks,"
                    + "Fully_Routed_Nets,Connectivity,"
                    + "Wire_Length,Vias\n"
            );

            for (IterationMetrics i : iterations) {

                out.append(row(
                        i.iteration(),
                        i.attemptedTransactions(),
                        i.acceptedTransactions(),
                        i.rejectedTransactions(),
                        i.connectedSinks(),
                        i.failedSinks(),
                        i.fullyRoutedNets(),
                        decimal(i.connectivity()),
                        i.wireLength(),
                        i.vias()
                ));
            }

            return out.toString();
        }

        public String createNetComparisonCSV() {

            StringBuilder out =
                    new StringBuilder();

            out.append(
                    "Net,Electrical_Bit,"
                    + "Before_Status,After_Status,"
                    + "Before_Connected,After_Connected,"
                    + "Before_Failed,After_Failed,"
                    + "Recovered_Sinks,"
                    + "Before_Wire,After_Wire,"
                    + "Before_Vias,After_Vias\n"
            );

            for (NetRouteResult before
                    : initialState.getResults()) {

                NetRouteResult after =
                        finalState.getRoute(
                                before.net().getBit()
                        );

                out.append(row(
                        before.net().getName(),
                        electricalName(
                                before.net().getBit()
                        ),
                        before.status(),
                        after.status(),
                        before.getConnectedSinkCount(),
                        after.getConnectedSinkCount(),
                        before.getFailedSinkCount(),
                        after.getFailedSinkCount(),

                        after.getConnectedSinkCount()
                                - before
                                        .getConnectedSinkCount(),

                        before.getWireLength(),
                        after.getWireLength(),
                        before.getViaCount(),
                        after.getViaCount()
                ));
            }

            return out.toString();
        }

        public String createFinalRouteCSV() {

            StringBuilder out =
                    new StringBuilder();

            out.append(
                    "Net,Electrical_Bit,Path,Point,"
                    + "X,Y,Layer\n"
            );

            for (NetRouteResult route
                    : finalState.getResults()) {

                int pathIndex = 0;

                for (List<GridPoint> path
                        : route.paths()) {

                    int pointIndex = 0;

                    for (GridPoint point : path) {

                        out.append(row(
                                route.net().getName(),
                                electricalName(
                                        route.net().getBit()
                                ),
                                pathIndex,
                                pointIndex++,
                                point.x(),
                                point.y(),
                                point.layer()
                        ));
                    }

                    pathIndex++;
                }
            }

            return out.toString();
        }

        public List<Path> exportReports(
                String prefix) throws IOException {

            if (prefix == null

                    || !prefix.matches(
                            "[A-Za-z0-9_-]+")) {

                throw new IllegalArgumentException(
                        "Invalid report prefix"
                );
            }

            return List.of(

                    writeReport(
                            prefix + "_recovery_report.txt",
                            createTextReport()
                    ),

                    writeReport(
                            prefix + "_transactions.csv",
                            createTransactionCSV()
                    ),

                    writeReport(
                            prefix + "_iterations.csv",
                            createIterationCSV()
                    ),

                    writeReport(
                            prefix + "_net_comparison.csv",
                            createNetComparisonCSV()
                    ),

                    writeReport(
                            prefix + "_final_routes.csv",
                            createFinalRouteCSV()
                    )
            );
        }
    }

    // =========================================
    // ENGINE CONFIGURATION
    // =========================================

    private final RecoveryOptions options;

    public RipUpRerouteEngine() {

        this(
                RecoveryOptions.createDefault()
        );
    }

    public RipUpRerouteEngine(
            RecoveryOptions options) {

        this.options =
                Objects.requireNonNull(options);
    }

    public RecoveryOptions getOptions() {

        return options;
    }

    // =========================================
    // GENERAL UTILITIES
    // =========================================

    private static String electricalName(
            BitRef bit) {

        return bit.isSignal()

                ? "SIGNAL("
                        + bit.getSignalId()
                        + ")"

                : "CONSTANT("
                        + bit.getConstant()
                        + ")";
    }

    private static String decimal(double value) {

        return String.format(
                Locale.US,
                "%.4f",
                value
        );
    }

    private static String row(Object... values) {

        StringBuilder out =
                new StringBuilder();

        for (int i = 0; i < values.length; i++) {

            if (i > 0) {

                out.append(",");
            }

            Object value = values[i];

            if (value instanceof Number

                    || value instanceof Boolean) {

                out.append(value);

            } else {

                out.append("\"");

                out.append(
                        String.valueOf(value)
                                .replace("\"", "\"\"")
                );

                out.append("\"");
            }
        }

        return out.append("\n").toString();
    }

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

    private static void appendComparison(
            StringBuilder out,
            String name,
            long before,
            long after) {

        out.append(String.format(
                Locale.US,

                "%-30s %12d %12d%n",

                name,
                before,
                after
        ));
    }

    private static int countLost(
            Set<?> before,
            Set<?> after) {

        int lost = 0;

        for (Object item : before) {

            if (!after.contains(item)) {

                lost++;
            }
        }

        return lost;
    }

    // =========================================
    // INDEPENDENT GRAPH TRAVERSAL
    // =========================================

    private static Set<GridPoint> reachable(
            Map<GridPoint, Set<GridPoint>> graph,
            GridPoint source) {

        Set<GridPoint> visited =
                new HashSet<>();

        ArrayDeque<GridPoint> queue =
                new ArrayDeque<>();

        visited.add(source);

        queue.add(source);

        while (!queue.isEmpty()) {

            GridPoint current =
                    queue.removeFirst();

            for (GridPoint next
                    : graph.getOrDefault(
                            current,
                            Set.of()
                    )) {

                if (visited.add(next)) {

                    queue.addLast(next);
                }
            }
        }

        return visited;
    }

    // =========================================
    // INDEPENDENT RECOVERY VALIDATOR
    // =========================================

    public static IntegrityReport validateState(
            RoutingState state) {

        Objects.requireNonNull(state);

        List<String> errors =
                new ArrayList<>();

        int shorts = 0;
        int illegal = 0;
        int obstacles = 0;
        int ownership = 0;
        int connectivity = 0;
        int accounting = 0;
        int openNets = 0;
        int disconnectedSinks = 0;

        RoutingConfig config =
                state.netlist.getConfig();

        // Rebuild static geometry independently.

        RoutingGrid staticGrid =
                RoutingGrid.fromPhysicalNetlist(
                        state.netlist
                );

        Map<GridPoint, BitRef> expectedOwners =
                new HashMap<>();

        Set<BitRef> seenNets =
                new HashSet<>();

        for (NetRouteResult route
                : state.routes.values()) {

            RoutingNet net =
                    route.net();

            BitRef bit =
                    net.getBit();

            if (!seenNets.add(bit)) {

                accounting++;

                errors.add(
                        "Duplicate net: "
                        + net.getName()
                );
            }

            if (state.netlist.findNet(bit).isEmpty()) {

                accounting++;

                errors.add(
                        "Unknown net: "
                        + net.getName()
                );
            }

            Map<GridPoint, Set<GridPoint>> graph =
                    new HashMap<>();

            Set<RoutingEdge> uniqueEdges =
                    new HashSet<>();

            for (List<GridPoint> path
                    : route.paths()) {

                if (path.isEmpty()) {

                    accounting++;

                    errors.add(
                            "Empty routing path"
                    );
                }

                for (int i = 0;
                        i < path.size();
                        i++) {

                    GridPoint point =
                            path.get(i);

                    if (!config.isValidNode(
                            point.x(),
                            point.y(),
                            point.layer())) {

                        illegal++;

                        errors.add(
                                "Out-of-bounds route"
                        );

                        continue;
                    }

                    if (staticGrid.isBlocked(point)) {

                        obstacles++;

                        errors.add(
                                "Gate obstacle violation"
                        );
                    }

                    var pin =
                            staticGrid.getPin(point);

                    if (pin.isPresent()

                            && !pin.get()
                                    .getBit()
                                    .equals(bit)) {

                        shorts++;

                        errors.add(
                                "Foreign pin access"
                        );
                    }

                    BitRef previousOwner =
                            expectedOwners.putIfAbsent(
                                    point,
                                    bit
                            );

                    if (previousOwner != null

                            && !previousOwner.equals(bit)) {

                        shorts++;

                        errors.add(
                                "Cross-net wire overlap"
                        );
                    }

                    graph.computeIfAbsent(
                            point,
                            key -> new HashSet<>()
                    );

                    if (i == 0) {

                        continue;
                    }

                    GridPoint previous =
                            path.get(i - 1);

                    if (!config.canMove(
                            previous.x(),
                            previous.y(),
                            previous.layer(),
                            point.x(),
                            point.y(),
                            point.layer())) {

                        illegal++;

                        errors.add(
                                "Illegal routing movement"
                        );
                    }

                    graph.computeIfAbsent(
                            previous,
                            key -> new HashSet<>()

                    ).add(point);

                    graph.get(point).add(previous);

                    uniqueEdges.add(
                            canonicalEdge(
                                    previous,
                                    point
                            )
                    );
                }
            }

            long measuredWire =
                    uniqueEdges.stream()

                            .filter(
                                    edge -> !edge.isVia()
                            )

                            .count();

            long measuredVias =
                    uniqueEdges.stream()

                            .filter(
                                    RoutingEdge::isVia
                            )

                            .count();

            if (measuredWire
                    != route.getWireLength()

                    || measuredVias
                            != route.getViaCount()) {

                accounting++;

                errors.add(
                        "Wire/via accounting mismatch: "
                        + net.getName()
                );
            }

            if (!net.isRoutable()) {

                if (!route.paths().isEmpty()) {

                    accounting++;

                    errors.add(
                            "Unsupported net owns routes"
                    );
                }

                continue;
            }

            RoutingPin driver =
                    net.getPrimaryDriver()
                            .orElseThrow();

            Set<GridPoint> visited =
                    reachable(
                            graph,
                            driver.getLocation()
                    );

            Set<PinKey> actualConnected =
                    new HashSet<>();

            Set<PinKey> actualFailed =
                    new HashSet<>();

            for (RoutingPin sink
                    : net.getSinks()) {

                if (visited.contains(
                        sink.getLocation())) {

                    actualConnected.add(
                            sink.getKey()
                    );

                } else {

                    actualFailed.add(
                            sink.getKey()
                    );
                }
            }

            Set<PinKey> declaredConnected =
                    new HashSet<>();

            Set<PinKey> declaredFailed =
                    new HashSet<>();

            for (RoutingPin pin
                    : route.connectedSinks()) {

                declaredConnected.add(
                        pin.getKey()
                );
            }

            for (RoutingPin pin
                    : route.failedSinks()) {

                declaredFailed.add(
                        pin.getKey()
                );
            }

            if (!actualConnected.equals(
                    declaredConnected)

                    || !actualFailed.equals(
                            declaredFailed)

                    || declaredConnected.size()
                            != route.getConnectedSinkCount()

                    || declaredFailed.size()
                            != route.getFailedSinkCount()) {

                connectivity++;

                errors.add(
                        "Sink identity mismatch: "
                        + net.getName()
                );
            }

            if (!visited.containsAll(
                    graph.keySet())) {

                connectivity++;

                errors.add(
                        "Disconnected wire fragment: "
                        + net.getName()
                );
            }

            boolean complete =
                    actualFailed.isEmpty();

            if (complete
                    != route.isFullyRouted()) {

                accounting++;

                errors.add(
                        "Routing status mismatch: "
                        + net.getName()
                );
            }

            if (!complete) {

                openNets++;

                disconnectedSinks +=
                        actualFailed.size();
            }
        }

        Set<BitRef> expectedNets =
                new HashSet<>(
                        state.netlist
                                .getNetIndex()
                                .keySet()
                );

        if (!seenNets.equals(expectedNets)) {

            accounting++;

            errors.add(
                    "Electrical net inventory mismatch"
            );
        }

        Map<GridPoint, BitRef> actualOwners =
                state.grid.getWireOwners();

        Set<GridPoint> allPoints =
                new HashSet<>(
                        expectedOwners.keySet()
                );

        allPoints.addAll(
                actualOwners.keySet()
        );

        for (GridPoint point : allPoints) {

            if (!Objects.equals(
                    expectedOwners.get(point),
                    actualOwners.get(point))) {

                ownership++;

                errors.add(
                        "Wire ownership mismatch: "
                        + point
                );
            }
        }

        List<String> gridErrors =
                state.grid.validateGrid();

        if (!gridErrors.isEmpty()) {

            accounting += gridErrors.size();

            errors.addAll(gridErrors);
        }

        RoutingMetrics metrics =
                state.getMetrics();

        if (metrics.getOpenNetCount() != openNets

                || metrics.failedSinks()
                        != disconnectedSinks) {

            accounting++;

            errors.add(
                    "Design-level accounting mismatch"
            );
        }

        return new IntegrityReport(
                shorts,
                illegal,
                obstacles,
                ownership,
                connectivity,
                accounting,
                openNets,
                disconnectedSinks,
                errors
        );
    }

    private static RoutingEdge canonicalEdge(
            GridPoint first,
            GridPoint second) {

        Comparator<GridPoint> order =
                Comparator.comparingInt(
                        GridPoint::layer
                )

                .thenComparingInt(
                        GridPoint::x
                )

                .thenComparingInt(
                        GridPoint::y
                );

        return order.compare(first, second) <= 0

                ? new RoutingEdge(first, second)

                : new RoutingEdge(second, first);
    }

    // =========================================
    // TRANSACTION ACCEPTANCE POLICY
    // =========================================

    private TransactionStatus evaluate(
            RoutingMetrics before,
            RoutingMetrics proposed,
            IntegrityReport validation,
            int lostConnections,
            int lostCompleteNets) {

        if (!validation.isIntegrityValid()) {

            return TransactionStatus
                    .REJECTED_VALIDATION;
        }

        if (options.protectExistingConnections()

                && lostConnections > 0) {

            return TransactionStatus
                    .REJECTED_CONNECTION_LOSS;
        }

        if (options.protectFullyRoutedNets()

                && lostCompleteNets > 0) {

            return TransactionStatus
                    .REJECTED_CONNECTION_LOSS;
        }

        if (proposed.connectedSinks()
                < before.connectedSinks()

                || proposed.fullyRoutedNets()
                        < before.fullyRoutedNets()) {

            return TransactionStatus
                    .REJECTED_NO_IMPROVEMENT;
        }

        boolean improved =

                proposed.connectedSinks()
                        > before.connectedSinks()

                || proposed.fullyRoutedNets()
                        > before.fullyRoutedNets();

        return improved

                ? TransactionStatus.ACCEPTED

                : TransactionStatus
                        .REJECTED_NO_IMPROVEMENT;
    }

    // =========================================
    // ROUTER CREATION
    // =========================================

    private MultiLayerRouter createRouter(
            RoutingConfig config,
            int iteration) {

        int viaCost =
                config.getViaCost();

        int nonPreferredCost =
                config.getNonPreferredDirectionCost();

        int bendCost =
                config.getBendCost();

        // Explore alternative routing costs
        // during successive recovery iterations.

        if (iteration % 3 == 2) {

            viaCost = Math.max(
                    1,
                    viaCost / 2
            );

        } else if (iteration % 3 == 0) {

            nonPreferredCost =
                    Math.max(
                            0,
                            nonPreferredCost - 1
                    );

            bendCost =
                    Math.max(
                            0,
                            bendCost - 1
                    );
        }

        return new MultiLayerRouter(
                new RouterOptions(
                        options.maximumSearchNodes(),
                        1,
                        config.getWireCost(),
                        viaCost,
                        nonPreferredCost,
                        bendCost,
                        config.getCongestionCost()
                )
        );
    }

    // =========================================
    // TRANSACTIONAL RIP-UP AND REROUTE
    // =========================================

    private TrialResult attemptRecovery(
            RoutingState current,
            BitRef targetBit,
            Collection<BitRef> blockerBits,
            int iteration,
            int attempt,
            RecoveryStrategy strategy) {

        long start =
                System.nanoTime();

        RoutingMetrics before =
                current.getMetrics();

        RoutingMetrics proposed = before;

        NetRouteResult target =
                current.getRoute(targetBit);

        if (target == null

                || !target.net().isRoutable()

                || target.getFailedSinkCount() == 0) {

            throw new IllegalArgumentException(
                    "Invalid recovery target"
            );
        }

        LinkedHashSet<BitRef> selected =
                new LinkedHashSet<>();

        for (BitRef bit : blockerBits) {

            if (bit.equals(targetBit)) {

                continue;
            }

            NetRouteResult route =
                    current.getRoute(bit);

            if (route != null

                    && route.net().isRoutable()

                    && !current.grid
                            .getOccupiedPointsForNet(bit)
                            .isEmpty()) {

                selected.add(bit);
            }

            if (selected.size()
                    >= options.maximumBlockers()) {

                break;
            }
        }

        if (options.maximumBlockers() == 0) {

            selected.clear();
        }

        List<String> blockerNames =
                selected.stream()

                        .map(bit ->
                                current.getRoute(bit)
                                        .net()
                                        .getName())

                        .toList();

        TransactionStatus status;

        String message;

        int lostConnections = 0;

        int lostCompleteNets = 0;

        RoutingState candidate = null;

        try {

            // Copy-on-write transaction.
            // Original routing is never modified.

            candidate = current.copy();

            candidate.removeWires(targetBit);

            for (BitRef bit : selected) {

                candidate.removeWires(bit);
            }

            MultiLayerRouter router =
                    createRouter(
                            current.netlist.getConfig(),
                            iteration
                    );

            List<BitRef> order =
                    new ArrayList<>();

            if (strategy
                    == RecoveryStrategy.BLOCKER_FIRST) {

                order.addAll(selected);

                order.add(targetBit);

            } else {

                order.add(targetBit);

                order.addAll(selected);
            }

            // Reroute every removed net.

            for (BitRef bit : order) {

                RoutingNet net =
                        current.getRoute(bit).net();

                NetRouteResult newRoute =
                        router.routeNet(
                                candidate.grid,
                                net
                        );

                candidate.replaceRoute(
                        newRoute
                );
            }

            proposed =
                    candidate.getMetrics();

            lostConnections =
                    countLost(
                            current.getConnectedPins(),
                            candidate.getConnectedPins()
                    );

            lostCompleteNets =
                    countLost(
                            current.getFullyRoutedBits(),
                            candidate.getFullyRoutedBits()
                    );

            IntegrityReport validation =
                    validateState(candidate);

            status =
                    evaluate(
                            before,
                            proposed,
                            validation,
                            lostConnections,
                            lostCompleteNets
                    );

            message = switch (status) {

                case ACCEPTED ->
                    "Improved routing committed";

                case REJECTED_CONNECTION_LOSS ->
                    "Existing connections protected";

                case REJECTED_VALIDATION ->
                    "Independent validation rejected trial";

                case REJECTED_NO_IMPROVEMENT ->
                    "No acceptable connectivity gain";

                case REJECTED_EXCEPTION ->
                    "Unexpected recovery failure";
            };

            if (!validation.isIntegrityValid()

                    && !validation.errors().isEmpty()) {

                message += ": "

                        + validation.errors().get(0);
            }

        } catch (RuntimeException exception) {

            status =
                    TransactionStatus
                            .REJECTED_EXCEPTION;

            message =
                    exception.getClass()
                            .getSimpleName()

                    + ": "

                    + exception.getMessage();
        }

        double elapsed =
                (System.nanoTime() - start)
                        / 1_000_000.0;

        RecoveryTransaction transaction =
                new RecoveryTransaction(
                        attempt,
                        iteration,
                        target.net().getName(),
                        targetBit,
                        blockerNames,
                        strategy,
                        status,
                        before,
                        proposed,
                        lostConnections,
                        lostCompleteNets,
                        elapsed,
                        message
                );

        // Commit candidate or discard it.
        // No reverse mutation is necessary.

        RoutingState resultingState =

                status == TransactionStatus.ACCEPTED

                        ? candidate

                        : current;

        return new TrialResult(
                resultingState,
                transaction
        );
    }

    // =========================================
    // CURRENT OCCUPANCY BLOCKER DISCOVERY
    // =========================================

    private record DiagnosticNode(
            GridPoint point,
            long cost
    ) {
    }

    private Map<BitRef, Integer> discoverBlockers(
            RoutingState state,
            RoutingNet net,
            RoutingPin sink,
            Map<BitRef, Double> historicalPenalties) {

        RoutingConfig config =
                state.netlist.getConfig();

        RoutingGrid staticGrid =
                RoutingGrid.fromPhysicalNetlist(
                        state.netlist
                );

        BitRef targetBit =
                net.getBit();

        GridPoint target =
                sink.getLocation();

        java.util.PriorityQueue<DiagnosticNode> queue =
                new java.util.PriorityQueue<>(

                        Comparator.comparingLong(
                                DiagnosticNode::cost
                        )

                        .thenComparingInt(
                                node ->
                                        node.point().layer()
                        )

                        .thenComparingInt(
                                node ->
                                        node.point().x()
                        )

                        .thenComparingInt(
                                node ->
                                        node.point().y()
                        )
                );

        Map<GridPoint, Long> distances =
                new HashMap<>();

        Map<GridPoint, GridPoint> parents =
                new HashMap<>();

        Set<GridPoint> sources =
                new HashSet<>(
                        state.grid
                                .getOccupiedPointsForNet(
                                        targetBit
                                )
                );

        sources.add(
                net.getPrimaryDriver()
                        .orElseThrow()
                        .getLocation()
        );

        for (GridPoint source : sources) {

            distances.put(source, 0L);

            queue.add(
                    new DiagnosticNode(source, 0)
            );
        }

        int expanded = 0;

        boolean found = false;

        while (!queue.isEmpty()

                && expanded
                        < options.maximumSearchNodes()) {

            DiagnosticNode current =
                    queue.poll();

            GridPoint point =
                    current.point();

            if (current.cost()

                    != distances.getOrDefault(
                            point,
                            Long.MAX_VALUE
                    )) {

                continue;
            }

            expanded++;

            if (point.equals(target)) {

                found = true;

                break;
            }

            for (GridPoint next
                    : staticGrid.getNeighbors(point)) {

                if (!config.canMove(
                        point.x(),
                        point.y(),
                        point.layer(),
                        next.x(),
                        next.y(),
                        next.layer())) {

                    continue;
                }

                // Static obstacles and foreign pins
                // cannot be removed.

                if (!staticGrid.canTraverse(
                        next,
                        targetBit)) {

                    continue;
                }

                long moveCost =
                        config.calculateBaseMoveCost(
                                point.x(),
                                point.y(),
                                point.layer(),
                                next.x(),
                                next.y(),
                                next.layer()
                        );

                var owner =
                        state.grid.getWireOwner(next);

                if (owner.isPresent()

                        && !owner.get().equals(
                                targetBit)) {

                    double history =
                            historicalPenalties
                                    .getOrDefault(
                                            owner.get(),
                                            0.0
                                    );

                    // Diagnostic traversal only.
                    // Foreign wires remain untouched.

                    moveCost += 50

                            + Math.min(
                                    50L,
                                    Math.round(history / 10)
                            );
                }

                long nextCost =
                        current.cost() + moveCost;

                if (nextCost

                        < distances.getOrDefault(
                                next,
                                Long.MAX_VALUE
                        )) {

                    distances.put(
                            next,
                            nextCost
                    );

                    parents.put(
                            next,
                            point
                    );

                    queue.add(
                            new DiagnosticNode(
                                    next,
                                    nextCost
                            )
                    );
                }
            }
        }

        Map<BitRef, Integer> blockers =
                new HashMap<>();

        if (!found) {

            return blockers;
        }

        GridPoint point = target;

        while (point != null) {

            var owner =
                    state.grid.getWireOwner(point);

            if (owner.isPresent()

                    && !owner.get().equals(
                            targetBit)) {

                blockers.merge(
                        owner.get(),
                        1,
                        Integer::sum
                );
            }

            point = parents.get(point);
        }

        return blockers;
    }

    // =========================================
    // ADAPTIVE BLOCKER SELECTION
    // =========================================

    private List<BitRef> selectBlockers(
            RoutingState state,
            NetRouteResult target,
            RecoveryPlan initialPlan,
            Map<BitRef, Double> history,
            Map<BitRef, Integer> rejectedBlockers,
            boolean useInitialPlan) {

        Map<BitRef, Double> scores =
                new HashMap<>();

        if (useInitialPlan

                && initialPlan != null) {

            for (BlockerCandidate blocker
                    : initialPlan.blockers()) {

                if (!state.grid
                        .getOccupiedPointsForNet(
                                blocker.blockerBit()
                        ).isEmpty()) {

                    scores.put(
                            blocker.blockerBit(),

                            Math.max(
                                    0,
                                    blocker.selectionScore()
                            )
                    );
                }
            }
        }

        // Recompute path-specific blockers
        // from the current routing state.

        for (RoutingPin sink
                : target.failedSinks()) {

            Map<BitRef, Integer> hits =
                    discoverBlockers(
                            state,
                            target.net(),
                            sink,
                            history
                    );

            for (var entry : hits.entrySet()) {

                BitRef bit =
                        entry.getKey();

                NetRouteResult blocker =
                        state.getRoute(bit);

                if (blocker == null

                        || bit.equals(
                                target.net().getBit())) {

                    continue;
                }

                double score =

                        20.0

                        + entry.getValue() * 3.0

                        + Math.min(
                                20,
                                history.getOrDefault(
                                        bit,
                                        0.0
                                ) / 10.0
                        )

                        - blocker
                                .getConnectedSinkCount()
                                * 2.0

                        - rejectedBlockers
                                .getOrDefault(bit, 0)
                                * 4.0;

                scores.merge(
                        bit,
                        score,
                        Double::sum
                );
            }
        }

        return scores.entrySet()
                .stream()

                .filter(entry ->
                        !state.grid
                                .getOccupiedPointsForNet(
                                        entry.getKey()
                                ).isEmpty())

                .sorted(
                        Map.Entry
                                .<BitRef, Double>
                                        comparingByValue()

                                .reversed()

                                .thenComparing(
                                        entry ->
                                                electricalName(
                                                        entry.getKey()
                                                )
                                )
                )

                .limit(
                        options.maximumBlockers()
                )

                .map(Map.Entry::getKey)

                .toList();
    }

    // =========================================
    // DYNAMIC TARGET RANKING
    // =========================================

    private List<NetRouteResult> rankTargets(
            RoutingState state,
            Map<BitRef, Double> initialScores,
            Map<BitRef, Integer> failedAttempts) {

        return state.getResults()
                .stream()

                .filter(route ->
                        route.net().isRoutable()

                        && route.getFailedSinkCount() > 0)

                .sorted(
                        Comparator.comparingDouble(
                                (NetRouteResult route) ->

                                        calculateRecoveryPriority(
                                                route,
                                                initialScores,
                                                failedAttempts
                                        )
                        )

                        .reversed()

                        .thenComparing(
                                route ->
                                        route.net().getName()
                        )

                        .thenComparing(
                                route ->
                                        electricalName(
                                                route.net().getBit()
                                        )
                        )
                )

                .toList();
    }

    private static double calculateRecoveryPriority(
            NetRouteResult route,
            Map<BitRef, Double> initialScores,
            Map<BitRef, Integer> failedAttempts) {

        BitRef bit =
                route.net().getBit();

        int total =
                route.getConnectedSinkCount()

                + route.getFailedSinkCount();

        double failureRatio =
                total == 0

                        ? 0

                        : route.getFailedSinkCount()
                                / (double) total;

        return initialScores
                .getOrDefault(bit, 0.0)

                + route.getFailedSinkCount() * 12.0

                + failureRatio * 15.0

                - failedAttempts
                        .getOrDefault(bit, 0)
                        * 18.0;
    }

    // =========================================
    // RECOVERY STRATEGY SELECTION
    // =========================================

    private RecoveryStrategy selectStrategy(
            int iteration,
            int attempt) {

        if (options.strategy()
                != RecoveryStrategy.ADAPTIVE) {

            return options.strategy();
        }

        if ((iteration + attempt) % 3 == 0) {

            return RecoveryStrategy.BLOCKER_FIRST;
        }

        return RecoveryStrategy.TARGET_FIRST;
    }

    // =========================================
    // MAIN OPTIMIZATION ENGINE
    // =========================================

    public RecoveryResult optimize(
            DesignRoutingResult original,
            PriorityResult priorityResult) {

        Objects.requireNonNull(original);

        Objects.requireNonNull(priorityResult);

        long start =
                System.nanoTime();

        if (!priorityResult.isValid()) {

            throw new IllegalArgumentException(
                    "Invalid priority result"
            );
        }

        if (!original.getModuleName().equals(
                priorityResult.getModuleName())

                || original.getNetlist()
                        .getConfig()
                        .getLayerCount()

                        != priorityResult.getLayerCount()) {

            throw new IllegalArgumentException(
                    "Priority configuration mismatch"
            );
        }

        if (priorityResult.getTotalNetCount()
                != original.getTotalNetCount()

                || priorityResult.getFailedSinkCount()
                        != original.getFailedSinkCount()

                || priorityResult.getConnectedSinkCount()
                        != original.getConnectedSinkCount()) {

            throw new IllegalArgumentException(
                    "Priority result does not match routing"
            );
        }

        for (NetRouteResult route
                : original.getResults()) {

            var priority =
                    priorityResult.findNet(
                            route.net().getBit()
                    ).orElseThrow(
                            () -> new IllegalArgumentException(
                                    "Missing priority net"
                            )
                    );

            if (priority.failedSinks()
                    != route.getFailedSinkCount()

                    || priority.connectedSinks()
                            != route.getConnectedSinkCount()) {

                throw new IllegalArgumentException(
                        "Per-net priority mismatch"
                );
            }
        }

        RoutingState initial =
                RoutingState.from(original);

        IntegrityReport initialValidation =
                validateState(initial);

        if (!initialValidation.isIntegrityValid()) {

            throw new IllegalStateException(
                    "Invalid starting routing state: "

                    + initialValidation.errors()
            );
        }

        RoutingState current = initial;

        Map<BitRef, Double> initialScores =
                new HashMap<>();

        Map<BitRef, Double> history =
                new HashMap<>();

        Map<BitRef, RecoveryPlan> plans =
                new HashMap<>();

        for (var priority
                : priorityResult.getPriorities()) {

            initialScores.put(
                    priority.bit(),
                    priority.priorityScore()
            );

            history.put(
                    priority.bit(),
                    priority.historicalPenalty()
            );
        }

        for (RecoveryPlan plan
                : priorityResult.getRecoveryPlans()) {

            plans.put(
                    plan.target().bit(),
                    plan
            );
        }

        Map<BitRef, Integer> failedAttempts =
                new HashMap<>();

        Map<BitRef, Integer> rejectedBlockers =
                new HashMap<>();

        List<RecoveryTransaction> transactions =
                new ArrayList<>();

        List<IterationMetrics> iterations =
                new ArrayList<>();

        RoutingMetrics startingMetrics =
                initial.getMetrics();

        iterations.add(
                new IterationMetrics(
                        0,
                        0,
                        0,
                        0,
                        startingMetrics.connectedSinks(),
                        startingMetrics.failedSinks(),
                        startingMetrics.fullyRoutedNets(),
                        startingMetrics
                                .getConnectivityPercentage(),
                        startingMetrics.wireLength(),
                        startingMetrics.viaCount()
                )
        );

        // =====================================
        // ADAPTIVE RECOVERY ITERATIONS
        // =====================================

        for (int iteration = 1;

                iteration <= options.maximumIterations()

                && transactions.size()
                        < options.maximumAttempts();

                iteration++) {

            if (current.getMetrics()
                    .failedSinks() == 0) {

                break;
            }

            int attemptsBefore =
                    transactions.size();

            int acceptedThisIteration = 0;

            Set<BitRef> processed =
                    new HashSet<>();

            System.out.println(
                    "\nRECOVERY ITERATION "
                    + iteration
            );

            while (processed.size()

                    < options.maximumTargetsPerIteration()

                    && transactions.size()
                            < options.maximumAttempts()) {

                List<NetRouteResult> ranked =
                        rankTargets(
                                current,
                                initialScores,
                                failedAttempts
                        );

                NetRouteResult target =
                        ranked.stream()

                                .filter(route ->
                                        !processed.contains(
                                                route.net()
                                                        .getBit()
                                        ))

                                .findFirst()

                                .orElse(null);

                if (target == null) {

                    break;
                }

                BitRef targetBit =
                        target.net().getBit();

                processed.add(targetBit);

                boolean accepted = false;

                // First try rerouting only the target.

                TrialResult direct =
                        attemptRecovery(
                                current,
                                targetBit,
                                List.of(),
                                iteration,
                                transactions.size() + 1,
                                RecoveryStrategy.TARGET_FIRST
                        );

                transactions.add(
                        direct.transaction()
                );

                if (direct.transaction().isAccepted()) {

                    current = direct.state();

                    accepted = true;

                    acceptedThisIteration++;

                    printAccepted(
                            direct.transaction()
                    );
                }

                if (!accepted

                        && transactions.size()
                                < options.maximumAttempts()) {

                    List<BitRef> blockers =
                            selectBlockers(
                                    current,
                                    target,
                                    plans.get(targetBit),
                                    history,
                                    rejectedBlockers,

                                    iteration == 1

                                    && acceptedThisIteration == 0
                            );

                    // Try one blocker, then two,
                    // then the configured maximum.

                    for (int count = 1;

                            count <= blockers.size()

                            && transactions.size()
                                    < options.maximumAttempts();

                            count++) {

                        List<BitRef> selected =
                                List.copyOf(
                                        blockers.subList(
                                                0,
                                                count
                                        )
                                );

                        RecoveryStrategy strategy =
                                selectStrategy(
                                        iteration,
                                        transactions.size() + 1
                                );

                        TrialResult trial =
                                attemptRecovery(
                                        current,
                                        targetBit,
                                        selected,
                                        iteration,
                                        transactions.size() + 1,
                                        strategy
                                );

                        transactions.add(
                                trial.transaction()
                        );

                        if (trial.transaction()
                                .isAccepted()) {

                            current = trial.state();

                            accepted = true;

                            acceptedThisIteration++;

                            failedAttempts.remove(
                                    targetBit
                            );

                            printAccepted(
                                    trial.transaction()
                            );

                            break;

                        } else {

                            for (BitRef bit
                                    : selected) {

                                rejectedBlockers.merge(
                                        bit,
                                        1,
                                        Integer::sum
                                );
                            }
                        }
                    }
                }

                if (!accepted) {

                    failedAttempts.merge(
                            targetBit,
                            1,
                            Integer::sum
                    );
                }
            }

            RoutingMetrics metrics =
                    current.getMetrics();

            int attempted =
                    transactions.size()
                            - attemptsBefore;

            IterationMetrics iterationMetrics =
                    new IterationMetrics(
                            iteration,
                            attempted,
                            acceptedThisIteration,

                            attempted
                                    - acceptedThisIteration,

                            metrics.connectedSinks(),
                            metrics.failedSinks(),
                            metrics.fullyRoutedNets(),
                            metrics
                                    .getConnectivityPercentage(),
                            metrics.wireLength(),
                            metrics.viaCount()
                    );

            iterations.add(
                    iterationMetrics
            );

            System.out.printf(
                    Locale.US,

                    "Attempts: %d | Accepted: %d"
                    + " | Connectivity: %.2f%%%n",

                    attempted,
                    acceptedThisIteration,
                    metrics.getConnectivityPercentage()
            );

            if (attempted == 0) {

                break;
            }
        }

        IntegrityReport finalValidation =
                validateState(current);

        if (!finalValidation.isIntegrityValid()) {

            throw new IllegalStateException(
                    "Committed state failed final validation"
            );
        }

        return new RecoveryResult(
                initial,
                current,
                transactions,
                iterations,
                finalValidation,

                (System.nanoTime() - start)
                        / 1_000_000.0
        );
    }

    private static void printAccepted(
            RecoveryTransaction transaction) {

        System.out.printf(
                Locale.US,

                "ACCEPTED | %s | Blockers: %d"
                + " | Recovered sinks: %+d"
                + " | Connectivity: %.2f%%%n",

                transaction.target(),
                transaction.blockers().size(),
                transaction.getCommittedSinkGain(),

                transaction.proposed()
                        .getConnectivityPercentage()
        );
    }

    // =========================================
    // COMBINED BENCHMARK REPORT
    // =========================================

    public static String createCombinedCSV(
            List<RecoveryResult> results) {

        StringBuilder out =
                new StringBuilder();

        out.append(
                "Module,Layers,Total_Nets,"
                + "Before_Routed,After_Routed,"
                + "Before_Open,After_Open,"
                + "Before_Connected,After_Connected,"
                + "Before_Failed,After_Failed,"
                + "Before_Connectivity,After_Connectivity,"
                + "Connectivity_Gain_PP,"
                + "Recovered_Sinks,Recovered_Nets,"
                + "Before_Wire,After_Wire,"
                + "Before_Vias,After_Vias,"
                + "Attempts,Accepted,Rollbacks,"
                + "Short_Circuits,Integrity_Valid,"
                + "Completion,Recovery_ms\n"
        );

        for (RecoveryResult result : results) {

            RoutingMetrics before =
                    result.getBeforeMetrics();

            RoutingMetrics after =
                    result.getAfterMetrics();

            out.append(row(
                    result.getModuleName(),
                    result.getLayerCount(),
                    before.totalNets(),
                    before.fullyRoutedNets(),
                    after.fullyRoutedNets(),
                    before.getOpenNetCount(),
                    after.getOpenNetCount(),
                    before.connectedSinks(),
                    after.connectedSinks(),
                    before.failedSinks(),
                    after.failedSinks(),

                    decimal(
                            before.getConnectivityPercentage()
                    ),

                    decimal(
                            after.getConnectivityPercentage()
                    ),

                    decimal(
                            result.getConnectivityGain()
                    ),

                    result.getRecoveredSinkCount(),
                    result.getRecoveredNetCount(),
                    before.wireLength(),
                    after.wireLength(),
                    before.viaCount(),
                    after.viaCount(),
                    result.getAttemptCount(),
                    result.getAcceptedCount(),
                    result.getRollbackCount(),
                    result.getValidation().shortCircuits(),
                    result.isValid(),
                    result.getValidation().getStatus(),

                    decimal(
                            result.getElapsedMilliseconds()
                    )
            ));
        }

        return out.toString();
    }

    // =========================================
    // HARDWARE PREPARATION
    // =========================================

    private static YosysDesign loadDesign(
            String module) throws IOException {

        return new YosysNetlistImporter()
                .importNetlist(
                        EDA_DIRECTORY.resolve(
                                module + ".json"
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

        return new MultiLayerRouter(
                new RouterOptions(
                        250000,
                        4,
                        1,
                        8,
                        3,
                        2,
                        5
                )
        ).route(netlist);
    }

    private static PriorityResult preparePriorities(
            DesignRoutingResult routing,
            String label) {

        ConflictReport report =
                RoutingConflictAnalyzer.analyze(
                        routing
                );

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

        return new NetPriorityOptimizer()
                .optimize(
                        routing,
                        report,
                        history
                );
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
                    "Reason: "
                    + exception.getMessage()
            );
        }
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

    private static IntegrityReport cleanReport() {

        return new IntegrityReport(
                0, 0, 0, 0,
                0, 0, 0, 0,
                List.of()
        );
    }

    private static RoutingMetrics syntheticMetrics(
            int complete,
            int connected) {

        return new RoutingMetrics(
                10,
                10,
                complete,
                connected,
                20 - connected,
                100,
                5
        );
    }

    // =========================================
    // SYNTHETIC TESTS
    // =========================================

    private static void runSyntheticTests() {

        RipUpRerouteEngine engine =
                new RipUpRerouteEngine();

        runTest("Default recovery options", () -> {

            require(
                    engine.options.maximumIterations() == 3

                    && engine.options.maximumAttempts() == 120

                    && engine.options.maximumBlockers() == 3,

                    "Default options mismatch"
            );
        });

        runTest("Invalid attempt limit rejected", () -> {

            expectIllegalArgument(() ->

                    RecoveryOptions.createDefault()
                            .withAttemptLimit(0)
            );
        });

        runTest("Configurable recovery strategy", () -> {

            require(
                    RecoveryOptions.createDefault()

                            .withStrategy(
                                    RecoveryStrategy.BLOCKER_FIRST
                            )

                            .strategy()

                            == RecoveryStrategy.BLOCKER_FIRST,

                    "Strategy configuration failed"
            );
        });

        runTest("Existing connections protected", () -> {

            require(
                    engine.options
                            .protectExistingConnections(),

                    "Connection protection disabled"
            );
        });

        runTest("Complete nets protected", () -> {

            require(
                    engine.options
                            .protectFullyRoutedNets(),

                    "Complete-net protection disabled"
            );
        });

        runTest("Connectivity calculation", () -> {

            require(
                    syntheticMetrics(4, 10)
                            .getConnectivityPercentage()
                            == 50.0,

                    "Incorrect connectivity"
            );
        });

        runTest("Open-net calculation", () -> {

            require(
                    syntheticMetrics(4, 10)
                            .getOpenNetCount()
                            == 6,

                    "Incorrect open-net count"
            );
        });

        runTest("Improving transaction accepted", () -> {

            require(
                    engine.evaluate(
                            syntheticMetrics(4, 10),
                            syntheticMetrics(5, 12),
                            cleanReport(),
                            0,
                            0
                    ) == TransactionStatus.ACCEPTED,

                    "Improvement rejected"
            );
        });

        runTest("Equal transaction rejected", () -> {

            require(
                    engine.evaluate(
                            syntheticMetrics(4, 10),
                            syntheticMetrics(4, 10),
                            cleanReport(),
                            0,
                            0
                    ) == TransactionStatus
                            .REJECTED_NO_IMPROVEMENT,

                    "Non-improving transaction accepted"
            );
        });

        runTest("Connectivity regression rejected", () -> {

            require(
                    engine.evaluate(
                            syntheticMetrics(4, 10),
                            syntheticMetrics(4, 9),
                            cleanReport(),
                            0,
                            0
                    ) == TransactionStatus
                            .REJECTED_NO_IMPROVEMENT,

                    "Connectivity regression accepted"
            );
        });

        runTest("Existing sink loss rejected", () -> {

            require(
                    engine.evaluate(
                            syntheticMetrics(4, 10),
                            syntheticMetrics(5, 12),
                            cleanReport(),
                            1,
                            0
                    ) == TransactionStatus
                            .REJECTED_CONNECTION_LOSS,

                    "Existing sink loss accepted"
            );
        });

        runTest("Complete-net loss rejected", () -> {

            require(
                    engine.evaluate(
                            syntheticMetrics(4, 10),
                            syntheticMetrics(5, 12),
                            cleanReport(),
                            0,
                            1
                    ) == TransactionStatus
                            .REJECTED_CONNECTION_LOSS,

                    "Complete-net loss accepted"
            );
        });

        runTest("Short circuit rejected", () -> {

            IntegrityReport invalid =
                    new IntegrityReport(
                            1, 0, 0, 0,
                            0, 0, 0, 0,
                            List.of("Short circuit")
                    );

            require(
                    engine.evaluate(
                            syntheticMetrics(4, 10),
                            syntheticMetrics(5, 12),
                            invalid,
                            0,
                            0
                    ) == TransactionStatus
                            .REJECTED_VALIDATION,

                    "Invalid routing accepted"
            );
        });

        runTest("Open nets distinguished from integrity", () -> {

            IntegrityReport partial =
                    new IntegrityReport(
                            0, 0, 0, 0,
                            0, 0, 5, 10,
                            List.of()
                    );

            require(
                    partial.isIntegrityValid()

                    && !partial.isFullyConnected()

                    && partial.getStatus()
                            .equals("INCOMPLETE"),

                    "Partial routing classification failed"
            );
        });

        runTest("Pin identity loss detection", () -> {

            require(
                    countLost(
                            Set.of("A", "B"),
                            Set.of("B", "C")
                    ) == 1,

                    "Identity loss not detected"
            );
        });

        runTest("CSV escaping verified", () -> {

            require(
                    row("a,b", "x\"y", 3)

                            .equals(
                                    "\"a,b\",\"x\"\"y\",3\n"
                            ),

                    "CSV escaping failed"
            );
        });
    }

    // =========================================
    // SMALL HARDWARE INTEGRATION TESTS
    // =========================================

    private static void runSmallHardwareTests()
            throws IOException {

        for (String module : List.of(
                "simple_and",
                "half_adder",
                "full_adder",
                "ripple_carry_adder"
        )) {

            YosysDesign design =
                    loadDesign(module);

            DesignRoutingResult original =
                    new MultiLayerRouter()
                            .route(design);

            RoutingState state =
                    RoutingState.from(original);

            runTest(
                    module + " route replay verified",

                    () -> {

                        require(
                                state.getWireOwners()
                                        .equals(
                                                original.getGrid()
                                                        .getWireOwners()
                                        )

                                && state.getMetrics()
                                        .connectedSinks()

                                        == original
                                                .getConnectedSinkCount(),

                                "Routing replay mismatch"
                        );
                    }
            );

            runTest(
                    module + " independent validation",

                    () -> {

                        IntegrityReport report =
                                validateState(state);

                        require(
                                report.isIntegrityValid(),

                                "Validation errors: "
                                + report.errors()
                        );
                    }
            );
        }
    }

    // =========================================
    // TRANSACTION AUDIT
    // =========================================

    private static boolean auditTransactions(
            RecoveryResult result) {

        RoutingMetrics committed =
                result.getBeforeMetrics();

        for (RecoveryTransaction transaction
                : result.getTransactions()) {

            if (!committed.equals(
                    transaction.before())) {

                return false;
            }

            if (transaction.isAccepted()) {

                if (transaction
                        .lostExistingConnections() != 0

                        || transaction
                                .lostFullyRoutedNets() != 0

                        || transaction
                                .getProposedSinkGain() < 0) {

                    return false;
                }

                committed =
                        transaction.proposed();
            }
        }

        return committed.equals(
                result.getAfterMetrics()
        );
    }

    // =========================================
    // ORIGINAL STATE SNAPSHOT
    // =========================================

    private record OriginalSnapshot(
            Map<GridPoint, BitRef> owners,
            Map<BitRef, List<List<GridPoint>>> paths,
            Set<GridPoint> vias,
            Set<GridPoint> obstacles,
            int connected,
            int failed
    ) {
    }

    private static OriginalSnapshot snapshot(
            DesignRoutingResult result) {

        Map<BitRef, List<List<GridPoint>>> paths =
                new HashMap<>();

        for (BitRef bit
                : result.getGrid().getRoutedBits()) {

            paths.put(
                    bit,

                    result.getGrid()
                            .getPathsForNet(bit)
                            .stream()
                            .map(List::copyOf)
                            .toList()
            );
        }

        return new OriginalSnapshot(
                Map.copyOf(
                        result.getGrid()
                                .getWireOwners()
                ),

                Map.copyOf(paths),

                Set.copyOf(
                        result.getGrid()
                                .getViaLocations()
                ),

                Set.copyOf(
                        result.getGrid()
                                .getObstacles()
                ),

                result.getConnectedSinkCount(),

                result.getFailedSinkCount()
        );
    }

    // =========================================
    // MAIN PROGRAM
    // =========================================

    public static void main(String[] args)
            throws IOException {

        passedTests = 0;

        failedTests = 0;

        long start =
                System.nanoTime();

        System.out.println(
                "=========================================="
        );

        System.out.println(
                "SILICONROUTE V14 - RIP-UP AND REROUTE"
        );

        System.out.println(
                "DAY 15 - STEP 4"
        );

        System.out.println(
                "=========================================="
        );

        // =====================================
        // PHASE 1
        // =====================================

        System.out.println(
                "\nPHASE 1: SYNTHETIC RECOVERY TESTS"
        );

        runSyntheticTests();

        // =====================================
        // PHASE 2
        // =====================================

        System.out.println(
                "\nPHASE 2: SMALL HARDWARE INTEGRATION"
        );

        runSmallHardwareTests();

        // =====================================
        // PHASE 3
        // =====================================

        System.out.println(
                "\nPHASE 3: ALU BASELINE PREPARATION"
        );

        YosysDesign alu =
                loadDesign("alu_4bit");

        DesignRoutingResult baseline =
                new MultiLayerRouter()
                        .route(alu);

        OriginalSnapshot baselineSnapshot =
                snapshot(baseline);

        DesignRoutingResult fourLayers =
                routeFourLayers(
                        alu,
                        baseline
                );

        OriginalSnapshot fourLayerSnapshot =
                snapshot(fourLayers);

        PriorityResult baselinePriorities =
                preparePriorities(
                        baseline,
                        "BASELINE_RECOVERY"
                );

        PriorityResult fourLayerPriorities =
                preparePriorities(
                        fourLayers,
                        "FOUR_LAYER_RECOVERY"
                );

        var baselineValidation =
                RoutingValidator.validate(
                        baseline
                );

        var fourLayerValidation =
                RoutingValidator.validate(
                        fourLayers
                );

        // TEST 25

        runTest("ALU baseline reproduced", () -> {

            require(
                    baseline.getRoutedNetCount() == 25

                    && baseline.getConnectedSinkCount()
                            == 80

                    && baseline.getFailedSinkCount()
                            == 165,

                    "Baseline measurement mismatch"
            );
        });

        // TEST 26

        runTest("ALU four-layer results reproduced", () -> {

            require(
                    fourLayers.getRoutedNetCount() == 36

                    && fourLayers.getConnectedSinkCount()
                            == 98

                    && fourLayers.getFailedSinkCount()
                            == 147,

                    "Four-layer measurement mismatch"
            );
        });

        // TEST 27

        runTest("Original short circuits absent", () -> {

            require(
                    baselineValidation
                            .getShortCircuitCount() == 0

                    && fourLayerValidation
                            .getShortCircuitCount() == 0,

                    "Original routing contains shorts"
            );
        });

        // TEST 28

        runTest("Priority plans valid", () -> {

            require(
                    baselinePriorities.isValid()

                    && fourLayerPriorities.isValid(),

                    "Invalid priority plans"
            );
        });

        RoutingState originalState =
                RoutingState.from(fourLayers);

        // TEST 29

        runTest("Four-layer state replay exact", () -> {

            require(
                    originalState.getWireOwners()
                            .equals(
                                    fourLayers.getGrid()
                                            .getWireOwners()
                            ),

                    "Wire replay mismatch"
            );
        });

        // TEST 30

        runTest("Copy-on-write isolation verified", () -> {

            RoutingState copy =
                    originalState.copy();

            BitRef bit =
                    copy.grid.getRoutedBits()
                            .iterator()
                            .next();

            Map<GridPoint, BitRef> before =
                    originalState.getWireOwners();

            copy.removeWires(bit);

            require(
                    originalState.getWireOwners()
                            .equals(before)

                    && !copy.getWireOwners()
                            .equals(before),

                    "Copy isolation failed"
            );
        });

        // TEST 31

        runTest("Missing-wire fault detected", () -> {

            RoutingState faulty =
                    originalState.copy();

            faulty.grid.clearRouting();

            IntegrityReport report =
                    validateState(faulty);

            require(
                    !report.isIntegrityValid()

                    && report.ownershipErrors() > 0,

                    "Missing-wire fault not detected"
            );
        });

        // TEST 32

        runTest("Fault injection preserves original", () -> {

            require(
                    originalState.getWireOwners()
                            .equals(
                                    fourLayers.getGrid()
                                            .getWireOwners()
                            )

                    && validateState(originalState)
                            .isIntegrityValid(),

                    "Original state modified"
            );
        });

        // =====================================
        // PHASE 4
        // =====================================

        System.out.println(
                "\nPHASE 4: TWO-LAYER RECOVERY"
        );

        RipUpRerouteEngine engine =
                new RipUpRerouteEngine();

        RecoveryResult baselineResult =
                engine.optimize(
                        baseline,
                        baselinePriorities
                );

        baselineResult.displaySummary();

        // =====================================
        // PHASE 5
        // =====================================

        System.out.println(
                "\nPHASE 5: FOUR-LAYER RECOVERY"
        );

        RecoveryResult fourLayerResult =
                engine.optimize(
                        fourLayers,
                        fourLayerPriorities
                );

        fourLayerResult.displaySummary();

        // =====================================
        // PHASE 6
        // =====================================

        System.out.println(
                "\nPHASE 6: RECOVERY INTEGRATION TESTS"
        );

        // TEST 33

        runTest("Baseline final integrity valid", () -> {

            require(
                    baselineResult.isValid(),

                    baselineResult
                            .getValidation()
                            .errors()
                            .toString()
            );
        });

        // TEST 34

        runTest("Four-layer final integrity valid", () -> {

            require(
                    fourLayerResult.isValid(),

                    fourLayerResult
                            .getValidation()
                            .errors()
                            .toString()
            );
        });

        // TEST 35

        runTest("Baseline connectivity non-decreasing", () -> {

            require(
                    baselineResult
                            .getRecoveredSinkCount() >= 0,

                    "Baseline connectivity regression"
            );
        });

        // TEST 36

        runTest("Four-layer connectivity non-decreasing", () -> {

            require(
                    fourLayerResult
                            .getRecoveredSinkCount() >= 0,

                    "Four-layer connectivity regression"
            );
        });

        // TEST 37

        runTest("Baseline existing sinks preserved", () -> {

            require(
                    baselineResult.getFinalState()
                            .getConnectedPins()

                            .containsAll(
                                    baselineResult
                                            .getInitialState()
                                            .getConnectedPins()
                            ),

                    "Baseline existing sinks lost"
            );
        });

        // TEST 38

        runTest("Four-layer existing sinks preserved", () -> {

            require(
                    fourLayerResult.getFinalState()
                            .getConnectedPins()

                            .containsAll(
                                    fourLayerResult
                                            .getInitialState()
                                            .getConnectedPins()
                            ),

                    "Four-layer existing sinks lost"
            );
        });

        // TEST 39

        runTest("Baseline complete nets preserved", () -> {

            require(
                    baselineResult.getFinalState()
                            .getFullyRoutedBits()

                            .containsAll(
                                    baselineResult
                                            .getInitialState()
                                            .getFullyRoutedBits()
                            ),

                    "Baseline complete nets lost"
            );
        });

        // TEST 40

        runTest("Four-layer complete nets preserved", () -> {

            require(
                    fourLayerResult.getFinalState()
                            .getFullyRoutedBits()

                            .containsAll(
                                    fourLayerResult
                                            .getInitialState()
                                            .getFullyRoutedBits()
                            ),

                    "Four-layer complete nets lost"
            );
        });

        // TEST 41

        runTest("Baseline transaction chain verified", () -> {

            require(
                    auditTransactions(baselineResult),

                    "Baseline transaction chain invalid"
            );
        });

        // TEST 42

        runTest("Four-layer transaction chain verified", () -> {

            require(
                    auditTransactions(fourLayerResult),

                    "Four-layer transaction chain invalid"
            );
        });

        // TEST 43

        runTest("Attempt budgets respected", () -> {

            require(
                    baselineResult.getAttemptCount()
                            <= engine.options.maximumAttempts()

                    && fourLayerResult.getAttemptCount()
                            <= engine.options.maximumAttempts(),

                    "Attempt budget exceeded"
            );
        });

        // TEST 44

        runTest("Blocker selection limits respected", () -> {

            for (RecoveryResult result : List.of(
                    baselineResult,
                    fourLayerResult
            )) {

                for (RecoveryTransaction transaction
                        : result.getTransactions()) {

                    require(
                            transaction.blockers().size()

                                    <= engine.options
                                            .maximumBlockers(),

                            "Blocker limit exceeded"
                    );
                }
            }
        });

        // TEST 45

        runTest("Transaction accounting verified", () -> {

            for (RecoveryResult result : List.of(
                    baselineResult,
                    fourLayerResult
            )) {

                require(
                        result.getAcceptedCount()

                                + result.getRollbackCount()

                                == result.getAttemptCount(),

                        "Transaction accounting mismatch"
                );
            }
        });

        // TEST 46

        runTest("Recovered sink accounting verified", () -> {

            for (RecoveryResult result : List.of(
                    baselineResult,
                    fourLayerResult
            )) {

                int recovered =
                        result.getTransactions()
                                .stream()

                                .mapToInt(
                                        RecoveryTransaction
                                                ::getCommittedSinkGain
                                )

                                .sum();

                require(
                        recovered
                                == result.getRecoveredSinkCount(),

                        "Recovered sink accounting mismatch"
                );
            }
        });

        // TEST 47

        runTest("ALU hardware inventory preserved", () -> {

            for (RecoveryResult result : List.of(
                    baselineResult,
                    fourLayerResult
            )) {

                PhysicalNetlist netlist =
                        result.getFinalState()
                                .getNetlist();

                require(
                        netlist.getGateCount() == 119

                        && netlist.getNetCount() == 130

                        && netlist.getPinCount() == 375

                        && result.getAfterMetrics()
                                .getTotalSinks() == 245,

                        "Hardware inventory changed"
                );
            }
        });

        // TEST 48

        runTest("Zero short circuits after recovery", () -> {

            require(
                    baselineResult.getValidation()
                            .shortCircuits() == 0

                    && fourLayerResult.getValidation()
                            .shortCircuits() == 0,

                    "Recovery introduced short circuits"
            );
        });

        // TEST 49

        runTest("Original baseline routing preserved", () -> {

            require(
                    baselineSnapshot.equals(
                            snapshot(baseline)
                    ),

                    "Original baseline modified"
            );
        });

        // TEST 50

        runTest("Original four-layer routing preserved", () -> {

            require(
                    fourLayerSnapshot.equals(
                            snapshot(fourLayers)
                    ),

                    "Original four-layer routing modified"
            );
        });

        // TEST 51

        runTest("Open-net counts independently verified", () -> {

            for (RecoveryResult result : List.of(
                    baselineResult,
                    fourLayerResult
            )) {

                require(
                        result.getValidation().openNets()

                                == result.getAfterMetrics()
                                        .getOpenNetCount()

                        && result.getValidation()
                                .disconnectedSinks()

                                == result.getAfterMetrics()
                                        .failedSinks(),

                        "Open-net accounting mismatch"
                );
            }
        });

        // TEST 52

        runTest("Recovery iteration limits respected", () -> {

            require(
                    baselineResult.getIterations().size()

                            <= engine.options
                                    .maximumIterations() + 1

                    && fourLayerResult.getIterations().size()

                            <= engine.options
                                    .maximumIterations() + 1,

                    "Iteration limit exceeded"
            );
        });

        // =====================================
        // PHASE 7: REPORT EXPORT
        // =====================================

        System.out.println(
                "\nPHASE 7: RECOVERY REPORT EXPORT"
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
                        "combined_recovery_benchmark.csv",

                        createCombinedCSV(
                                List.of(
                                        baselineResult,
                                        fourLayerResult
                                )
                        )
                )
        );

        // TEST 53

        runTest("Eleven recovery reports exported", () -> {

            require(
                    exported.size() == 11,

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

        // TEST 54

        runTest("Previous report folders preserved", () -> {

            for (String folder : List.of(
                    "routing_reports",
                    "validation_reports",
                    "routing_images",
                    "benchmark_reports",
                    "conflict_reports",
                    "congestion_history_reports",
                    "priority_reports"
            )) {

                require(
                        Files.isDirectory(
                                EDA_DIRECTORY.resolve(
                                        folder
                                )
                        ),

                        "Missing folder: " + folder
                );
            }
        });

        // =====================================
        // FINAL BENCHMARK
        // =====================================

        System.out.println(
                "\n=========================================="
        );

        System.out.println(
                "ALU RECOVERY BENCHMARK"
        );

        System.out.println(
                "=========================================="
        );

        System.out.printf(
                Locale.US,

                "%-25s %12s %12s%n",

                "Metric",
                "Two Layers",
                "Four Layers"
        );

        printComparison(
                "Recovered sinks",
                baselineResult.getRecoveredSinkCount(),
                fourLayerResult.getRecoveredSinkCount()
        );

        printComparison(
                "Recovered nets",
                baselineResult.getRecoveredNetCount(),
                fourLayerResult.getRecoveredNetCount()
        );

        printComparison(
                "Accepted transactions",
                baselineResult.getAcceptedCount(),
                fourLayerResult.getAcceptedCount()
        );

        printComparison(
                "Rolled back transactions",
                baselineResult.getRollbackCount(),
                fourLayerResult.getRollbackCount()
        );

        printComparison(
                "Remaining open nets",

                baselineResult.getAfterMetrics()
                        .getOpenNetCount(),

                fourLayerResult.getAfterMetrics()
                        .getOpenNetCount()
        );

        System.out.printf(
                Locale.US,

                "%-25s %11.2f%% %11.2f%%%n",

                "Before connectivity",

                baselineResult.getBeforeMetrics()
                        .getConnectivityPercentage(),

                fourLayerResult.getBeforeMetrics()
                        .getConnectivityPercentage()
        );

        System.out.printf(
                Locale.US,

                "%-25s %11.2f%% %11.2f%%%n",

                "After connectivity",

                baselineResult.getAfterMetrics()
                        .getConnectivityPercentage(),

                fourLayerResult.getAfterMetrics()
                        .getConnectivityPercentage()
        );

        System.out.printf(
                Locale.US,

                "%-25s %12.4f %12.4f%n",

                "Connectivity gain (pp)",

                baselineResult.getConnectivityGain(),

                fourLayerResult.getConnectivityGain()
        );

        // =====================================
        // FINAL TEST REPORT
        // =====================================

        System.out.println(
                "\n=========================================="
        );

        System.out.println(
                "FINAL RIP-UP AND REROUTE TEST REPORT"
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
                "\nRecovery reports exported: "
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
                    "\nALL 54 RIP-UP AND REROUTE TESTS PASSED!"
            );

            System.out.println(
                    "TRANSACTIONAL RIP-UP: VERIFIED"
            );

            System.out.println(
                    "COPY-ON-WRITE ROLLBACK: VERIFIED"
            );

            System.out.println(
                    "BLOCKER REROUTING: IMPLEMENTED"
            );

            System.out.println(
                    "EXISTING CONNECTION PROTECTION: VERIFIED"
            );

            System.out.println(
                    "ADAPTIVE RECOVERY: VERIFIED"
            );

            System.out.println(
                    "INDEPENDENT INTEGRITY VALIDATION: PASSED"
            );

            System.out.println(
                    "ZERO SHORT CIRCUITS: VERIFIED"
            );

            System.out.println(
                    "PREVIOUS ROUTING STATE: PRESERVED"
            );

            System.out.println(
                    "11 RECOVERY REPORTS: EXPORTED"
            );

            System.out.println(
                    "FOUR-LAYER CONNECTIVITY IMPROVED: "

                    + fourLayerResult.hasImprovement()
            );

            System.out.println(
                    "FULL ROUTING COMPLETION: "

                    + fourLayerResult
                            .getValidation()
                            .isFullyConnected()
            );

            System.out.println(
                    "\nDAY 15 STEP 4 COMPLETE!"
            );

            System.out.println(
                    "NEXT: AdaptiveRoutingOptimizer.java"
            );

        } else {

            System.out.println(
                    "\nRECOVERY ENGINE TEST FAILURES"
            );

            throw new AssertionError(
                    "Rip-up and reroute verification failed"
            );
        }

        System.out.println(
                "=========================================="
        );
    }

    private static void printComparison(
            String label,
            long first,
            long second) {

        System.out.printf(
                Locale.US,

                "%-25s %12d %12d%n",

                label,
                first,
                second
        );
    }
}