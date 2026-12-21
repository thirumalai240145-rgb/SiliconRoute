package com.siliconroute.placementopt;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import com.siliconroute.eda.YosysDesign;
import com.siliconroute.eda.YosysNetlistImporter;
import com.siliconroute.eda.YosysCell.BitRef;

import com.siliconroute.floorplan.RealGatePlacer.PlacedGate;

import com.siliconroute.realrouting.RoutingConfig;
import com.siliconroute.realrouting.RoutingGrid;
import com.siliconroute.realrouting.RoutingNet;
import com.siliconroute.realrouting.RoutingPin;
import com.siliconroute.realrouting.RoutingPin.GridPoint;
import com.siliconroute.realrouting.RoutingPin.PinKey;

import com.siliconroute.realrouting.PhysicalNetlistBuilder;
import com.siliconroute.realrouting.PhysicalNetlistBuilder.PhysicalNetlist;

import com.siliconroute.realrouting.MultiLayerRouter.DesignRoutingResult;

import com.siliconroute.optimization.RoutingConflictAnalyzer;
import com.siliconroute.optimization.RoutingConflictAnalyzer.ConflictReport;

import com.siliconroute.optimization.CongestionHistory;

import com.siliconroute.optimization.NetPriorityOptimizer;
import com.siliconroute.optimization.NetPriorityOptimizer.PriorityResult;

import com.siliconroute.optimization.RipUpRerouteEngine;
import com.siliconroute.optimization.RipUpRerouteEngine.RecoveryResult;
import com.siliconroute.optimization.RipUpRerouteEngine.RoutingState;
import com.siliconroute.optimization.RipUpRerouteEngine.RoutingMetrics;

import com.siliconroute.optimization.NegotiatedCongestionRouter;
import com.siliconroute.optimization.NegotiatedCongestionRouter.Layout;
import com.siliconroute.optimization.NegotiatedCongestionRouter.NetPlan;
import com.siliconroute.optimization.NegotiatedCongestionRouter.Validation;

import com.siliconroute.placementopt.PlacementCostModel.CostResult;
import com.siliconroute.placementopt.PlacementRoutingBridge.RoutingRun;

public final class PlacementOptimizationEngine {

    public static final String VERSION = "V15";

    private static final Path EDA_DIRECTORY = Path.of(
            System.getProperty("user.home"),
            "Documents",
            "SiliconRoute_EDA"
    );

    private static final Path OUTPUT_DIRECTORY =
            EDA_DIRECTORY.resolve(
                    "joint_optimization_reports"
            );

    private static final int HISTORICAL_CONNECTED = 113;

    private static final int HISTORICAL_COMPLETE_NETS = 39;

    private static final int ALU_TOTAL_SINKS = 245;

    private static final double HISTORICAL_CONNECTIVITY =
            113.0 / 245.0 * 100.0;

    private static int passedTests = 0;

    // ==================================================
    // PLACEMENT CANDIDATE
    // ==================================================

    public record Candidate(
            String name,
            List<PlacedGate> placement,
            CostResult placementCost
    ) {

        public Candidate {

            Objects.requireNonNull(name);

            Objects.requireNonNull(placementCost);

            placement = List.copyOf(placement);

            if (!placementCost.isLegal()) {

                throw new IllegalArgumentException(
                        "Illegal placement candidate"
                );
            }
        }
    }

    // ==================================================
    // COMPLETE CANDIDATE BENCHMARK
    // ==================================================

    public record CandidateRun(
            Candidate candidate,
            PhysicalNetlist netlist,
            RoutingRun standardRouting,
            RoutingMetrics recoveredMetrics,
            boolean recoveryValid,
            NegotiatedCongestionRouter.Result negotiation,
            Validation independentValidation,
            double elapsedMilliseconds
    ) {

        public Layout finalLayout() {

            return negotiation.best();
        }

        public RoutingMetrics finalMetrics() {

            return finalLayout().getMetrics();
        }

        public double connectivity() {

            return finalMetrics()
                    .getConnectivityPercentage();
        }

        public boolean isValid() {

            return netlist.isReadyForRouting()

                    && standardRouting.isIntegrityValid()

                    && recoveryValid

                    && negotiation.validation().isValid()

                    && independentValidation.isValid();
        }

        public long totalSearches() {

            return negotiation.rounds()
                    .stream()
                    .mapToLong(
                            NegotiatedCongestionRouter
                            .RoundResult::searches
                    )
                    .sum();
        }

        public long expandedNodes() {

            return negotiation.rounds()
                    .stream()
                    .mapToLong(
                            NegotiatedCongestionRouter
                            .RoundResult::expandedNodes
                    )
                    .sum();
        }
    }

    // ==================================================
    // IMMUTABLE OPTIMIZATION RESULT
    // ==================================================

    public record Result(
            List<CandidateRun> runs,
            CandidateRun control,
            CandidateRun selected,
            Set<PinKey> gainedSinks,
            Set<PinKey> lostSinks,
            double elapsedMilliseconds
    ) {

        public Result {

            runs = List.copyOf(runs);

            gainedSinks =
                    Set.copyOf(gainedSinks);

            lostSinks =
                    Set.copyOf(lostSinks);
        }

        public int connectedSinkGain() {

            return selected.finalMetrics()
                    .connectedSinks()

                    - control.finalMetrics()
                    .connectedSinks();
        }

        public double connectivityGain() {

            return selected.connectivity()

                    - control.connectivity();
        }

        public double gainAgainstV14() {

            return selected.connectivity()

                    - HISTORICAL_CONNECTIVITY;
        }

        public boolean historicalThresholdMet() {

            return selected.finalMetrics()
                    .connectedSinks()
                    >= HISTORICAL_CONNECTED

                    && selected.finalMetrics()
                            .fullyRoutedNets()
                    >= HISTORICAL_COMPLETE_NETS;
        }

        public boolean historicalControlReproduced() {

            return control.finalMetrics()
                    .connectedSinks()
                    == HISTORICAL_CONNECTED

                    && control.finalMetrics()
                            .fullyRoutedNets()
                    == HISTORICAL_COMPLETE_NETS;
        }

        public String assessment() {

            if (!historicalThresholdMet()) {

                return "BELOW_HISTORICAL_V14_REFERENCE";
            }

            if (selected.finalMetrics()
                    .connectedSinks()
                    > HISTORICAL_CONNECTED) {

                return "V14_CONNECTIVITY_EXCEEDED";
            }

            if (selected.finalMetrics()
                    .fullyRoutedNets()
                    > HISTORICAL_COMPLETE_NETS) {

                return "V14_NET_COMPLETION_IMPROVED";
            }

            return "V14_REFERENCE_MATCHED";
        }
    }

    // ==================================================
    // PLACEMENT INDEX
    // ==================================================

    private static Map<String, PlacedGate> index(
            List<PlacedGate> placement
    ) {

        Map<String, PlacedGate> result =
                new LinkedHashMap<>();

        for (PlacedGate gate : placement) {

            if (result.putIfAbsent(
                    gate.instanceName(),
                    gate
            ) != null) {

                throw new IllegalArgumentException(
                        "Duplicate gate: "
                        + gate.instanceName()
                );
            }
        }

        return result;
    }

