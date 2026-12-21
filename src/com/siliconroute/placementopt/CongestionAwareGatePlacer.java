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

import com.siliconroute.floorplan.FloorplanConfig;
import com.siliconroute.floorplan.RealGatePlacer;
import com.siliconroute.floorplan.RealGatePlacer.PlacedGate;

import com.siliconroute.realrouting.MultiLayerRouter;
import com.siliconroute.realrouting.MultiLayerRouter.DesignRoutingResult;
import com.siliconroute.realrouting.PhysicalNetlistBuilder;
import com.siliconroute.realrouting.PhysicalNetlistBuilder.PhysicalNetlist;
import com.siliconroute.realrouting.RoutingConfig;

import com.siliconroute.placementopt.PlacementCostModel.CostResult;

public final class CongestionAwareGatePlacer {

    public static final String VERSION = "V15";

    private static final Path EDA_DIRECTORY = Path.of(
            System.getProperty("user.home"),
            "Documents",
            "SiliconRoute_EDA"
    );

    private static final Path OUTPUT_DIRECTORY =
            EDA_DIRECTORY.resolve(
                    "placement_optimization_reports"
            );

    private static final double REFERENCE_CONNECTIVITY =
            113.0 / 245.0 * 100.0;

    private static int passedTests = 0;

    // ==================================================
    // OPTIMIZATION OPTIONS
    // ==================================================

    public record Options(
            int maximumRounds,
            int targetsPerRound,
            int relocationCandidates,
            int swapCandidates,
            int maximumEvaluations,
            int stagnationLimit,
            double minimumImprovement
    ) {

        public Options {

            if (maximumRounds <= 0) {
                throw new IllegalArgumentException(
                        "Maximum rounds must be positive"
                );
            }

            if (targetsPerRound <= 0) {
                throw new IllegalArgumentException(
                        "Targets per round must be positive"
                );
            }

            if (relocationCandidates < 0
                    || swapCandidates < 0
                    || relocationCandidates
                    + swapCandidates == 0) {

                throw new IllegalArgumentException(
                        "Invalid candidate limits"
                );
            }

            if (maximumEvaluations <= 0) {
                throw new IllegalArgumentException(
                        "Evaluation limit must be positive"
                );
            }

            if (stagnationLimit <= 0) {
                throw new IllegalArgumentException(
                        "Stagnation limit must be positive"
                );
            }

            if (!Double.isFinite(minimumImprovement)
                    || minimumImprovement <= 0) {

                throw new IllegalArgumentException(
                        "Invalid minimum improvement"
                );
            }
        }

        public static Options defaults() {

            return new Options(
                    4,
                    30,
                    6,
                    6,
                    1400,
                    2,
                    0.00000001
            );
        }
    }

    // ==================================================
    // MOVE TYPES
    // ==================================================

    public enum MoveType {
        RELOCATION,
        SAME_SIZE_SWAP
    }

    // ==================================================
    // SEARCH CANDIDATE
    // ==================================================

    private record Candidate(
            MoveType type,
            String target,
            String partner,
            int x,
            int y,
            int row,
            double heuristic
    ) {
    }

    // ==================================================
    // ACCEPTED MOVE
    // ==================================================

    public record AcceptedMove(
            int round,
            MoveType type,
            String target,
            String partner,
            int oldX,
            int oldY,
            int oldRow,
            int newX,
            int newY,
            int newRow,
            double previousCost,
            double newCost
    ) {

        public double improvement() {
            return previousCost - newCost;
        }
    }

    // ==================================================
    // CONVERGENCE RECORD
    // ==================================================

    public record RoundStatistics(
            int round,
            int targetsVisited,
            int shortlistedCandidates,
            int evaluatedCandidates,
            int rejectedIllegalCandidates,
            int acceptedMoves,
            double startingCost,
            double endingCost,
            double elapsedMilliseconds
    ) {

        public double improvement() {
            return startingCost - endingCost;
        }
    }

    // ==================================================
    // IMMUTABLE OPTIMIZATION RESULT
    // ==================================================

    public record Result(
            String module,
            Options options,
            List<PlacedGate> originalPlacement,
            List<PlacedGate> optimizedPlacement,
            CostResult originalCost,
            CostResult optimizedCost,
            List<AcceptedMove> moves,
            List<RoundStatistics> rounds,
            String terminationReason,
            double elapsedMilliseconds
    ) {

        public Result {

            originalPlacement =
                    List.copyOf(originalPlacement);

            optimizedPlacement =
                    List.copyOf(optimizedPlacement);

            moves = List.copyOf(moves);

            rounds = List.copyOf(rounds);
        }

        public double costImprovement() {

            return originalCost.totalCost()
                    - optimizedCost.totalCost();
        }

        public double costReductionPercentage() {

            double original = originalCost.totalCost();

            if (original <= 0) {
                return 0.0;
            }

            return costImprovement()
                    / original * 100.0;
        }

        public int evaluatedCandidates() {

            return rounds.stream()
                    .mapToInt(
                            RoundStatistics::evaluatedCandidates
                    )
                    .sum();
        }

        public int shortlistedCandidates() {

            return rounds.stream()
                    .mapToInt(
                            RoundStatistics::shortlistedCandidates
                    )
                    .sum();
        }

        public int illegalCandidates() {

            return rounds.stream()
                    .mapToInt(
                            RoundStatistics::
                                    rejectedIllegalCandidates
                    )
                    .sum();
        }

        public long relocationCount() {

            return moves.stream()
                    .filter(move ->
                            move.type()
                                    == MoveType.RELOCATION)
                    .count();
        }

        public long swapCount() {

            return moves.stream()
                    .filter(move ->
                            move.type()
                                    == MoveType.SAME_SIZE_SWAP)
                    .count();
        }

        public long movedGateCount() {

            Map<String, PlacedGate> original =
                    indexPlacement(originalPlacement);

            return optimizedPlacement.stream()
                    .filter(gate -> {

                        PlacedGate old =
                                original.get(
                                        gate.instanceName()
                                );

                        return old.x() != gate.x()
                                || old.y() != gate.y()
                                || old.rowIndex()
                                != gate.rowIndex();
                    })
                    .count();
        }
    }

    // ==================================================
    // PUBLIC OPTIMIZATION ENTRY POINT
    // ==================================================

    public Result optimize(
            PlacementCostModel model,
            PlacementCongestionAnalyzer.Result analysis
    ) {

        return optimize(
                model,
                analysis,
                Options.defaults()
        );
    }

    // ==================================================
    // MAIN OPTIMIZATION ALGORITHM
    // ==================================================

    public Result optimize(
            PlacementCostModel model,
            PlacementCongestionAnalyzer.Result analysis,
            Options options
    ) {

        Objects.requireNonNull(model);
        Objects.requireNonNull(analysis);
        Objects.requireNonNull(options);

        long startTime = System.nanoTime();

        List<PlacedGate> original =
                List.copyOf(
                        model.getOriginalPlacement()
                );

        CostResult originalCost =
                model.getBaseline();

        if (!originalCost.isLegal()) {

            throw new IllegalStateException(
                    "Original placement is not legal"
            );
        }

        if (original.size() != analysis.gates()) {

            throw new IllegalArgumentException(
                    "Placement and congestion analysis "
                    + "contain different gate counts"
            );
        }

        List<PlacedGate> current = original;

        CostResult currentCost = originalCost;

        List<AcceptedMove> acceptedMoves =
                new ArrayList<>();

        List<RoundStatistics> roundStatistics =
                new ArrayList<>();

        Map<String, Double> priorities =
                buildPriorityMap(analysis);

        List<String> targetOrder =
                createTargetOrder(
                        original,
                        priorities
                );

        int totalEvaluations = 0;

        int stagnantRounds = 0;

        String terminationReason =
                "MAXIMUM_ROUNDS_REACHED";

        if (targetOrder.isEmpty()) {

            return new Result(
                    analysis.module(),
                    options,
                    original,
                    original,
                    originalCost,
                    originalCost,
                    acceptedMoves,
                    roundStatistics,
                    "EMPTY_PLACEMENT",
                    elapsedMilliseconds(startTime)
            );
        }

        // ==============================================
        // SEARCH ROUNDS
        // ==============================================

        for (int round = 1;
                round <= options.maximumRounds();
                round++) {

            long roundStart = System.nanoTime();

            double startingCost =
                    currentCost.totalCost();

            int targetsVisited = 0;

            int shortlisted = 0;

            int evaluated = 0;

            int illegal = 0;

            int accepted = 0;

            int targetCount = Math.min(
                    options.targetsPerRound(),
                    targetOrder.size()
            );

            int offset = (int) (
                    ((long) (round - 1) * targetCount)
                    % targetOrder.size()
            );

            for (int t = 0; t < targetCount; t++) {

                if (totalEvaluations
                        >= options.maximumEvaluations()) {

                    break;
                }

                String targetName = targetOrder.get(
                        (offset + t)
                        % targetOrder.size()
                );

                Map<String, PlacedGate> placementIndex =
                        indexPlacement(current);

                PlacedGate target =
                        placementIndex.get(targetName);

                if (target == null) {
                    continue;
                }

                targetsVisited++;

                List<Candidate> candidates =
                        generateCandidates(
                                target,
                                current,
                                model.getFloorplan(),
                                analysis,
                                priorities,
                                options
                        );

                shortlisted += candidates.size();

                Candidate bestCandidate = null;

                List<PlacedGate> bestPlacement =
                        current;

                CostResult bestCost =
                        currentCost;

                // ======================================
                // EVALUATE CANDIDATES
                // ======================================

                for (Candidate candidate : candidates) {

                    if (totalEvaluations
                            >= options.maximumEvaluations()) {

                        break;
                    }

                    List<PlacedGate> proposed =
                            applyCandidate(
                                    current,
                                    candidate
                            );

                    CostResult proposedCost =
                            model.evaluate(proposed);

                    totalEvaluations++;
                    evaluated++;

                    if (!proposedCost.isLegal()) {

                        illegal++;

                        continue;
                    }

                    boolean improves =
                            Double.isFinite(
                                    proposedCost.totalCost()
                            )
                            && proposedCost.totalCost()
                            + options.minimumImprovement()
                            < bestCost.totalCost();

                    if (improves) {

                        bestCandidate = candidate;

                        bestPlacement = proposed;

                        bestCost = proposedCost;
                    }
                }

                // ======================================
                // COMMIT BEST LEGAL CANDIDATE
                // ======================================

                if (bestCandidate != null) {

                    PlacedGate updated =
                            indexPlacement(bestPlacement)
                                    .get(targetName);

                    acceptedMoves.add(
                            new AcceptedMove(
                                    round,
                                    bestCandidate.type(),
                                    targetName,
                                    bestCandidate.partner(),
                                    target.x(),
                                    target.y(),
                                    target.rowIndex(),
                                    updated.x(),
                                    updated.y(),
                                    updated.rowIndex(),
                                    currentCost.totalCost(),
                                    bestCost.totalCost()
                            )
                    );

                    current = List.copyOf(
                            bestPlacement
                    );

                    currentCost = bestCost;

                    accepted++;
                }
            }

            RoundStatistics statistics =
                    new RoundStatistics(
                            round,
                            targetsVisited,
                            shortlisted,
                            evaluated,
                            illegal,
                            accepted,
                            startingCost,
                            currentCost.totalCost(),
                            elapsedMilliseconds(
                                    roundStart
                            )
                    );

            roundStatistics.add(statistics);

            if (accepted == 0) {

                stagnantRounds++;

            } else {

                stagnantRounds = 0;
            }

            if (totalEvaluations
                    >= options.maximumEvaluations()) {

                terminationReason =
                        "EVALUATION_LIMIT_REACHED";

                break;
            }

            if (stagnantRounds
                    >= options.stagnationLimit()) {

                terminationReason =
                        "STAGNATION_LIMIT_REACHED";

                break;
            }
        }

        // ==============================================
        // FINAL SAFETY VALIDATION
        // ==============================================

        if (!currentCost.isLegal()) {

            throw new IllegalStateException(
                    "Final placement is illegal"
            );
        }

        if (currentCost.totalCost()
                > originalCost.totalCost()) {

            throw new IllegalStateException(
                    "Final placement cost increased"
            );
        }

        return new Result(
                analysis.module(),
                options,
                original,
                current,
                originalCost,
                currentCost,
                acceptedMoves,
                roundStatistics,
                terminationReason,
                elapsedMilliseconds(startTime)
        );
    }

    // ==================================================
    // BUILD HISTORICAL PRIORITIES
    // ==================================================