    private static boolean samePlacement(
            List<PlacedGate> first,
            List<PlacedGate> second
    ) {

        return index(first).equals(
                index(second)
        );
    }

    private static boolean duplicateCandidate(
            List<Candidate> candidates,
            List<PlacedGate> placement
    ) {

        return candidates.stream()
                .anyMatch(candidate ->
                        samePlacement(
                                candidate.placement(),
                                placement
                        )
                );
    }

    // ==================================================
    // GENERATE PLACEMENT CANDIDATES
    // ==================================================

    public List<Candidate> createCandidates(
            PlacementCostModel model,
            PlacementCongestionAnalyzer.Result analysis,
            List<PlacedGate> original,
            List<PlacedGate> optimized
    ) {

        List<Candidate> candidates =
                new ArrayList<>();

        candidates.add(
                new Candidate(
                        "ORIGINAL_PLACEMENT",
                        original,
                        model.evaluate(original)
                )
        );

        candidates.add(
                new Candidate(
                        "OPTIMIZED_PLACEMENT",
                        optimized,
                        model.evaluate(optimized)
                )
        );

        // ==============================================
        // ALTERNATIVE RELOCATION AND SWAP SEARCH
        // ==============================================

        CongestionAwareGatePlacer.Options options =
                new CongestionAwareGatePlacer.Options(
                        2,
                        30,
                        4,
                        8,
                        720,
                        2,
                        0.00000001
                );

        CongestionAwareGatePlacer.Result alternative =
                new CongestionAwareGatePlacer()
                        .optimize(
                                model,
                                analysis,
                                options
                        );

        if (!duplicateCandidate(
                candidates,
                alternative.optimizedPlacement()
        )) {

            candidates.add(
                    new Candidate(
                            "ALTERNATIVE_SEARCH",
                            alternative.optimizedPlacement(),
                            alternative.optimizedCost()
                    )
            );
        }

        // ==============================================
        // OPTIONAL HYBRID CANDIDATE
        // ==============================================

        if (candidates.size() < 3) {

            Map<String, PlacedGate> optimizedIndex =
                    index(optimized);

            List<PlacementLegalizer.Request> requests =
                    new ArrayList<>();

            int changed = 0;

            for (PlacedGate gate : original) {

                PlacedGate moved =
                        optimizedIndex.get(
                                gate.instanceName()
                        );

                boolean different =
                        gate.x() != moved.x()

                        || gate.y() != moved.y()

                        || gate.rowIndex()
                        != moved.rowIndex();

                PlacedGate chosen = gate;

                if (different) {

                    if (changed % 2 == 0) {

                        chosen = moved;
                    }

                    changed++;
                }

                requests.add(
                        new PlacementLegalizer.Request(
                                chosen.instanceName(),
                                chosen.x(),
                                chosen.y(),
                                chosen.rowIndex()
                        )
                );
            }

            PlacementLegalizer.Result hybrid =
                    new PlacementLegalizer()
                            .legalize(
                                    model,
                                    requests,
                                    original
                            );

            if (hybrid.isLegal()

                    && !duplicateCandidate(
                            candidates,
                            hybrid.legalizedPlacement()
                    )) {

                candidates.add(
                        new Candidate(
                                "HYBRID_LEGALIZED",
                                hybrid.legalizedPlacement(),
                                hybrid.finalCost()
                        )
                );
            }
        }

        return List.copyOf(candidates);
    }

    // ==================================================
    // COMPLETE ROUTING OPTIMIZATION PIPELINE
    // ==================================================

    public CandidateRun evaluateCandidate(
            YosysDesign design,
            PhysicalNetlist reference,
            Candidate candidate
    ) {

        long start = System.nanoTime();

        System.out.println(
                "\n=========================================="
        );

        System.out.println(
                "EVALUATING: " + candidate.name()
        );

        System.out.println(
                "=========================================="
        );

        // ==============================================
        // STAGE 1: REBUILD PHYSICAL CONNECTIVITY
        // ==============================================

        PlacementRoutingBridge bridge =
                new PlacementRoutingBridge();

        PhysicalNetlist netlist =
                bridge.rebuild(
                        design,
                        reference,
                        candidate.placement()
                );

        System.out.println(
                "Physical gates: "
                + netlist.getGateCount()
        );

        System.out.println(
                "Physical pins: "
                + netlist.getPinCount()
        );

        System.out.println(
                "HPWL: "
                + netlist.getTotalHPWL()
        );

        // ==============================================
        // STAGE 2: STANDARD MULTILAYER ROUTING
        // ==============================================

        RoutingRun standard =
                bridge.route(
                        candidate.name(),
                        netlist,
                        PlacementRoutingBridge.routingOptions()
                );

        if (!standard.isIntegrityValid()) {

            throw new IllegalStateException(
                    "Standard routing integrity failure"
            );
        }

        DesignRoutingResult standardResult =
                standard.routing();

        System.out.printf(
                Locale.US,
                "Standard connectivity: %.4f%%%n",
                standard.connectivity()
        );

        // ==============================================
        // STAGE 3: FRESH CONFLICT ANALYSIS
        // ==============================================

        ConflictReport conflicts =
                RoutingConflictAnalyzer.analyze(
                        standardResult
                );

        CongestionHistory history =
                new CongestionHistory(
                        netlist.getModuleName(),
                        netlist.getConfig()
                );

        history.recordRouting(
                "FOUR_LAYER_RECOVERY",
                standardResult,
                conflicts
        );

        // ==============================================
        // STAGE 4: NET PRIORITY OPTIMIZATION
        // ==============================================

        PriorityResult priorities =
                new NetPriorityOptimizer()
                        .optimize(
                                standardResult,
                                conflicts,
                                history
                        );

        if (!priorities.isValid()) {

            throw new IllegalStateException(
                    "Invalid routing priorities"
            );
        }

        // ==============================================
        // STAGE 5: RIP-UP AND REROUTE
        // ==============================================

        RecoveryResult recovery =
                new RipUpRerouteEngine()
                        .optimize(
                                standardResult,
                                priorities
                        );

        RoutingState recoveredState =
                recovery.getFinalState();

        boolean recoveryValid =
                RipUpRerouteEngine.validateState(
                        recoveredState
                ).isIntegrityValid();

        if (!recoveryValid) {

            throw new IllegalStateException(
                    "Recovered layout is invalid"
            );
        }

        Layout seed =
                Layout.from(recoveredState);

        if (!NegotiatedCongestionRouter
                .validate(seed).isValid()) {

            throw new IllegalStateException(
                    "Negotiated routing seed is invalid"
            );
        }

        RoutingMetrics recoveredMetrics =
                seed.getMetrics();

        System.out.printf(
                Locale.US,
                "Recovered connectivity: %.4f%%%n",
                recoveredMetrics
                        .getConnectivityPercentage()
        );

        // ==============================================
        // STAGE 6: PREPARE FRESH CONGESTION HISTORY
        // ==============================================

        Map<GridPoint, Integer> historicalCosts =
                new HashMap<>();

        for (var node : history.getNodeHistory()) {

            int penalty =
                    (int) Math.min(
                            30,
                            Math.round(
                                    Math.max(
                                            0.0,
                                            node.adaptivePenalty()
                                    ) / 10.0
                            )
                    );

            historicalCosts.put(
                    node.location(),
                    penalty
            );
        }

        Map<BitRef, Double> historicalPriority =
                new HashMap<>();

        for (var priority :
                priorities.getPriorities()) {

            historicalPriority.put(
                    priority.bit(),
                    priority.priorityScore()
            );
        }

        // ==============================================
        // STAGE 7: SIX-ROUND NEGOTIATED ROUTING
        // ==============================================

        NegotiatedCongestionRouter router =
                new NegotiatedCongestionRouter(
                        NegotiatedCongestionRouter
                                .Options.createDefault()
                );

        NegotiatedCongestionRouter.Result negotiation =
                router.optimize(
                        seed,
                        historicalCosts,
                        historicalPriority
                );

        // ==============================================
        // STAGE 8: INDEPENDENT FINAL VALIDATION
        // ==============================================

        Validation validation =
                NegotiatedCongestionRouter.validate(
                        negotiation.best()
                );

        CandidateRun result =
                new CandidateRun(
                        candidate,
                        netlist,
                        standard,
                        recoveredMetrics,
                        recoveryValid,
                        negotiation,
                        validation,
                        elapsed(start)
                );

        System.out.printf(
                Locale.US,
                "Final negotiated connectivity: %.4f%%%n",
                result.connectivity()
        );

        System.out.println(
                "Fully routed nets: "
                + result.finalMetrics()
                        .fullyRoutedNets()
        );

        System.out.println(
                "Remaining open nets: "
                + result.finalMetrics()
                        .getOpenNetCount()
        );

        System.out.println(
                "Independent validation: "
                + (result.isValid()
                        ? "PASSED"
                        : "FAILED")
        );

        return result;
    }

    // ==================================================
    // REGRESSION-PROTECTION POLICY
    // ==================================================

    public static boolean eligible(
            CandidateRun candidate,
            CandidateRun control
    ) {

        return candidate.isValid()

                && candidate.finalMetrics()
                        .connectedSinks()
                >= control.finalMetrics()
                        .connectedSinks()

                && candidate.finalMetrics()
                        .fullyRoutedNets()
                >= control.finalMetrics()
                        .fullyRoutedNets();
    }

    // ==================================================
    // MULTI-OBJECTIVE CANDIDATE COMPARISON
    // ==================================================

    public static boolean better(
            CandidateRun candidate,
            CandidateRun current
    ) {

        RoutingMetrics a =
                candidate.finalMetrics();

        RoutingMetrics b =
                current.finalMetrics();

        // Priority 1: connected sinks.

        if (a.connectedSinks()
                != b.connectedSinks()) {

            return a.connectedSinks()
                    > b.connectedSinks();
        }

        // Priority 2: fully routed nets.

        if (a.fullyRoutedNets()
                != b.fullyRoutedNets()) {

            return a.fullyRoutedNets()
                    > b.fullyRoutedNets();
        }

        // Priority 3: wire length.

        if (a.wireLength()
                != b.wireLength()) {

            return a.wireLength()
                    < b.wireLength();
        }

        // Priority 4: vias.

        if (a.viaCount()
                != b.viaCount()) {

            return a.viaCount()
                    < b.viaCount();
        }

        // Priority 5: placement cost.

        return candidate.candidate()
                .placementCost()
                .totalCost()

                < current.candidate()
                        .placementCost()
                        .totalCost();
    }

    // ==================================================
    // AUTOMATIC BEST-RESULT SELECTION
    // ==================================================

    public static CandidateRun selectBest(
            List<CandidateRun> runs
    ) {

        if (runs.isEmpty()) {

            throw new IllegalArgumentException(
                    "No candidate results"
            );
        }

        CandidateRun control =
                runs.get(0);

        if (!control.isValid()) {

            throw new IllegalStateException(
                    "Control layout is invalid"
            );
        }

        CandidateRun best = control;

        for (CandidateRun candidate : runs) {

            if (eligible(
                    candidate,
                    control
            ) && better(
                    candidate,
                    best
            )) {

                best = candidate;
            }
        }

        return best;
    }

    // ==================================================
    // JOINT PLACEMENT AND ROUTING OPTIMIZATION
    // ==================================================

    public Result optimize(
            YosysDesign design,
            PhysicalNetlist reference,
            List<Candidate> candidates
    ) {

        long start = System.nanoTime();

        if (candidates.isEmpty()

                || !candidates.get(0).name()
                        .equals("ORIGINAL_PLACEMENT")

                || !samePlacement(
                        candidates.get(0).placement(),
                        reference.getPlacedGates()
                )) {

            throw new IllegalArgumentException(
                    "First candidate must be "
                    + "the original control placement"
            );
        }

        List<CandidateRun> runs =
                new ArrayList<>();

        for (Candidate candidate : candidates) {

            CandidateRun run =
                    evaluateCandidate(
                            design,
                            reference,
                            candidate
                    );

            runs.add(run);
        }

        CandidateRun control =
                runs.get(0);

        CandidateRun selected =
                selectBest(runs);

        Set<PinKey> gained =
                new HashSet<>(
                        selected.finalLayout()
                                .getConnectedPins()
                );

        gained.removeAll(
                control.finalLayout()
                        .getConnectedPins()
        );

        Set<PinKey> lost =
                new HashSet<>(
                        control.finalLayout()
                                .getConnectedPins()
                );

        lost.removeAll(
                selected.finalLayout()
                        .getConnectedPins()
        );

        return new Result(
                runs,
                control,
                selected,
                gained,
                lost,
                elapsed(start)
        );
    }

    // ==================================================
    // CONVERGENCE VALIDATION
    // ==================================================

    private static boolean validConvergence(
            CandidateRun run
    ) {

        int previous =
                run.recoveredMetrics()
                        .connectedSinks();

        for (var round :
                run.negotiation().rounds()) {

            if (round.bestConnected() < previous) {

                return false;
            }

            if (round.bestConnected()
                    > run.finalMetrics()
                            .getTotalSinks()) {

                return false;
            }

            previous =
                    round.bestConnected();
        }

        return previous
                == run.finalMetrics()
                        .connectedSinks();
    }

    // ==================================================
    // PHYSICAL PIN IDENTITY VALIDATION
    // ==================================================

    private static boolean samePins(
            PhysicalNetlist original,
            PhysicalNetlist other
    ) {

        if (!original.getPinIndex()
                .keySet().equals(
                        other.getPinIndex().keySet()
                )) {

            return false;
        }

        for (PinKey key :
                original.getPinIndex().keySet()) {

            RoutingPin a =
                    original.getPinIndex().get(key);

            RoutingPin b =
                    other.getPinIndex().get(key);

            if (!a.getBit().equals(b.getBit())

                    || a.isSink() != b.isSink()

                    || a.isExternal() != b.isExternal()) {

                return false;
            }

            if (a.isExternal()

                    && !a.getLocation().equals(
                            b.getLocation()
                    )) {

                return false;
            }
        }

        return true;
    }