    private static Map<String, Double> buildPriorityMap(
            PlacementCongestionAnalyzer.Result analysis
    ) {

        Map<String, Double> priorities =
                new HashMap<>();

        for (var cell : analysis.cells()) {

            priorities.put(
                    cell.instanceName(),
                    cell.score()
            );
        }

        return priorities;
    }

    // ==================================================
    // DETERMINISTIC TARGET ORDER
    // ==================================================

    private static List<String> createTargetOrder(
            List<PlacedGate> placement,
            Map<String, Double> priorities
    ) {

        List<String> names = new ArrayList<>();

        for (PlacedGate gate : placement) {

            names.add(gate.instanceName());
        }

        names.sort(
                Comparator
                        .comparingDouble(
                                (String name) ->
                                        priorities.getOrDefault(
                                                name,
                                                0.0
                                        )
                        )
                        .reversed()
                        .thenComparing(
                                Comparator.naturalOrder()
                        )
        );

        return List.copyOf(names);
    }

    // ==================================================
    // CANDIDATE GENERATION
    // ==================================================

    private static List<Candidate> generateCandidates(
            PlacedGate target,
            List<PlacedGate> placement,
            FloorplanConfig floorplan,
            PlacementCongestionAnalyzer.Result analysis,
            Map<String, Double> priorities,
            Options options
    ) {

        List<Candidate> relocations =
                generateRelocations(
                        target,
                        placement,
                        floorplan,
                        analysis
                );

        List<Candidate> swaps =
                generateSwaps(
                        target,
                        placement,
                        analysis,
                        priorities
                );

        Comparator<Candidate> order =
                Comparator
                        .comparingDouble(
                                Candidate::heuristic
                        )
                        .thenComparingInt(
                                Candidate::row
                        )
                        .thenComparingInt(
                                Candidate::x
                        )
                        .thenComparing(
                                Candidate::partner
                        );

        relocations.sort(order);

        swaps.sort(order);

        List<Candidate> selected =
                new ArrayList<>();

        int moveCount = Math.min(
                options.relocationCandidates(),
                relocations.size()
        );

        int swapCount = Math.min(
                options.swapCandidates(),
                swaps.size()
        );

        selected.addAll(
                relocations.subList(0, moveCount)
        );

        selected.addAll(
                swaps.subList(0, swapCount)
        );

        return selected;
    }

    // ==================================================
    // GENERATE LEGAL ROW RELOCATIONS
    // ==================================================

    private static List<Candidate> generateRelocations(
            PlacedGate target,
            List<PlacedGate> placement,
            FloorplanConfig floorplan,
            PlacementCongestionAnalyzer.Result analysis
    ) {

        Map<String, Candidate> candidates =
                new LinkedHashMap<>();

        int spacing =
                floorplan.getCellSpacing();

        double sourcePressure =
                gatePressure(
                        target.x(),
                        target.y(),
                        target.width(),
                        target.height(),
                        analysis
                );

        for (var row : floorplan.getPlacementRows()) {

            if (row.height() < target.height()) {

                continue;
            }

            if (row.width() < target.width()) {

                continue;
            }

            List<PlacedGate> occupied =
                    new ArrayList<>();

            for (PlacedGate gate : placement) {

                if (gate.instanceName().equals(
                        target.instanceName())) {

                    continue;
                }

                if (gate.rowIndex() == row.index()) {

                    occupied.add(gate);
                }
            }

            occupied.sort(
                    Comparator.comparingInt(
                            PlacedGate::x
                    )
            );

            int cursor = row.x();

            int rowRight =
                    row.x() + row.width();

            // ==========================================
            // FIND AVAILABLE ROW GAPS
            // ==========================================

            for (int i = 0;
                    i <= occupied.size();
                    i++) {

                int gapRight;

                if (i < occupied.size()) {

                    gapRight =
                            occupied.get(i).x()
                            - spacing;

                } else {

                    gapRight = rowRight;
                }

                int minimumX =
                        Math.max(
                                cursor,
                                row.x()
                        );

                int maximumX =
                        gapRight - target.width();

                if (minimumX <= maximumX) {

                    int middleX =
                            minimumX
                            + (maximumX - minimumX) / 2;

                    int closestX =
                            Math.max(
                                    minimumX,
                                    Math.min(
                                            maximumX,
                                            target.x()
                                    )
                            );

                    int[] positions = {
                            minimumX,
                            maximumX,
                            middleX,
                            closestX
                    };

                    for (int x : positions) {

                        int y = row.y();

                        if (target.x() == x
                                && target.y() == y
                                && target.rowIndex()
                                == row.index()) {

                            continue;
                        }

                        if (!floorplan.isInsideCore(
                                x,
                                y,
                                target.width(),
                                target.height())) {

                            continue;
                        }

                        if (!floorplan.isInsidePlacementRow(
                                row.index(),
                                x,
                                y,
                                target.width(),
                                target.height())) {

                            continue;
                        }

                        double destinationPressure =
                                gatePressure(
                                        x,
                                        y,
                                        target.width(),
                                        target.height(),
                                        analysis
                                );

                        int distance =
                                Math.abs(x - target.x())
                                + Math.abs(y - target.y());

                        double heuristic =
                                destinationPressure
                                - sourcePressure
                                + 0.12 * distance;

                        Candidate candidate =
                                new Candidate(
                                        MoveType.RELOCATION,
                                        target.instanceName(),
                                        "",
                                        x,
                                        y,
                                        row.index(),
                                        heuristic
                                );

                        String key =
                                row.index() + ":" + x;

                        candidates.putIfAbsent(
                                key,
                                candidate
                        );
                    }
                }

                if (i < occupied.size()) {

                    PlacedGate gate =
                            occupied.get(i);

                    cursor = Math.max(
                            cursor,
                            gate.x()
                            + gate.width()
                            + spacing
                    );
                }
            }
        }

        return new ArrayList<>(
                candidates.values()
        );
    }

    // ==================================================
    // GENERATE SAME-SIZE SWAPS
    // ==================================================