    // ==================================================
    // LOAD PREVIOUS STEP 5 BENCHMARK
    // ==================================================

    private static boolean matchesPreviousBenchmark(
            Path file,
            CandidateRun run
    ) throws IOException {

        List<String> lines =
                Files.readAllLines(
                        file,
                        StandardCharsets.UTF_8
                );

        if (lines.isEmpty()) {

            return false;
        }

        List<String> header =
                Arrays.asList(
                        lines.get(0).split(",", -1)
                );

        int connectedIndex =
                header.indexOf(
                        "Connected_Sinks"
                );

        int completeIndex =
                header.indexOf(
                        "Fully_Routed_Nets"
                );

        int failedIndex =
                header.indexOf(
                        "Failed_Sinks"
                );

        if (connectedIndex < 0

                || completeIndex < 0

                || failedIndex < 0) {

            return false;
        }

        for (int i = 1;
                i < lines.size();
                i++) {

            String[] values =
                    lines.get(i).split(",", -1);

            if (!values[0].equals(
                    run.candidate().name()
            )) {

                continue;
            }

            RoutingMetrics metrics =
                    run.standardRouting().metrics();

            return Integer.parseInt(
                    values[connectedIndex]
            ) == metrics.connectedSinks()

                    && Integer.parseInt(
                            values[completeIndex]
                    ) == metrics.fullyRoutedNets()

                    && Integer.parseInt(
                            values[failedIndex]
                    ) == metrics.failedSinks();
        }

        return false;
    }

    // ==================================================
    // GENERAL UTILITIES
    // ==================================================

    private static double elapsed(
            long start
    ) {

        return (System.nanoTime() - start)
                / 1_000_000.0;
    }

    private static Map<PinKey, GridPoint> pinSnapshot(
            PhysicalNetlist netlist
    ) {

        Map<PinKey, GridPoint> result =
                new HashMap<>();

        for (RoutingPin pin :
                netlist.getPins()) {

            result.put(
                    pin.getKey(),
                    pin.getLocation()
            );
        }

        return Map.copyOf(result);
    }

    // ==================================================
    // FINAL SUMMARY REPORT
    // ==================================================

    public String createReport(
            Result result
    ) {

        StringBuilder output =
                new StringBuilder();

        CandidateRun control =
                result.control();

        CandidateRun selected =
                result.selected();

        RoutingMetrics metrics =
                selected.finalMetrics();

        output.append(
                "==========================================\n"
        );

        output.append(
                "SILICONROUTE V15 - "
                + "JOINT PLACEMENT ROUTING OPTIMIZATION\n"
        );

        output.append(
                "==========================================\n\n"
        );

        output.append(
                "Module: "
        ).append(
                selected.netlist().getModuleName()
        ).append('\n');

        output.append(
                "Candidates evaluated: "
        ).append(
                result.runs().size()
        ).append('\n');

        output.append(
                "Selected placement: "
        ).append(
                selected.candidate().name()
        ).append('\n');

        output.append(
                "Selected negotiation strategy: "
        ).append(
                selected.negotiation()
                        .selectedStrategy()
        ).append('\n');

        output.append(
                "\nHISTORICAL V14 REFERENCE\n"
        );

        output.append(
                "------------------------------------------\n"
        );

        output.append(
                "Connected sinks: 113 / 245\n"
        );

        output.append(
                "Fully routed nets: 39 / 130\n"
        );

        output.append(
                "Connectivity: 46.1224%\n"
        );

        output.append(
                "Control reproduction: "
        ).append(
                result.historicalControlReproduced()
                        ? "MATCHED"
                        : "DIFFERENT"
        ).append('\n');

        output.append(
                "\nCANDIDATE BENCHMARK RESULTS\n"
        );

        output.append(
                "------------------------------------------\n"
        );

        output.append(
                String.format(
                        Locale.US,
                        "%-25s %10s %10s %10s %8s%n",
                        "Candidate",
                        "Standard",
                        "Recovered",
                        "Final %",
                        "Nets"
                )
        );

        for (CandidateRun run :
                result.runs()) {

            output.append(
                    String.format(
                            Locale.US,
                            "%-25s %9.4f%% %9.4f%% "
                            + "%9.4f%% %8d%n",
                            run.candidate().name(),
                            run.standardRouting()
                                    .connectivity(),
                            run.recoveredMetrics()
                                    .getConnectivityPercentage(),
                            run.connectivity(),
                            run.finalMetrics()
                                    .fullyRoutedNets()
                    )
            );
        }

        output.append(
                "\nSELECTED RESULT\n"
        );

        output.append(
                "------------------------------------------\n"
        );

        output.append(
                "Physical gates: "
        ).append(
                selected.netlist().getGateCount()
        ).append('\n');

        output.append(
                "Physical pins: "
        ).append(
                selected.netlist().getPinCount()
        ).append('\n');

        output.append(
                "Electrical nets: "
        ).append(
                metrics.totalNets()
        ).append('\n');

        output.append(
                "HPWL: "
        ).append(
                selected.netlist().getTotalHPWL()
        ).append('\n');

        output.append(
                "Placement cost: "
        ).append(
                selected.candidate()
                        .placementCost()
                        .totalCost()
        ).append('\n');

        output.append(
                "Connected sinks: "
        ).append(
                metrics.connectedSinks()
        ).append('\n');

        output.append(
                "Disconnected sinks: "
        ).append(
                metrics.failedSinks()
        ).append('\n');

        output.append(
                "Fully routed nets: "
        ).append(
                metrics.fullyRoutedNets()
        ).append('\n');

        output.append(
                "Open nets: "
        ).append(
                metrics.getOpenNetCount()
        ).append('\n');

        output.append(
                "Wire length: "
        ).append(
                metrics.wireLength()
        ).append('\n');

        output.append(
                "Vias: "
        ).append(
                metrics.viaCount()
        ).append('\n');

        output.append(
                String.format(
                        Locale.US,
                        "Control connectivity: %.4f%%%n",
                        control.connectivity()
                )
        );

        output.append(
                String.format(
                        Locale.US,
                        "Selected connectivity: %.4f%%%n",
                        selected.connectivity()
                )
        );

        output.append(
                String.format(
                        Locale.US,
                        "Gain against control: %.4f "
                        + "percentage points%n",
                        result.connectivityGain()
                )
        );

        output.append(
                String.format(
                        Locale.US,
                        "Gain against historical V14: %.4f "
                        + "percentage points%n",
                        result.gainAgainstV14()
                )
        );

        output.append(
                "Newly connected sink identities: "
        ).append(
                result.gainedSinks().size()
        ).append('\n');

        output.append(
                "Lost sink identities: "
        ).append(
                result.lostSinks().size()
        ).append('\n');

        output.append(
                "Net connected sink gain: "
        ).append(
                result.connectedSinkGain()
        ).append('\n');

        output.append(
                "Negotiation searches: "
        ).append(
                selected.totalSearches()
        ).append('\n');

        output.append(
                "Expanded routing nodes: "
        ).append(
                selected.expandedNodes()
        ).append('\n');

        output.append(
                "\nFINAL VALIDATION\n"
        );

        output.append(
                "------------------------------------------\n"
        );

        output.append(
                "Short circuits: "
        ).append(
                selected.independentValidation()
                        .shortCircuits()
        ).append('\n');

        output.append(
                "Integrity errors: "
        ).append(
                selected.independentValidation()
                        .integrityErrors()
        ).append('\n');

        output.append(
                "Independent validation: "
        ).append(
                selected.isValid()
                        ? "PASSED"
                        : "FAILED"
        ).append('\n');

        output.append(
                "Historical threshold: "
        ).append(
                result.historicalThresholdMet()
                        ? "MET"
                        : "NOT MET"
        ).append('\n');

        output.append(
                "Routing completion: "
        ).append(
                selected.independentValidation()
                        .isComplete()
                        ? "COMPLETE"
                        : "INCOMPLETE"
        ).append('\n');

        output.append(
                "Final assessment: "
        ).append(
                result.assessment()
        ).append('\n');

        output.append(
                "Aggregate connectivity regression: "
                + "NOT ACCEPTED\n"
        );

        output.append(
                "Individual sink identities "
                + "may change during global optimization.\n"
        );

        output.append(
                "Previous V14 files: PRESERVED\n"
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
                        "Total execution time: %.3f seconds%n",
                        result.elapsedMilliseconds()
                        / 1000.0
                )
        );