    private static List<Candidate> generateSwaps(
            PlacedGate target,
            List<PlacedGate> placement,
            PlacementCongestionAnalyzer.Result analysis,
            Map<String, Double> priorities
    ) {

        List<Candidate> candidates =
                new ArrayList<>();

        double targetPriority =
                priorities.getOrDefault(
                        target.instanceName(),
                        0.0
                );

        double sourcePressure =
                gatePressure(
                        target.x(),
                        target.y(),
                        target.width(),
                        target.height(),
                        analysis
                );

        for (PlacedGate partner : placement) {

            if (partner.instanceName().equals(
                    target.instanceName())) {

                continue;
            }

            if (target.width() != partner.width()
                    || target.height()
                    != partner.height()) {

                continue;
            }

            if (target.x() == partner.x()
                    && target.y() == partner.y()) {

                continue;
            }

            double partnerPriority =
                    priorities.getOrDefault(
                            partner.instanceName(),
                            0.0
                    );

            double destinationPressure =
                    gatePressure(
                            partner.x(),
                            partner.y(),
                            partner.width(),
                            partner.height(),
                            analysis
                    );

            double priorityDifference =
                    (targetPriority - partnerPriority)
                    / (1.0
                            + Math.abs(targetPriority)
                            + Math.abs(partnerPriority));

            int distance =
                    Math.abs(
                            target.x() - partner.x()
                    )
                    + Math.abs(
                            target.y() - partner.y()
                    );

            double heuristic =
                    priorityDifference
                    * (destinationPressure
                            - sourcePressure)
                    + 0.08 * distance;

            candidates.add(
                    new Candidate(
                            MoveType.SAME_SIZE_SWAP,
                            target.instanceName(),
                            partner.instanceName(),
                            partner.x(),
                            partner.y(),
                            partner.rowIndex(),
                            heuristic
                    )
            );
        }

        return candidates;
    }

    // ==================================================
    // POSITION-BASED PRESSURE ESTIMATE
    // ==================================================

    private static double gatePressure(
            int x,
            int y,
            int width,
            int height,
            PlacementCongestionAnalyzer.Result analysis
    ) {

        double weightedPressure = 0.0;

        double coveredArea = 0.0;

        for (var tile : analysis.tiles()) {

            int overlapWidth = Math.max(
                    0,
                    Math.min(
                            x + width,
                            tile.x() + tile.width()
                    )
                    - Math.max(x, tile.x())
            );

            int overlapHeight = Math.max(
                    0,
                    Math.min(
                            y + height,
                            tile.y() + tile.height()
                    )
                    - Math.max(y, tile.y())
            );

            double area =
                    (double) overlapWidth
                    * overlapHeight;

            if (area > 0) {

                weightedPressure +=
                        area * tile.pressure().score();

                coveredArea += area;
            }
        }

        if (coveredArea == 0) {

            return 1000.0;
        }

        return weightedPressure / coveredArea;
    }

    // ==================================================
    // APPLY CANDIDATE WITHOUT MODIFYING INPUT
    // ==================================================

    private static List<PlacedGate> applyCandidate(
            List<PlacedGate> current,
            Candidate candidate
    ) {

        return switch (candidate.type()) {

            case RELOCATION ->
                    PlacementCostModel.moveGate(
                            current,
                            candidate.target(),
                            candidate.x(),
                            candidate.y(),
                            candidate.row()
                    );

            case SAME_SIZE_SWAP ->
                    PlacementCostModel.swapSameSize(
                            current,
                            candidate.target(),
                            candidate.partner()
                    );
        };
    }

    // ==================================================
    // PLACEMENT UTILITIES
    // ==================================================

    private static Map<String, PlacedGate> indexPlacement(
            List<PlacedGate> placement
    ) {

        Map<String, PlacedGate> result =
                new LinkedHashMap<>();

        for (PlacedGate gate : placement) {

            PlacedGate old =
                    result.put(
                            gate.instanceName(),
                            gate
                    );

            if (old != null) {

                throw new IllegalArgumentException(
                        "Duplicate gate: "
                        + gate.instanceName()
                );
            }
        }

        return result;
    }

    private static long cellArea(
            List<PlacedGate> placement
    ) {

        long area = 0;

        for (PlacedGate gate : placement) {

            area += (long) gate.width()
                    * gate.height();
        }

        return area;
    }

    private static boolean sameInventory(
            List<PlacedGate> original,
            List<PlacedGate> optimized
    ) {

        if (original.size() != optimized.size()) {

            return false;
        }

        Map<String, PlacedGate> oldIndex =
                indexPlacement(original);

        Map<String, PlacedGate> newIndex =
                indexPlacement(optimized);

        if (!oldIndex.keySet().equals(
                newIndex.keySet())) {

            return false;
        }

        for (String name : oldIndex.keySet()) {

            PlacedGate a = oldIndex.get(name);

            PlacedGate b = newIndex.get(name);

            if (a.width() != b.width()
                    || a.height() != b.height()
                    || !Objects.equals(
                            a.gateType(),
                            b.gateType())) {

                return false;
            }
        }

        return true;
    }

    private static double elapsedMilliseconds(
            long start
    ) {

        return (System.nanoTime() - start)
                / 1_000_000.0;
    }

    private static boolean close(
            double first,
            double second
    ) {

        return Math.abs(first - second)
                < 0.0000001;
    }

    // ==================================================
    // VALIDATE COMPLETE MOVE TRANSACTION HISTORY
    // ==================================================

    private static boolean validateMoveHistory(
            Result result
    ) {

        double expected =
                result.originalCost().totalCost();

        List<PlacedGate> replay =
                result.originalPlacement();

        for (AcceptedMove move : result.moves()) {

            if (!close(
                    move.previousCost(),
                    expected)) {

                return false;
            }

            if (move.newCost()
                    >= move.previousCost()) {

                return false;
            }

            PlacedGate old =
                    indexPlacement(replay)
                            .get(move.target());

            if (old == null
                    || old.x() != move.oldX()
                    || old.y() != move.oldY()
                    || old.rowIndex()
                    != move.oldRow()) {

                return false;
            }

            if (move.type()
                    == MoveType.RELOCATION) {

                replay =
                        PlacementCostModel.moveGate(
                                replay,
                                move.target(),
                                move.newX(),
                                move.newY(),
                                move.newRow()
                        );

            } else {

                replay =
                        PlacementCostModel.swapSameSize(
                                replay,
                                move.target(),
                                move.partner()
                        );
            }

            PlacedGate updated =
                    indexPlacement(replay)
                            .get(move.target());

            if (updated.x() != move.newX()
                    || updated.y() != move.newY()
                    || updated.rowIndex()
                    != move.newRow()) {

                return false;
            }

            expected = move.newCost();
        }

        return close(
                expected,
                result.optimizedCost().totalCost()
        )
                && indexPlacement(replay).equals(
                        indexPlacement(
                                result.optimizedPlacement()
                        )
                );
    }