        return output.toString();
    }

    // ==================================================
    // CSV UTILITIES
    // ==================================================

    private static String csv(Object value) {

        String text =
                String.valueOf(value);

        if (text.contains(",")

                || text.contains("\"")

                || text.contains("\n")

                || text.contains("\r")) {

            return "\""
                    + text.replace("\"", "\"\"")
                    + "\"";
        }

        return text;
    }

    private static void row(
            StringBuilder output,
            Object... values
    ) {

        for (int i = 0;
                i < values.length;
                i++) {

            if (i > 0) {

                output.append(',');
            }

            output.append(
                    csv(values[i])
            );
        }

        output.append('\n');
    }

    private static Path write(
            Path directory,
            String filename,
            String content
    ) throws IOException {

        Path file =
                directory.resolve(filename);

        Files.writeString(
                file,
                content,
                StandardCharsets.UTF_8
        );

        return file;
    }

    // ==================================================
    // EXPORT PHYSICAL PLACEMENT
    // ==================================================

    private static String placementCsv(
            PhysicalNetlist netlist
    ) {

        StringBuilder output =
                new StringBuilder();

        row(
                output,
                "Instance_Name",
                "Gate_Type",
                "X",
                "Y",
                "Width",
                "Height",
                "Row"
        );

        for (PlacedGate gate :
                netlist.getPlacedGates()) {

            row(
                    output,
                    gate.instanceName(),
                    gate.gateType(),
                    gate.x(),
                    gate.y(),
                    gate.width(),
                    gate.height(),
                    gate.rowIndex()
            );
        }

        return output.toString();
    }

    // ==================================================
    // EXPORT FINAL LEGAL ROUTING PATHS
    // ==================================================

    private static String routesCsv(
            Layout layout
    ) {

        StringBuilder output =
                new StringBuilder();

        row(
                output,
                "Net",
                "Electrical_Bit",
                "Path_Index",
                "Point_Index",
                "X",
                "Y",
                "Layer"
        );

        for (NetPlan plan :
                layout.getPlans().values()) {

            int pathIndex = 0;

            for (List<GridPoint> path :
                    plan.paths()) {

                int pointIndex = 0;

                for (GridPoint point : path) {

                    row(
                            output,
                            plan.net().getName(),
                            plan.net().getBit(),
                            pathIndex,
                            pointIndex,
                            point.x(),
                            point.y(),
                            point.layer()
                    );

                    pointIndex++;
                }

                pathIndex++;
            }
        }

        return output.toString();
    }

    // ==================================================
    // EXPORT PHYSICAL PIN LOCATIONS
    // ==================================================

    private static String pinsCsv(
            PhysicalNetlist netlist
    ) {

        StringBuilder output =
                new StringBuilder();

        row(
                output,
                "Pin_Key",
                "Owner",
                "Display_Name",
                "Electrical_Bit",
                "External",
                "Sink",
                "X",
                "Y",
                "Layer"
        );

        for (RoutingPin pin :
                netlist.getPins()) {

            row(
                    output,
                    pin.getKey(),
                    pin.getOwnerName(),
                    pin.getDisplayName(),
                    pin.getBit(),
                    pin.isExternal(),
                    pin.isSink(),
                    pin.getX(),
                    pin.getY(),
                    pin.getLayer()
            );
        }

        return output.toString();
    }

    // ==================================================
    // EXPORT 11 OPTIMIZATION REPORTS
    // ==================================================

    public List<Path> export(
            Result result,
            Path directory
    ) throws IOException {

        Files.createDirectories(directory);

        List<Path> files =
                new ArrayList<>();

        CandidateRun control =
                result.control();

        CandidateRun selected =
                result.selected();

        // FILE 1: SUMMARY

        files.add(
                write(
                        directory,
                        "alu_joint_optimization_summary.txt",
                        createReport(result)
                )
        );

        // FILE 2: CANDIDATE BENCHMARK

        StringBuilder benchmark =
                new StringBuilder();

        row(
                benchmark,
                "Candidate",
                "Selected",
                "Eligible",
                "Placement_Cost",
                "HPWL",
                "Standard_Connected",
                "Recovered_Connected",
                "Final_Connected",
                "Final_Failed",
                "Complete_Nets",
                "Open_Nets",
                "Connectivity_Percent",
                "Wire_Length",
                "Vias",
                "Short_Circuits",
                "Integrity_Errors",
                "Valid",
                "Negotiation_Rounds",
                "Searches",
                "Expanded_Nodes",
                "Elapsed_ms"
        );

        for (CandidateRun run :
                result.runs()) {

            RoutingMetrics m =
                    run.finalMetrics();

            row(
                    benchmark,
                    run.candidate().name(),
                    run == selected,
                    eligible(run, control),
                    run.candidate()
                            .placementCost()
                            .totalCost(),
                    run.netlist().getTotalHPWL(),
                    run.standardRouting()
                            .metrics()
                            .connectedSinks(),
                    run.recoveredMetrics()
                            .connectedSinks(),
                    m.connectedSinks(),
                    m.failedSinks(),
                    m.fullyRoutedNets(),
                    m.getOpenNetCount(),
                    run.connectivity(),
                    m.wireLength(),
                    m.viaCount(),
                    run.independentValidation()
                            .shortCircuits(),
                    run.independentValidation()
                            .integrityErrors(),
                    run.isValid(),
                    run.negotiation()
                            .rounds().size(),
                    run.totalSearches(),
                    run.expandedNodes(),
                    run.elapsedMilliseconds()
            );
        }

        files.add(
                write(
                        directory,
                        "alu_joint_candidate_benchmark.csv",
                        benchmark.toString()
                )
        );

        // FILE 3: CONTROL PLACEMENT

        files.add(
                write(
                        directory,
                        "alu_joint_control_placement.csv",
                        placementCsv(
                                control.netlist()
                        )
                )
        );

        // FILE 4: SELECTED PLACEMENT

        files.add(
                write(
                        directory,
                        "alu_joint_selected_placement.csv",
                        placementCsv(
                                selected.netlist()
                        )
                )
        );

        // FILE 5: CONTROL ROUTES

        files.add(
                write(
                        directory,
                        "alu_joint_control_routes.csv",
                        routesCsv(
                                control.finalLayout()
                        )
                )
        );

        // FILE 6: SELECTED ROUTES

        files.add(
                write(
                        directory,
                        "alu_joint_selected_routes.csv",
                        routesCsv(
                                selected.finalLayout()
                        )
                )
        );

        // FILE 7: CONTROL PINS

        files.add(
                write(
                        directory,
                        "alu_joint_control_pins.csv",
                        pinsCsv(
                                control.netlist()
                        )
                )
        );

        // FILE 8: SELECTED PINS

        files.add(
                write(
                        directory,
                        "alu_joint_selected_pins.csv",
                        pinsCsv(
                                selected.netlist()
                        )
                )
        );

        // FILE 9: SINK COMPARISON

        StringBuilder sinks =
                new StringBuilder();

        row(
                sinks,
                "Net",
                "Electrical_Bit",
                "Sink",
                "Pin_Key",
                "Control_Connected",
                "Selected_Connected",
                "Change"
        );

        Set<PinKey> originalConnections =
                control.finalLayout()
                        .getConnectedPins();

        Set<PinKey> selectedConnections =
                selected.finalLayout()
                        .getConnectedPins();

        for (RoutingNet net :
                control.netlist()
                        .getRoutableNets()) {

            for (RoutingPin sink :
                    net.getSinks()) {

                boolean before =
                        originalConnections.contains(
                                sink.getKey()
                        );

                boolean after =
                        selectedConnections.contains(
                                sink.getKey()
                        );

                String change;

                if (!before && after) {

                    change = "GAINED";

                } else if (before && !after) {

                    change = "LOST";

                } else if (before) {

                    change = "RETAINED";

                } else {

                    change = "STILL_DISCONNECTED";
                }

                row(
                        sinks,
                        net.getName(),
                        net.getBit(),
                        sink.getDisplayName(),
                        sink.getKey(),
                        before,
                        after,
                        change
                );
            }
        }

        files.add(
                write(
                        directory,
                        "alu_joint_sink_comparison.csv",
                        sinks.toString()
                )
        );

        // FILE 10: NEGOTIATION CONVERGENCE

        StringBuilder convergence =
                new StringBuilder();

        row(
                convergence,
                "Candidate",
                "Round",
                "Ordering",
                "Present_Cost",
                "Soft_Connected",
                "Overused_Nodes",
                "Excess_Demand",
                "Global_Legal_Connected",
                "Protected_Connected",
                "Best_Connected",
                "Best_Complete_Nets",
                "Searches",
                "Expanded_Nodes",
                "Elapsed_ms"
        );

        for (CandidateRun run :
                result.runs()) {

            for (var round :
                    run.negotiation().rounds()) {

                row(
                        convergence,
                        run.candidate().name(),
                        round.round(),
                        round.ordering(),
                        round.presentCost(),
                        round.softConnected(),
                        round.overusedNodes(),
                        round.excessDemand(),
                        round.globalConnected(),
                        round.protectedConnected(),
                        round.bestConnected(),
                        round.bestCompleteNets(),
                        round.searches(),
                        round.expandedNodes(),
                        round.elapsedMilliseconds()
                );
            }
        }

        files.add(
                write(
                        directory,
                        "alu_joint_convergence.csv",
                        convergence.toString()
                )
        );

        // FILE 11: SELECTED RESOURCE HISTORY

        var negotiated =
                selected.negotiation();

        RoutingGrid selectedGrid =
                selected.finalLayout()
                        .createGrid();

        Map<GridPoint, BitRef> owners =
                selectedGrid.getWireOwners();

        Set<GridPoint> resources =
                new HashSet<>();

        resources.addAll(
                negotiated.historicalCosts()
                        .keySet()
        );

        resources.addAll(
                negotiated.overuseObservations()
                        .keySet()
        );

        resources.addAll(
                negotiated.peakResourceDemand()
                        .keySet()
        );

        resources.addAll(
                negotiated.finalSoftDemand()
                        .keySet()
        );

        resources.addAll(
                owners.keySet()
        );

        List<GridPoint> ordered =
                new ArrayList<>(resources);

        ordered.sort(
                Comparator
                        .comparingInt(
                                GridPoint::layer
                        )
                        .thenComparingInt(
                                GridPoint::y
                        )
                        .thenComparingInt(
                                GridPoint::x
                        )
        );

        StringBuilder resourceHistory =
                new StringBuilder();

        row(
                resourceHistory,
                "X",
                "Y",
                "Layer",
                "Historical_Cost",
                "Overuse_Observations",
                "Peak_Demand",
                "Final_Soft_Demand",
                "Legal_Owner",
                "Blocked"
        );

        for (GridPoint point : ordered) {

            BitRef owner =
                    owners.get(point);

            row(
                    resourceHistory,
                    point.x(),
                    point.y(),
                    point.layer(),
                    negotiated.historicalCosts()
                            .getOrDefault(point, 0),
                    negotiated.overuseObservations()
                            .getOrDefault(point, 0),
                    negotiated.peakResourceDemand()
                            .getOrDefault(point, 0),
                    negotiated.finalSoftDemand()
                            .getOrDefault(point, 0),
                    owner == null ? "" : owner,
                    selectedGrid.isBlocked(point)
            );
        }

        files.add(
                write(
                        directory,
                        "alu_joint_selected_resource_history.csv",
                        resourceHistory.toString()
                )
        );

        return List.copyOf(files);
    }

    // ==================================================
    // TEST UTILITIES
    // ==================================================

    private static void test(
            boolean condition,
            String description
    ) {

        if (!condition) {

            throw new AssertionError(
                    "TEST FAILED | " + description
            );
        }

        passedTests++;

        System.out.printf(
                Locale.US,
                "TEST %02d PASSED | %s%n",
                passedTests,
                description
        );
    }

    private static boolean verifyExports(
            List<Path> files
    ) throws IOException {

        if (files.size() != 11) {

            return false;
        }

        if (new HashSet<>(files).size() != 11) {

            return false;
        }

        for (Path file : files) {

            if (!Files.isRegularFile(file)

                    || Files.size(file) <= 0) {

                return false;
            }
        }

        return true;
    }

    // ==================================================
    // MAIN PROGRAM
    // ==================================================

    public static void main(
            String[] args
    ) throws Exception {

        Locale.setDefault(Locale.US);

        passedTests = 0;

        long start = System.nanoTime();

        System.out.println(
                "=========================================="
        );

        System.out.println(
                "SILICONROUTE V15 - "
                + "PLACEMENT OPTIMIZATION ENGINE"
        );

        System.out.println(
                "DAY 16 - STEP 6"
        );

        System.out.println(
                "=========================================="
        );

        // ==============================================
        // PHASE 1: LOAD REAL HARDWARE
        // ==============================================

        System.out.println(
                "\nPHASE 1: REAL ALU PREPARATION"
        );

        Path step3File =
                EDA_DIRECTORY.resolve(
                        "placement_optimization_reports"
                ).resolve(
                        "alu_congestion_aware_placement.csv"
                );

        Path legalizedFile =
                EDA_DIRECTORY.resolve(
                        "placement_legalization_reports"
                ).resolve(
                        "alu_legalized_placement.csv"
                );

        Path previousBenchmark =
                EDA_DIRECTORY.resolve(
                        "placement_routing_reports"
                ).resolve(
                        "alu_placement_routing_benchmark.csv"
                );

        List<Path> protectedFiles = List.of(

                step3File,

                legalizedFile,

                previousBenchmark,

                EDA_DIRECTORY.resolve(
                        "placement_routing_reports"
                ).resolve(
                        "alu_placement_routing_summary.txt"
                ),

                EDA_DIRECTORY.resolve(
                        "negotiated_reports"
                ).resolve(
                        "alu_negotiated_summary.txt"
                ),

                EDA_DIRECTORY.resolve(
                        "negotiated_reports"
                ).resolve(
                        "alu_negotiated_final_routes.csv"
                )
        );

        Map<Path, byte[]> protectedSnapshots =
                new LinkedHashMap<>();

        for (Path file : protectedFiles) {

            protectedSnapshots.put(
                    file,
                    Files.readAllBytes(file)
            );
        }

        YosysDesign alu =
                new YosysNetlistImporter()
                        .importNetlist(
                                EDA_DIRECTORY.resolve(
                                        "alu_4bit.json"
                                )
                        );

        PhysicalNetlist automatic =
                PhysicalNetlistBuilder.build(alu);

        RoutingConfig config =
                automatic.getConfig()
                        .withLayerCount(4)
                        .withSearchLimits(
                                250000,
                                4
                        );

        PhysicalNetlist original =
                PhysicalNetlistBuilder.build(
                        alu,
                        config
                );

        List<PlacedGate> originalPlacement =
                List.copyOf(
                        original.getPlacedGates()
                );

        Map<PinKey, GridPoint> originalPins =
                pinSnapshot(original);

        PlacementCongestionAnalyzer.Result historical =
                new PlacementCongestionAnalyzer()
                        .analyze(
                                original,
                                EDA_DIRECTORY.resolve(
                                        "negotiated_reports"
                                )
                        );

        test(
                historical.connectedSinks() == 113

                && historical.failedSinks() == 132

                && historical.completeNets() == 39,

                "Historical V14 46.1224% reference verified"
        );

        test(
                original.getGateCount() == 119

                && original.getNetCount() == 130

                && original.getPinCount() == 375

                && config.getGridWidth() == 64

                && config.getGridHeight() == 45

                && config.getLayerCount() == 4,

                "Original ALU physical configuration"
        );

        PlacementCostModel model =
                new PlacementCostModel(
                        alu,
                        original,
                        historical
                );

        test(
                samePlacement(
                        model.getOriginalPlacement(),
                        originalPlacement
                ),

                "Placement model matches actual physical layout"
        );

        List<PlacedGate> step3 =
                PlacementLegalizer.loadPlacement(
                        step3File,
                        originalPlacement
                );

        List<PlacedGate> optimized =
                PlacementLegalizer.loadPlacement(
                        legalizedFile,
                        originalPlacement
                );

        test(
                samePlacement(
                        step3,
                        optimized
                ),

                "Actual optimized placement preserved"
        );

        // ==============================================
        // PHASE 2: MULTIPLE CANDIDATE GENERATION
        // ==============================================

        System.out.println(
                "\nPHASE 2: PLACEMENT CANDIDATES"
        );

        PlacementOptimizationEngine engine =
                new PlacementOptimizationEngine();

        List<Candidate> candidates =
                engine.createCandidates(
                        model,
                        historical,
                        originalPlacement,
                        optimized
                );

        test(
                candidates.size() >= 2

                && candidates.size() <= 3,

                "Bounded candidate portfolio generated"
        );

        test(
                candidates.stream()
                        .allMatch(candidate ->
                                candidate.placement()
                                        .size() == 119

                                && candidate.placementCost()
                                        .isLegal()
                        ),

                "All candidate placements legal"
        );

        for (Candidate candidate :
                candidates) {

            System.out.printf(
                    Locale.US,
                    "%s | Cost=%.8f%n",
                    candidate.name(),
                    candidate.placementCost()
                            .totalCost()
            );
        }

        // ==============================================
        // PHASE 3: COMPLETE OPTIMIZATION
        // ==============================================

        System.out.println(
                "\nPHASE 3: JOINT PLACEMENT AND ROUTING"
        );

        Result result =
                engine.optimize(
                        alu,
                        original,
                        candidates
                );

        CandidateRun control =
                result.control();

        CandidateRun selected =
                result.selected();

        // ==============================================
        // PHASE 4: INDEPENDENT INTEGRATION TESTS
        // ==============================================

        System.out.println(
                "\nPHASE 4: INDEPENDENT VALIDATION"
        );

        test(
                result.runs().size()
                == candidates.size(),

                "All placement candidates evaluated"
        );

        test(
                matchesPreviousBenchmark(
                        previousBenchmark,
                        result.runs().get(0)
                )

                && matchesPreviousBenchmark(
                        previousBenchmark,
                        result.runs().get(1)
                ),

                "Previous Step 5 routing benchmark reproduced"
        );

        test(
                control.standardRouting()
                        .metrics()
                        .connectedSinks() == 98

                && control.standardRouting()
                        .metrics()
                        .fullyRoutedNets() == 36,

                "Original four-layer routing reference"
        );

        test(
                result.runs().stream()
                        .allMatch(run ->
                                run.finalMetrics()
                                        .totalNets() == 130

                                && run.finalMetrics()
                                        .getTotalSinks() == 245
                        ),

                "All electrical nets and sinks preserved"
        );

        test(
                result.runs().stream()
                        .allMatch(run ->
                                run.netlist()
                                        .getGateCount() == 119

                                && run.netlist()
                                        .getPinCount() == 375

                                && samePins(
                                        original,
                                        run.netlist()
                                )
                        ),

                "Physical pin identities and terminals preserved"
        );

        test(
                result.runs().stream()
                        .allMatch(
                                CandidateRun::recoveryValid
                        ),

                "All rip-up and reroute states valid"
        );

        test(
                result.runs().stream()
                        .allMatch(
                                CandidateRun::isValid
                        ),

                "All final negotiated layouts independently valid"
        );

        test(
                result.runs().stream()
                        .allMatch(run ->
                                run.independentValidation()
                                        .shortCircuits() == 0

                                && run.independentValidation()
                                        .integrityErrors() == 0
                        ),

                "Zero short circuits and integrity errors"
        );

        test(
                result.runs().stream()
                        .allMatch(run ->
                                run.finalMetrics()
                                        .connectedSinks()

                                >= run.recoveredMetrics()
                                        .connectedSinks()

                                && run.finalMetrics()
                                        .fullyRoutedNets()

                                >= run.recoveredMetrics()
                                        .fullyRoutedNets()
                        ),

                "Negotiated recovery does not regress"
        );

        test(
                result.runs().stream()
                        .allMatch(run ->
                                run.negotiation()
                                        .protectedBest()
                                        .getConnectedPins()

                                        .containsAll(
                                                run.negotiation()
                                                        .initial()
                                                        .getConnectedPins()
                                        )
                        ),

                "Protected negotiation retains seed sink identities"
        );

        test(
                result.runs().stream()
                        .allMatch(run ->
                                !run.negotiation()
                                        .rounds().isEmpty()

                                && run.negotiation()
                                        .rounds().size() <= 6

                                && run.totalSearches() > 0
                        ),

                "Actual negotiated routing searches executed"
        );

        test(
                result.runs().stream()
                        .allMatch(
                                PlacementOptimizationEngine
                                        ::validConvergence
                        ),

                "Best-state convergence is non-decreasing"
        );

        test(
                eligible(selected, control),

                "Selected candidate respects regression protection"
        );

        test(
                result.runs().stream()
                        .noneMatch(run ->
                                eligible(run, control)

                                && better(
                                        run,
                                        selected
                                )
                        ),

                "Best eligible candidate selected"
        );

        test(
                selected.finalLayout()
                        .createGrid()
                        .isValid(),

                "Selected physical routing grid replay valid"
        );

        test(
                result.gainedSinks().size()

                - result.lostSinks().size()

                == result.connectedSinkGain(),

                "Gained and lost sink identities reconciled"
        );

        CostResult independentCost =
                model.evaluate(
                        selected.candidate()
                                .placement()
                );

        test(
                independentCost.isLegal()

                && Math.abs(
                        independentCost.totalCost()

                        - selected.candidate()
                                .placementCost()
                                .totalCost()
                ) < 0.0000001,

                "Selected placement cost independently verified"
        );

        test(
                originalPlacement.equals(
                        original.getPlacedGates()
                )

                && originalPins.equals(
                        pinSnapshot(original)
                ),

                "Original physical layout unchanged"
        );

        // ==============================================
        // PHASE 5: REPORT EXPORT
        // ==============================================

        System.out.println(
                "\nPHASE 5: REPORT EXPORT"
        );

        List<Path> exported =
                engine.export(
                        result,
                        OUTPUT_DIRECTORY
                );

        test(
                verifyExports(exported),

                "Eleven optimization reports exported"
        );

        boolean previousReportsPreserved =
                true;

        for (var entry :
                protectedSnapshots.entrySet()) {

            if (!Arrays.equals(
                    entry.getValue(),
                    Files.readAllBytes(
                            entry.getKey()
                    )
            )) {

                previousReportsPreserved =
                        false;

                break;
            }
        }

        test(
                previousReportsPreserved,

                "Previous V14 and V15 reports preserved"
        );

        // ==============================================
        // FINAL SUMMARY
        // ==============================================

        System.out.println(
                "\n"
                + engine.createReport(result)
        );

        System.out.println(
                "=========================================="
        );

        System.out.println(
                "ALL " + passedTests
                + " PLACEMENT OPTIMIZATION TESTS PASSED!"
        );

        System.out.println(
                "=========================================="
        );

        System.out.println(
                "REAL ALU PHYSICAL GATES: 119"
        );

        System.out.println(
                "REAL ALU ELECTRICAL NETS: 130"
        );

        System.out.println(
                "TOTAL SINK ENDPOINTS: "
                + ALU_TOTAL_SINKS
        );

        System.out.println(
                "CANDIDATES EVALUATED: "
                + result.runs().size()
        );

        System.out.println(
                "SELECTED PLACEMENT: "
                + selected.candidate().name()
        );

        System.out.printf(
                Locale.US,
                "V14 HISTORICAL CONNECTIVITY: %.4f%%%n",
                HISTORICAL_CONNECTIVITY
        );

        System.out.printf(
                Locale.US,
                "CURRENT CONTROL CONNECTIVITY: %.4f%%%n",
                control.connectivity()
        );

        System.out.printf(
                Locale.US,
                "V15 SELECTED CONNECTIVITY: %.4f%%%n",
                selected.connectivity()
        );

        System.out.printf(
                Locale.US,
                "CONNECTIVITY GAIN AGAINST V14: %.4f "
                + "percentage points%n",
                result.gainAgainstV14()
        );

        System.out.println(
                "CONNECTED SINKS: "
                + selected.finalMetrics()
                        .connectedSinks()
        );

        System.out.println(
                "DISCONNECTED SINKS: "
                + selected.finalMetrics()
                        .failedSinks()
        );

        System.out.println(
                "FULLY ROUTED NETS: "
                + selected.finalMetrics()
                        .fullyRoutedNets()
        );

        System.out.println(
                "OPEN NETS: "
                + selected.finalMetrics()
                        .getOpenNetCount()
        );

        System.out.println(
                "SHORT CIRCUITS: "
                + selected.independentValidation()
                        .shortCircuits()
        );

        System.out.println(
                "INTEGRITY ERRORS: "
                + selected.independentValidation()
                        .integrityErrors()
        );

        System.out.println(
                "INDEPENDENT VALIDATION: PASSED"
        );

        System.out.println(
                "HISTORICAL THRESHOLD: "
                + (result.historicalThresholdMet()
                        ? "MET"
                        : "NOT MET")
        );

        System.out.println(
                "FINAL ASSESSMENT: "
                + result.assessment()
        );

        System.out.println(
                "REPORTS EXPORTED: "
                + exported.size()
        );

        for (Path file : exported) {

            System.out.println(
                    "EXPORTED: "
                    + file.getFileName()
            );
        }

        System.out.println(
                "REPORT DIRECTORY: "
                + OUTPUT_DIRECTORY
        );

        System.out.printf(
                Locale.US,
                "TOTAL EXECUTION TIME: %.3f seconds%n",
                elapsed(start) / 1000.0
        );

        System.out.println(
                "\nJOINT PLACEMENT AND ROUTING "
                + "OPTIMIZATION ENGINE READY!"
        );

        System.out.println(
                "DAY 16 STEP 6 COMPLETE!"
        );

        System.out.println(
                "NEXT: PlacementOptimizationVisualizer.java"
        );

        System.out.println(
                "=========================================="
        );
    }
}