    // ==================================================
    // ROUND ACCOUNTING VALIDATION
    // ==================================================

    private static boolean validateRoundStatistics(
            Result result
    ) {

        int accepted = 0;

        double expected =
                result.originalCost().totalCost();

        for (RoundStatistics round : result.rounds()) {

            if (round.evaluatedCandidates()
                    > round.shortlistedCandidates()) {

                return false;
            }

            if (round.rejectedIllegalCandidates()
                    > round.evaluatedCandidates()) {

                return false;
            }

            if (round.acceptedMoves()
                    > round.targetsVisited()) {

                return false;
            }

            if (round.acceptedMoves()
                    > round.evaluatedCandidates()
                    - round.rejectedIllegalCandidates()) {

                return false;
            }

            if (!close(
                    round.startingCost(),
                    expected)) {

                return false;
            }

            if (round.endingCost()
                    > round.startingCost()) {

                return false;
            }

            accepted += round.acceptedMoves();

            expected = round.endingCost();
        }

        return accepted == result.moves().size()
                && close(
                        expected,
                        result.optimizedCost().totalCost()
                );
    }

    // ==================================================
    // CSV UTILITIES
    // ==================================================

    private static String csv(Object value) {

        String text = String.valueOf(value);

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

    private static void appendCsvRow(
            StringBuilder output,
            Object... values
    ) {

        for (int i = 0; i < values.length; i++) {

            if (i > 0) {
                output.append(',');
            }

            output.append(csv(values[i]));
        }

        output.append('\n');
    }

    private static void write(
            Path file,
            String content
    ) throws IOException {

        Files.writeString(
                file,
                content,
                StandardCharsets.UTF_8
        );
    }

    private static String number(double value) {

        return String.format(
                Locale.US,
                "%.6f",
                value
        );
    }

    // ==================================================
    // REPORT GENERATION
    // ==================================================

    public String createReport(
            Result result,
            PlacementCongestionAnalyzer.Result analysis
    ) {

        StringBuilder report =
                new StringBuilder();

        var original =
                result.originalCost().metrics();

        var optimized =
                result.optimizedCost().metrics();

        report.append(
                "==========================================\n"
        );

        report.append(
                "SILICONROUTE V15 - "
                + "CONGESTION-AWARE PLACEMENT\n"
        );

        report.append(
                "==========================================\n\n"
        );

        report.append("Module: ")
                .append(result.module())
                .append('\n');

        report.append("Physical gates: ")
                .append(
                        result.originalPlacement().size()
                )
                .append('\n');

        report.append("Electrical nets: ")
                .append(analysis.electricalNets())
                .append('\n');

        report.append("Metal layers: ")
                .append(analysis.layers())
                .append('\n');

        report.append("Total cell area: ")
                .append(original.totalCellArea())
                .append('\n');

        report.append("V14 connected sinks: ")
                .append(analysis.connectedSinks())
                .append('\n');

        report.append("V14 failed sinks: ")
                .append(analysis.failedSinks())
                .append('\n');

        report.append("V14 routing connectivity: ")
                .append(
                        number(
                                analysis.connectivityPercentage()
                        )
                )
                .append("%\n\n");

        report.append(
                "PLACEMENT COST COMPARISON\n"
        );

        report.append(
                "------------------------------------------\n"
        );

        report.append(
                String.format(
                        Locale.US,
                        "%-27s %14s %14s%n",
                        "Metric",
                        "Original",
                        "Optimized"
                )
        );

        metric(
                report,
                "Total cost",
                result.originalCost().totalCost(),
                result.optimizedCost().totalCost()
        );

        metric(
                report,
                "HPWL",
                original.hpwl(),
                optimized.hpwl()
        );

        metric(
                report,
                "Weighted HPWL",
                original.weightedHPWL(),
                optimized.weightedHPWL()
        );

        metric(
                report,
                "Predicted demand",
                original.predictedDemand(),
                optimized.predictedDemand()
        );

        metric(
                report,
                "Predicted overflow",
                original.predictedOverflow(),
                optimized.predictedOverflow()
        );

        metric(
                report,
                "Peak demand ratio",
                original.peakDemandRatio(),
                optimized.peakDemandRatio()
        );

        metric(
                report,
                "Congestion cost",
                original.congestionCost(),
                optimized.congestionCost()
        );

        metric(
                report,
                "Historical cost",
                original.historicalCost(),
                optimized.historicalCost()
        );

        metric(
                report,
                "Density cost",
                original.densityCost(),
                optimized.densityCost()
        );

        metric(
                report,
                "Peak density",
                original.peakDensity(),
                optimized.peakDensity()
        );

        metric(
                report,
                "Displacement",
                original.displacement(),
                optimized.displacement()
        );

        report.append("\nOPTIMIZATION STATISTICS\n");

        report.append(
                "------------------------------------------\n"
        );

        report.append("Cost improvement: ")
                .append(
                        number(result.costImprovement())
                )
                .append('\n');

        report.append("Cost reduction: ")
                .append(
                        number(
                                result.costReductionPercentage()
                        )
                )
                .append("%\n");

        report.append("Completed rounds: ")
                .append(result.rounds().size())
                .append('\n');

        report.append("Shortlisted candidates: ")
                .append(result.shortlistedCandidates())
                .append('\n');

        report.append("Evaluated candidates: ")
                .append(result.evaluatedCandidates())
                .append('\n');

        report.append("Rejected illegal candidates: ")
                .append(result.illegalCandidates())
                .append('\n');

        report.append("Accepted moves: ")
                .append(result.moves().size())
                .append('\n');

        report.append("Accepted relocations: ")
                .append(result.relocationCount())
                .append('\n');

        report.append("Accepted swaps: ")
                .append(result.swapCount())
                .append('\n');

        report.append("Gates with changed locations: ")
                .append(result.movedGateCount())
                .append('\n');

        report.append("Termination: ")
                .append(result.terminationReason())
                .append('\n');

        report.append("Execution time: ")
                .append(
                        number(
                                result.elapsedMilliseconds()
                        )
                )
                .append(" ms\n\n");

        report.append("ROUND CONVERGENCE\n");

        report.append(
                "------------------------------------------\n"
        );

        for (RoundStatistics round : result.rounds()) {

            report.append(
                    String.format(
                            Locale.US,
                            "Round %d | Evaluations=%d "
                            + "| Accepted=%d "
                            + "| Cost=%.8f -> %.8f%n",
                            round.round(),
                            round.evaluatedCandidates(),
                            round.acceptedMoves(),
                            round.startingCost(),
                            round.endingCost()
                    )
            );
        }

        report.append("\nFINAL VALIDATION\n");

        report.append(
                "------------------------------------------\n"
        );

        report.append("Original placement: PRESERVED\n");

        report.append("Gate inventory: PRESERVED\n");

        report.append("Cell dimensions: PRESERVED\n");

        report.append("Final placement legality: ")
                .append(
                        result.optimizedCost().isLegal()
                                ? "PASSED"
                                : "FAILED"
                )
                .append('\n');

        report.append(
                "Cost regression: NOT ACCEPTED\n"
        );

        report.append(
                "Previous routing reports: NOT MODIFIED\n"
        );

        report.append(
                "New physical routing: NOT PERFORMED\n"
        );

        report.append(
                "Optimized routing connectivity: "
                + "NOT MEASURED\n"
        );

        report.append(
                "Manufacturing sign-off: NOT PERFORMED\n"
        );

        report.append(
                "Assessment: Placement-cost optimization only\n"
        );

        return report.toString();
    }

    private static void metric(
            StringBuilder output,
            String label,
            double original,
            double optimized
    ) {

        output.append(
                String.format(
                        Locale.US,
                        "%-27s %14.6f %14.6f%n",
                        label,
                        original,
                        optimized
                )
        );
    }

    // ==================================================
    // EXPORT OPTIMIZATION RESULTS
    // ==================================================

    public List<Path> export(
            Result result,
            PlacementCongestionAnalyzer.Result analysis,
            Path directory
    ) throws IOException {

        Files.createDirectories(directory);

        List<Path> files =
                new ArrayList<>();

        // ==============================================
        // FILE 1: SUMMARY
        // ==============================================

        Path summary = directory.resolve(
                "alu_congestion_aware_summary.txt"
        );

        write(
                summary,
                createReport(result, analysis)
        );

        files.add(summary);

        // ==============================================
        // FILE 2: OPTIMIZED PLACEMENT
        // ==============================================

        StringBuilder placement =
                new StringBuilder();

        appendCsvRow(
                placement,
                "Instance_Name",
                "Gate_Type",
                "X",
                "Y",
                "Width",
                "Height",
                "Row"
        );

        for (PlacedGate gate :
                result.optimizedPlacement()) {

            appendCsvRow(
                    placement,
                    gate.instanceName(),
                    gate.gateType(),
                    gate.x(),
                    gate.y(),
                    gate.width(),
                    gate.height(),
                    gate.rowIndex()
            );
        }

        Path placementFile = directory.resolve(
                "alu_congestion_aware_placement.csv"
        );

        write(
                placementFile,
                placement.toString()
        );

        files.add(placementFile);

        // ==============================================
        // FILE 3: ACCEPTED MOVES
        // ==============================================

        StringBuilder moves =
                new StringBuilder();

        appendCsvRow(
                moves,
                "Round",
                "Move_Type",
                "Target",
                "Partner",
                "Old_X",
                "Old_Y",
                "Old_Row",
                "New_X",
                "New_Y",
                "New_Row",
                "Previous_Cost",
                "New_Cost",
                "Improvement"
        );

        for (AcceptedMove move : result.moves()) {

            appendCsvRow(
                    moves,
                    move.round(),
                    move.type(),
                    move.target(),
                    move.partner(),
                    move.oldX(),
                    move.oldY(),
                    move.oldRow(),
                    move.newX(),
                    move.newY(),
                    move.newRow(),
                    move.previousCost(),
                    move.newCost(),
                    move.improvement()
            );
        }

        Path movesFile = directory.resolve(
                "alu_congestion_aware_moves.csv"
        );

        write(
                movesFile,
                moves.toString()
        );

        files.add(movesFile);

        // ==============================================
        // FILE 4: CONVERGENCE
        // ==============================================

        StringBuilder convergence =
                new StringBuilder();

        appendCsvRow(
                convergence,
                "Round",
                "Targets_Visited",
                "Shortlisted",
                "Evaluated",
                "Illegal",
                "Accepted",
                "Starting_Cost",
                "Ending_Cost",
                "Improvement",
                "Elapsed_ms"
        );

        for (RoundStatistics round : result.rounds()) {

            appendCsvRow(
                    convergence,
                    round.round(),
                    round.targetsVisited(),
                    round.shortlistedCandidates(),
                    round.evaluatedCandidates(),
                    round.rejectedIllegalCandidates(),
                    round.acceptedMoves(),
                    round.startingCost(),
                    round.endingCost(),
                    round.improvement(),
                    round.elapsedMilliseconds()
            );
        }

        Path convergenceFile = directory.resolve(
                "alu_congestion_aware_convergence.csv"
        );

        write(
                convergenceFile,
                convergence.toString()
        );

        files.add(convergenceFile);

        // ==============================================
        // FILE 5: CELL COMPARISON
        // ==============================================

        StringBuilder comparison =
                new StringBuilder();

        appendCsvRow(
                comparison,
                "Instance_Name",
                "Gate_Type",
                "Width",
                "Height",
                "Original_X",
                "Original_Y",
                "Original_Row",
                "Optimized_X",
                "Optimized_Y",
                "Optimized_Row",
                "Displacement",
                "Changed"
        );

        Map<String, PlacedGate> original =
                indexPlacement(
                        result.originalPlacement()
                );

        for (PlacedGate gate :
                result.optimizedPlacement()) {

            PlacedGate old =
                    original.get(
                            gate.instanceName()
                    );

            int displacement =
                    Math.abs(gate.x() - old.x())
                    + Math.abs(gate.y() - old.y());

            boolean changed =
                    displacement > 0
                    || gate.rowIndex()
                    != old.rowIndex();

            appendCsvRow(
                    comparison,
                    gate.instanceName(),
                    gate.gateType(),
                    gate.width(),
                    gate.height(),
                    old.x(),
                    old.y(),
                    old.rowIndex(),
                    gate.x(),
                    gate.y(),
                    gate.rowIndex(),
                    displacement,
                    changed
            );
        }

        Path comparisonFile = directory.resolve(
                "alu_congestion_aware_cell_comparison.csv"
        );

        write(
                comparisonFile,
                comparison.toString()
        );

        files.add(comparisonFile);

        // ==============================================
        // FILE 6: TILE COMPARISON
        // ==============================================

        StringBuilder tileComparison =
                new StringBuilder();

        appendCsvRow(
                tileComparison,
                "Tile_ID",
                "X",
                "Y",
                "Original_Demand",
                "Optimized_Demand",
                "Original_Overflow",
                "Optimized_Overflow",
                "Original_Density",
                "Optimized_Density"
        );

        Map<String, PlacementCostModel.TileCost>
                originalTiles = new HashMap<>();

        for (var tile :
                result.originalCost().tiles()) {

            originalTiles.put(
                    String.valueOf(tile.tileId()),
                    tile
            );
        }

        for (var tile :
                result.optimizedCost().tiles()) {

            var old = originalTiles.get(
                    String.valueOf(tile.tileId())
            );

            if (old == null) {

                throw new IllegalStateException(
                        "Missing original tile"
                );
            }

            appendCsvRow(
                    tileComparison,
                    tile.tileId(),
                    tile.x(),
                    tile.y(),
                    old.estimatedDemand(),
                    tile.estimatedDemand(),
                    old.estimatedOverflow(),
                    tile.estimatedOverflow(),
                    old.density(),
                    tile.density()
            );
        }

        Path tileFile = directory.resolve(
                "alu_congestion_aware_tile_comparison.csv"
        );

        write(
                tileFile,
                tileComparison.toString()
        );

        files.add(tileFile);

        return List.copyOf(files);
    }

    // ==================================================
    // INTEGRATION TEST UTILITIES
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

    private static boolean immutablePlacement(
            Result result
    ) {

        try {

            result.optimizedPlacement().clear();

            return false;

        } catch (
                UnsupportedOperationException exception
        ) {

            return true;
        }
    }

    private static boolean validExports(
            List<Path> files
    ) throws IOException {

        if (files.size() != 6) {

            return false;
        }

        Set<Path> unique = new HashSet<>(files);

        if (unique.size() != 6) {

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
    // MAIN METHOD
    // ==================================================

    public static void main(
            String[] args
    ) throws Exception {

        Locale.setDefault(Locale.US);

        passedTests = 0;

        long programStart = System.nanoTime();

        System.out.println(
                "=========================================="
        );

        System.out.println(
                "SILICONROUTE V15 - "
                + "CONGESTION-AWARE GATE PLACER"
        );

        System.out.println(
                "DAY 16 - STEP 3"
        );

        System.out.println(
                "=========================================="
        );

        // ==============================================
        // PRESERVE PREVIOUS REPORTS
        // ==============================================

        Path negotiatedSummary =
                EDA_DIRECTORY.resolve(
                        "negotiated_reports"
                ).resolve(
                        "alu_negotiated_summary.txt"
                );

        Path negotiatedRoutes =
                EDA_DIRECTORY.resolve(
                        "negotiated_reports"
                ).resolve(
                        "alu_negotiated_final_routes.csv"
                );

        Path costSummary =
                EDA_DIRECTORY.resolve(
                        "placement_cost_reports"
                ).resolve(
                        "alu_placement_cost_summary.txt"
                );

        byte[] oldNegotiatedSummary =
                Files.readAllBytes(
                        negotiatedSummary
                );

        byte[] oldNegotiatedRoutes =
                Files.readAllBytes(
                        negotiatedRoutes
                );

        byte[] oldCostSummary =
                Files.readAllBytes(
                        costSummary
                );

        // ==============================================
        // IMPORT REAL ALU
        // ==============================================

        System.out.println(
                "\nPHASE 1: REAL ALU PREPARATION"
        );

        YosysDesign alu =
                new YosysNetlistImporter()
                        .importNetlist(
                                EDA_DIRECTORY.resolve(
                                        "alu_4bit.json"
                                )
                        );

        DesignRoutingResult referenceRouting =
                new MultiLayerRouter().route(alu);

        RoutingConfig config =
                referenceRouting.getNetlist()
                        .getConfig()
                        .withLayerCount(4)
                        .withSearchLimits(
                                250000,
                                4
                        );

        PhysicalNetlist netlist =
                PhysicalNetlistBuilder.build(
                        alu,
                        config
                );

        PlacementCongestionAnalyzer.Result analysis =
                new PlacementCongestionAnalyzer()
                        .analyze(
                                netlist,
                                EDA_DIRECTORY.resolve(
                                        "negotiated_reports"
                                )
                        );

        PlacementCostModel model =
                new PlacementCostModel(
                        alu,
                        netlist,
                        analysis
                );

        List<PlacedGate> baselineSnapshot =
                List.copyOf(
                        model.getOriginalPlacement()
                );

        var pinSnapshot =
                List.copyOf(
                        model.getPinTemplates()
                );

        test(
                analysis.connectedSinks() == 113
                        && analysis.failedSinks() == 132
                        && close(
                                analysis.connectivityPercentage(),
                                REFERENCE_CONNECTIVITY
                        ),
                "Actual V14 ALU connectivity reference"
        );

        test(
                baselineSnapshot.size() == 119
                        && analysis.electricalNets() == 130
                        && analysis.physicalPins() == 375
                        && analysis.layers() == 4,
                "Original ALU hardware statistics"
        );

        test(
                model.getBaseline().isLegal(),
                "Original placement cost evaluated legally"
        );

        // ==============================================
        // PERFORM OPTIMIZATION
        // ==============================================

        System.out.println(
                "\nPHASE 2: CONGESTION-AWARE OPTIMIZATION"
        );

        Options options = Options.defaults();

        System.out.println(
                "Maximum rounds: "
                + options.maximumRounds()
        );

        System.out.println(
                "Targets per round: "
                + options.targetsPerRound()
        );

        System.out.println(
                "Maximum candidate evaluations: "
                + options.maximumEvaluations()
        );

        System.out.println(
                "Searching legal placement candidates..."
        );

        CongestionAwareGatePlacer optimizer =
                new CongestionAwareGatePlacer();

        Result result = optimizer.optimize(
                model,
                analysis,
                options
        );

        System.out.println(
                optimizer.createReport(
                        result,
                        analysis
                )
        );

        // ==============================================
        // INDEPENDENT INTEGRATION TESTS
        // ==============================================

        System.out.println(
                "\nPHASE 3: INDEPENDENT VALIDATION"
        );

        test(
                result.optimizedPlacement().size() == 119,
                "All 119 physical gates retained"
        );

        test(
                sameInventory(
                        result.originalPlacement(),
                        result.optimizedPlacement()
                ),
                "Gate names, types and dimensions preserved"
        );

        test(
                RealGatePlacer.validatePlacement(
                        alu,
                        model.getFloorplan(),
                        result.optimizedPlacement()
                ).isEmpty(),
                "Independent physical placement validation"
        );

        test(
                result.optimizedCost().isLegal(),
                "Final cost model legality"
        );

        test(
                cellArea(
                        result.originalPlacement()
                ) == 1017
                        && cellArea(
                                result.optimizedPlacement()
                        ) == 1017,
                "Original ALU cell area preserved"
        );

        test(
                result.optimizedCost().totalCost()
                        <= result.originalCost().totalCost(),
                "Final cost does not exceed baseline"
        );

        test(
                result.moves().stream()
                        .allMatch(move ->
                                move.improvement() > 0),
                "Every accepted move reduces cost"
        );

        test(
                validateMoveHistory(result),
                "Accepted move transaction history replay"
        );

        test(
                validateRoundStatistics(result),
                "Round convergence accounting"
        );

        test(
                result.evaluatedCandidates() > 0
                        && result.evaluatedCandidates()
                        <= options.maximumEvaluations(),
                "Candidate evaluation budget respected"
        );

        CostResult independentCost =
                model.evaluate(
                        result.optimizedPlacement()
                );

        test(
                independentCost.isLegal()
                        && close(
                                independentCost.totalCost(),
                                result.optimizedCost()
                                        .totalCost()
                        ),
                "Independent final cost recalculation"
        );

        test(
                baselineSnapshot.equals(
                        model.getOriginalPlacement()
                ),
                "Original placement remains unchanged"
        );

        test(
                immutablePlacement(result),
                "Optimized placement is immutable"
        );

        test(
                pinSnapshot.equals(
                        model.getPinTemplates()
                ),
                "Original physical pin templates preserved"
        );

        // ==============================================
        // DETERMINISTIC SEARCH TEST
        // ==============================================

        Options smallOptions = new Options(
                1,
                3,
                2,
                2,
                12,
                1,
                0.00000001
        );

        Result repeatA =
                optimizer.optimize(
                        model,
                        analysis,
                        smallOptions
                );

        Result repeatB =
                optimizer.optimize(
                        model,
                        analysis,
                        smallOptions
                );

        test(
                repeatA.optimizedPlacement().equals(
                        repeatB.optimizedPlacement()
                )
                && repeatA.moves().equals(
                        repeatB.moves()
                )
                && repeatA.evaluatedCandidates()
                == repeatB.evaluatedCandidates()
                && close(
                        repeatA.optimizedCost().totalCost(),
                        repeatB.optimizedCost().totalCost()
                ),
                "Deterministic optimization verified"
        );

        // ==============================================
        // REPORT EXPORT
        // ==============================================

        System.out.println(
                "\nPHASE 4: REPORT EXPORT"
        );

        List<Path> exported =
                optimizer.export(
                        result,
                        analysis,
                        OUTPUT_DIRECTORY
                );

        test(
                Arrays.equals(
                        oldNegotiatedSummary,
                        Files.readAllBytes(
                                negotiatedSummary
                        )
                )
                && Arrays.equals(
                        oldNegotiatedRoutes,
                        Files.readAllBytes(
                                negotiatedRoutes
                        )
                ),
                "Previous V14 routing reports preserved"
        );

        test(
                Arrays.equals(
                        oldCostSummary,
                        Files.readAllBytes(costSummary)
                ),
                "Previous placement cost reports preserved"
        );

        test(
                validExports(exported),
                "Six optimization reports exported"
        );

        // ==============================================
        // FINAL VERIFICATION REPORT
        // ==============================================

        System.out.println(
                "\n=========================================="
        );

        System.out.println(
                "ALL " + passedTests
                + " CONGESTION-AWARE PLACEMENT "
                + "TESTS PASSED!"
        );

        System.out.println(
                "=========================================="
        );

        System.out.println(
                "ALU PHYSICAL GATES: 119"
        );

        System.out.println(
                "ALU ELECTRICAL NETS: 130"
        );

        System.out.println(
                "PHYSICAL PIN ACCESS POINTS: 375"
        );

        System.out.println(
                "TOTAL PHYSICAL CELL AREA: 1017"
        );

        System.out.printf(
                Locale.US,
                "V14 ROUTING REFERENCE: %.4f%%%n",
                analysis.connectivityPercentage()
        );

        System.out.printf(
                Locale.US,
                "ORIGINAL PLACEMENT COST: %.8f%n",
                result.originalCost().totalCost()
        );

        System.out.printf(
                Locale.US,
                "OPTIMIZED PLACEMENT COST: %.8f%n",
                result.optimizedCost().totalCost()
        );

        System.out.printf(
                Locale.US,
                "PLACEMENT COST REDUCTION: %.4f%%%n",
                result.costReductionPercentage()
        );

        System.out.println(
                "ACCEPTED RELOCATIONS: "
                + result.relocationCount()
        );

        System.out.println(
                "ACCEPTED SWAPS: "
                + result.swapCount()
        );

        System.out.println(
                "REPOSITIONED GATES: "
                + result.movedGateCount()
        );

        System.out.println(
                "EVALUATED CANDIDATES: "
                + result.evaluatedCandidates()
        );

        System.out.println(
                "PLACEMENT LEGALITY: VERIFIED"
        );

        System.out.println(
                "PREVIOUS ROUTING: PRESERVED"
        );

        System.out.println(
                "OPTIMIZED ROUTING CONNECTIVITY: "
                + "NOT MEASURED"
        );

        System.out.println(
                "REPORTS EXPORTED: "
                + exported.size()
        );

        for (Path file : exported) {

            System.out.println(
                    "EXPORTED: " + file.getFileName()
            );
        }

        System.out.println(
                "REPORT DIRECTORY: "
                + OUTPUT_DIRECTORY
        );

        System.out.printf(
                Locale.US,
                "TOTAL EXECUTION TIME: %.3f seconds%n",
                elapsedMilliseconds(programStart)
                / 1000.0
        );

        System.out.println(
                "\nCONGESTION-AWARE PLACEMENT ENGINE READY!"
        );

        System.out.println(
                "DAY 16 STEP 3 COMPLETE!"
        );

        System.out.println(
                "NEXT: PlacementLegalizer.java"
        );

        System.out.println(
                "=========================================="
        );
    }
}