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

public final class PlacementLegalizer {

    public static final String VERSION = "V15";

    private static final Path EDA_DIRECTORY = Path.of(
            System.getProperty("user.home"),
            "Documents",
            "SiliconRoute_EDA"
    );

    private static final Path OUTPUT_DIRECTORY =
            EDA_DIRECTORY.resolve(
                    "placement_legalization_reports"
            );

    private static int passedTests = 0;

    // ==================================================
    // LEGALIZATION OPTIONS
    // ==================================================

    public record Options(
            int maximumPasses,
            int candidatesPerGate,
            int maximumEvaluations,
            int rowChangePenalty
    ) {

        public Options {

            if (maximumPasses <= 0
                    || candidatesPerGate <= 0
                    || maximumEvaluations <= 0
                    || rowChangePenalty <= 0) {

                throw new IllegalArgumentException(
                        "Invalid legalization options"
                );
            }
        }

        public static Options defaults() {

            return new Options(
                    3,
                    8,
                    300,
                    2
            );
        }
    }

    // ==================================================
    // REQUESTED GATE LOCATION
    // ==================================================

    public record Request(
            String instanceName,
            int x,
            int y,
            int row
    ) {

        public Request {

            Objects.requireNonNull(instanceName);

            if (instanceName.isBlank()) {

                throw new IllegalArgumentException(
                        "Empty gate instance name"
                );
            }
        }
    }

    // ==================================================
    // VIOLATION TYPES
    // ==================================================

    public enum ViolationType {

        OUTSIDE_CORE,

        INVALID_ROW,

        ROW_ALIGNMENT,

        OVERLAP,

        CELL_SPACING,

        COST_MODEL_VIOLATION
    }

    // ==================================================
    // VIOLATION RECORD
    // ==================================================

    public record Violation(
            ViolationType type,
            String firstGate,
            String secondGate,
            String description
    ) {
    }

    // ==================================================
    // MOVE TYPES
    // ==================================================

    public enum MoveType {

        RELOCATION,

        SAME_SIZE_SWAP
    }

    // ==================================================
    // CANDIDATE RECORD
    // ==================================================

    private record Candidate(
            MoveType type,
            String target,
            String partner,
            int x,
            int y,
            int row,
            long improvement
    ) {
    }

    // ==================================================
    // LEGALIZATION TRANSACTION
    // ==================================================

    public record Transaction(
            int pass,
            MoveType type,
            String target,
            String partner,
            int originalX,
            int originalY,
            int originalRow,
            int newX,
            int newY,
            int newRow,
            long previousDistance,
            long newDistance
    ) {

        public long improvement() {

            return previousDistance - newDistance;
        }
    }

    // ==================================================
    // FINAL LEGALIZATION STATUS
    // ==================================================

    public enum Status {

        ALREADY_LEGAL,

        LEGALIZED,

        REFERENCE_RETAINED
    }

    // ==================================================
    // IMMUTABLE LEGALIZATION RESULT
    // ==================================================

    public record Result(
            Status status,
            List<Request> requests,
            List<PlacedGate> referencePlacement,
            List<PlacedGate> legalizedPlacement,
            List<Violation> inputViolations,
            List<Transaction> transactions,
            CostResult finalCost,
            long referenceDistance,
            long finalDistance,
            int evaluations,
            int completedPasses,
            boolean evaluationLimitReached,
            double elapsedMilliseconds
    ) {

        public Result {

            requests = List.copyOf(requests);

            referencePlacement =
                    List.copyOf(referencePlacement);

            legalizedPlacement =
                    List.copyOf(legalizedPlacement);

            inputViolations =
                    List.copyOf(inputViolations);

            transactions =
                    List.copyOf(transactions);
        }

        public boolean isLegal() {

            return finalCost.isLegal();
        }

        public long distanceImprovement() {

            return referenceDistance - finalDistance;
        }

        public long violationCount(
                ViolationType type
        ) {

            return inputViolations.stream()
                    .filter(v -> v.type() == type)
                    .count();
        }

        public long correctedRequestCount() {

            Map<String, Request> index =
                    indexRequests(requests);

            return legalizedPlacement.stream()
                    .filter(gate -> {

                        Request request =
                                index.get(
                                        gate.instanceName()
                                );

                        return gate.x() != request.x()
                                || gate.y() != request.y()
                                || gate.rowIndex()
                                != request.row();
                    })
                    .count();
        }
    }

    // ==================================================
    // CONVERT PLACEMENT INTO REQUESTS
    // ==================================================

    public static List<Request> toRequests(
            List<PlacedGate> placement
    ) {

        List<Request> requests =
                new ArrayList<>();

        for (PlacedGate gate : placement) {

            requests.add(
                    new Request(
                            gate.instanceName(),
                            gate.x(),
                            gate.y(),
                            gate.rowIndex()
                    )
            );
        }

        return List.copyOf(requests);
    }

    // ==================================================
    // INDEX UTILITIES
    // ==================================================

    private static Map<String, PlacedGate> indexPlacement(
            List<PlacedGate> placement
    ) {

        Map<String, PlacedGate> index =
                new LinkedHashMap<>();

        for (PlacedGate gate : placement) {

            if (index.putIfAbsent(
                    gate.instanceName(),
                    gate
            ) != null) {

                throw new IllegalArgumentException(
                        "Duplicate placed gate: "
                        + gate.instanceName()
                );
            }
        }

        return index;
    }

    private static Map<String, Request> indexRequests(
            List<Request> requests
    ) {

        Map<String, Request> index =
                new LinkedHashMap<>();

        for (Request request : requests) {

            if (index.putIfAbsent(
                    request.instanceName(),
                    request
            ) != null) {

                throw new IllegalArgumentException(
                        "Duplicate requested gate: "
                        + request.instanceName()
                );
            }
        }

        return index;
    }

    // ==================================================
    // VALIDATE REQUEST INVENTORY
    // ==================================================

    private static void validateInventory(
            List<Request> requests,
            List<PlacedGate> reference
    ) {

        Map<String, Request> requested =
                indexRequests(requests);

        Map<String, PlacedGate> expected =
                indexPlacement(reference);

        if (!requested.keySet().equals(
                expected.keySet())) {

            throw new IllegalArgumentException(
                    "Requested gate inventory does not "
                    + "match the reference placement"
            );
        }
    }

    // ==================================================
    // ANALYZE REQUESTED GEOMETRY
    // ==================================================

    public List<Violation> analyzeViolations(
            List<Request> requests,
            List<PlacedGate> reference,
            FloorplanConfig floorplan
    ) {

        validateInventory(
                requests,
                reference
        );

        Map<String, PlacedGate> dimensions =
                indexPlacement(reference);

        List<Violation> violations =
                new ArrayList<>();

        int spacing =
                floorplan.getCellSpacing();

        // ==============================================
        // INDIVIDUAL CELL VIOLATIONS
        // ==============================================

        for (Request request : requests) {

            PlacedGate gate =
                    dimensions.get(
                            request.instanceName()
                    );

            boolean safeCoordinates =
                    request.x() >= 0
                    && request.y() >= 0
                    && (long) request.x()
                    + gate.width()
                    <= floorplan.getDieWidth()
                    && (long) request.y()
                    + gate.height()
                    <= floorplan.getDieHeight();

            if (!safeCoordinates
                    || !floorplan.isInsideCore(
                            request.x(),
                            request.y(),
                            gate.width(),
                            gate.height())) {

                violations.add(
                        new Violation(
                                ViolationType.OUTSIDE_CORE,
                                request.instanceName(),
                                "",
                                "Requested cell extends "
                                + "outside the core"
                        )
                );
            }

            boolean rowFound = false;

            for (var row :
                    floorplan.getPlacementRows()) {

                if (row.index() != request.row()) {

                    continue;
                }

                rowFound = true;

                if (!safeCoordinates
                        || request.y() != row.y()
                        || !floorplan.isInsidePlacementRow(
                                row.index(),
                                request.x(),
                                request.y(),
                                gate.width(),
                                gate.height())) {

                    violations.add(
                            new Violation(
                                    ViolationType.ROW_ALIGNMENT,
                                    request.instanceName(),
                                    "",
                                    "Cell is not aligned "
                                    + "with its placement row"
                            )
                    );
                }

                break;
            }

            if (!rowFound) {

                violations.add(
                        new Violation(
                                ViolationType.INVALID_ROW,
                                request.instanceName(),
                                "",
                                "Requested row does not exist"
                        )
                );
            }
        }

        // ==============================================
        // PAIRWISE OVERLAP AND SPACING
        // ==============================================

        for (int i = 0; i < requests.size(); i++) {

            Request a = requests.get(i);

            PlacedGate ga =
                    dimensions.get(
                            a.instanceName()
                    );

            for (int j = i + 1;
                    j < requests.size();
                    j++) {

                Request b = requests.get(j);

                PlacedGate gb =
                        dimensions.get(
                                b.instanceName()
                        );

                boolean overlapX =
                        (long) a.x()
                        < (long) b.x() + gb.width()
                        && (long) b.x()
                        < (long) a.x() + ga.width();

                boolean overlapY =
                        (long) a.y()
                        < (long) b.y() + gb.height()
                        && (long) b.y()
                        < (long) a.y() + ga.height();

                if (overlapX && overlapY) {

                    violations.add(
                            new Violation(
                                    ViolationType.OVERLAP,
                                    a.instanceName(),
                                    b.instanceName(),
                                    "Physical rectangles overlap"
                            )
                    );

                    continue;
                }

                if (a.row() == b.row()
                        && overlapY) {

                    long gap = Math.max(
                            (long) b.x()
                            - ((long) a.x() + ga.width()),
                            (long) a.x()
                            - ((long) b.x() + gb.width())
                    );

                    if (gap < spacing) {

                        violations.add(
                                new Violation(
                                        ViolationType.CELL_SPACING,
                                        a.instanceName(),
                                        b.instanceName(),
                                        "Horizontal spacing "
                                        + gap
                                        + " is below "
                                        + spacing
                                )
                        );
                    }
                }
            }
        }

        return List.copyOf(violations);
    }

    // ==================================================
    // DISPLACEMENT OBJECTIVE
    // ==================================================

    private static long distance(
            int x,
            int y,
            int row,
            Request request,
            Options options
    ) {

        long value =
                Math.abs((long) x - request.x())
                + Math.abs((long) y - request.y());

        if (row != request.row()) {

            value += options.rowChangePenalty();
        }

        return value;
    }

    private static long distance(
            PlacedGate gate,
            Request request,
            Options options
    ) {

        return distance(
                gate.x(),
                gate.y(),
                gate.rowIndex(),
                request,
                options
        );
    }

    private static long totalDistance(
            List<PlacedGate> placement,
            Map<String, Request> requests,
            Options options
    ) {

        long total = 0;

        for (PlacedGate gate : placement) {

            total += distance(
                    gate,
                    requests.get(gate.instanceName()),
                    options
            );
        }

        return total;
    }

    // ==================================================
    // CONSTRUCT REQUESTED PLACEMENT
    // ==================================================

    private static List<PlacedGate> materialize(
            List<Request> requests,
            List<PlacedGate> reference
    ) {

        Map<String, Request> index =
                indexRequests(requests);

        List<PlacedGate> result =
                new ArrayList<>();

        for (PlacedGate gate : reference) {

            Request request =
                    index.get(gate.instanceName());

            result.add(
                    new PlacedGate(
                            gate.instanceName(),
                            gate.gateType(),
                            gate.width(),
                            gate.height(),
                            request.x(),
                            request.y(),
                            request.row()
                    )
            );
        }

        return List.copyOf(result);
    }

    // ==================================================
    // PUBLIC LEGALIZATION ENTRY POINT
    // ==================================================

    public Result legalize(
            PlacementCostModel model,
            List<Request> requests,
            List<PlacedGate> reference
    ) {

        return legalize(
                model,
                requests,
                reference,
                Options.defaults()
        );
    }

    // ==================================================
    // MAIN LEGALIZATION ENGINE
    // ==================================================

    public Result legalize(
            PlacementCostModel model,
            List<Request> requests,
            List<PlacedGate> reference,
            Options options
    ) {

        Objects.requireNonNull(model);
        Objects.requireNonNull(requests);
        Objects.requireNonNull(reference);
        Objects.requireNonNull(options);

        long start = System.nanoTime();

        requests = List.copyOf(requests);

        reference = List.copyOf(reference);

        validateInventory(requests, reference);

        Map<String, Request> desired =
                indexRequests(requests);

        CostResult referenceCost =
                model.evaluate(reference);

        if (!referenceCost.isLegal()) {

            throw new IllegalArgumentException(
                    "Legalization requires a legal reference"
            );
        }

        List<Violation> violations =
                new ArrayList<>(
                        analyzeViolations(
                                requests,
                                reference,
                                model.getFloorplan()
                        )
                );

        long referenceDistance =
                totalDistance(
                        reference,
                        desired,
                        options
                );

        int evaluations = 0;

        // ==============================================
        // FAST PATH: ALREADY LEGAL
        // ==============================================

        if (violations.isEmpty()) {

            List<PlacedGate> direct =
                    materialize(
                            requests,
                            reference
                    );

            CostResult directCost =
                    model.evaluate(direct);

            evaluations++;

            if (directCost.isLegal()) {

                return new Result(
                        Status.ALREADY_LEGAL,
                        requests,
                        reference,
                        direct,
                        violations,
                        List.of(),
                        directCost,
                        referenceDistance,
                        0,
                        evaluations,
                        0,
                        evaluations
                                >= options.maximumEvaluations(),
                        elapsed(start)
                );
            }

            for (var violation :
                    directCost.violations()) {

                violations.add(
                        new Violation(
                                ViolationType.COST_MODEL_VIOLATION,
                                "",
                                "",
                                String.valueOf(violation)
                        )
                );
            }
        }

        // ==============================================
        // START FROM TRUSTED LEGAL STATE
        // ==============================================

        List<PlacedGate> current = reference;

        CostResult currentCost = referenceCost;

        long currentDistance =
                referenceDistance;

        List<Transaction> transactions =
                new ArrayList<>();

        int completedPasses = 0;

        // ==============================================
        // BOUNDED LEGALIZATION PASSES
        // ==============================================

        for (int pass = 1;
                pass <= options.maximumPasses();
                pass++) {

            if (evaluations
                    >= options.maximumEvaluations()) {

                break;
            }

            if (currentDistance == 0) {

                break;
            }

            completedPasses++;

            int acceptedThisPass = 0;

            List<PlacedGate> ordered =
                    new ArrayList<>(current);

            ordered.sort(
                    Comparator
                            .comparingLong(
                                    (PlacedGate gate) ->
                                            distance(
                                                    gate,
                                                    desired.get(
                                                            gate.instanceName()
                                                    ),
                                                    options
                                            )
                            )
                            .reversed()
                            .thenComparing(
                                    PlacedGate::instanceName
                            )
            );

            for (PlacedGate orderedGate : ordered) {

                if (evaluations
                        >= options.maximumEvaluations()) {

                    break;
                }

                PlacedGate target =
                        indexPlacement(current)
                                .get(
                                        orderedGate.instanceName()
                                );

                Request request =
                        desired.get(
                                target.instanceName()
                        );

                if (distance(
                        target,
                        request,
                        options
                ) == 0) {

                    continue;
                }

                List<Candidate> candidates =
                        generateCandidates(
                                target,
                                current,
                                desired,
                                model.getFloorplan(),
                                options
                        );

                int candidateCount = Math.min(
                        candidates.size(),
                        options.candidatesPerGate()
                );

                for (int i = 0;
                        i < candidateCount;
                        i++) {

                    if (evaluations
                            >= options.maximumEvaluations()) {

                        break;
                    }

                    Candidate candidate =
                            candidates.get(i);

                    List<PlacedGate> proposed =
                            apply(
                                    current,
                                    candidate
                            );

                    long proposedDistance =
                            totalDistance(
                                    proposed,
                                    desired,
                                    options
                            );

                    if (proposedDistance
                            >= currentDistance) {

                        continue;
                    }

                    CostResult proposedCost =
                            model.evaluate(proposed);

                    evaluations++;

                    if (!proposedCost.isLegal()) {

                        continue;
                    }

                    PlacedGate updated =
                            indexPlacement(proposed)
                                    .get(
                                            target.instanceName()
                                    );

                    transactions.add(
                            new Transaction(
                                    pass,
                                    candidate.type(),
                                    target.instanceName(),
                                    candidate.partner(),
                                    target.x(),
                                    target.y(),
                                    target.rowIndex(),
                                    updated.x(),
                                    updated.y(),
                                    updated.rowIndex(),
                                    currentDistance,
                                    proposedDistance
                            )
                    );

                    current =
                            List.copyOf(proposed);

                    currentCost = proposedCost;

                    currentDistance =
                            proposedDistance;

                    acceptedThisPass++;

                    break;
                }
            }

            if (acceptedThisPass == 0) {

                break;
            }
        }

        // ==============================================
        // FINAL SAFETY CHECK
        // ==============================================

        if (!currentCost.isLegal()) {

            throw new IllegalStateException(
                    "Illegal placement escaped repair"
            );
        }

        if (currentDistance > referenceDistance) {

            throw new IllegalStateException(
                    "Legalization displacement increased"
            );
        }

        Status status = transactions.isEmpty()
                ? Status.REFERENCE_RETAINED
                : Status.LEGALIZED;

        return new Result(
                status,
                requests,
                reference,
                current,
                violations,
                transactions,
                currentCost,
                referenceDistance,
                currentDistance,
                evaluations,
                completedPasses,
                evaluations
                        >= options.maximumEvaluations(),
                elapsed(start)
        );
    }

    // ==================================================
    // GENERATE LEGALIZATION CANDIDATES
    // ==================================================

    private static List<Candidate> generateCandidates(
            PlacedGate target,
            List<PlacedGate> current,
            Map<String, Request> requests,
            FloorplanConfig floorplan,
            Options options
    ) {

        Map<String, Candidate> unique =
                new LinkedHashMap<>();

        Request desired =
                requests.get(target.instanceName());

        long originalDistance =
                distance(
                        target,
                        desired,
                        options
                );

        int spacing =
                floorplan.getCellSpacing();

        // ==============================================
        // FREE-SPACE SEARCH
        // ==============================================

        for (var row :
                floorplan.getPlacementRows()) {

            if (row.height() < target.height()
                    || row.width() < target.width()) {

                continue;
            }

            List<PlacedGate> occupied =
                    new ArrayList<>();

            for (PlacedGate gate : current) {

                if (!gate.instanceName().equals(
                        target.instanceName())
                        && gate.rowIndex() == row.index()) {

                    occupied.add(gate);
                }
            }

            occupied.sort(
                    Comparator.comparingInt(
                            PlacedGate::x
                    )
            );

            int cursor = row.x();

            int right =
                    row.x() + row.width();

            for (int i = 0;
                    i <= occupied.size();
                    i++) {

                int gapRight =
                        i < occupied.size()
                        ? occupied.get(i).x() - spacing
                        : right;

                int minimumX =
                        Math.max(cursor, row.x());

                int maximumX =
                        gapRight - target.width();

                if (minimumX <= maximumX) {

                    int nearestX =
                            Math.max(
                                    minimumX,
                                    Math.min(
                                            maximumX,
                                            desired.x()
                                    )
                            );

                    int[] candidates = {

                            nearestX,

                            minimumX,

                            maximumX,

                            minimumX
                            + (maximumX - minimumX) / 2
                    };

                    for (int x : candidates) {

                        int y = row.y();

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

                        long improvement =
                                originalDistance
                                - distance(
                                        x,
                                        y,
                                        row.index(),
                                        desired,
                                        options
                                );

                        if (improvement <= 0) {

                            continue;
                        }

                        Candidate candidate =
                                new Candidate(
                                        MoveType.RELOCATION,
                                        target.instanceName(),
                                        "",
                                        x,
                                        y,
                                        row.index(),
                                        improvement
                                );

                        String key =
                                "MOVE:"
                                + row.index()
                                + ":"
                                + x;

                        unique.putIfAbsent(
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

        // ==============================================
        // SAME-SIZE SWAP SEARCH
        // ==============================================

        for (PlacedGate partner : current) {

            if (partner.instanceName().equals(
                    target.instanceName())) {

                continue;
            }

            if (target.width() != partner.width()
                    || target.height()
                    != partner.height()) {

                continue;
            }

            Request partnerRequest =
                    requests.get(
                            partner.instanceName()
                    );

            long previous =
                    originalDistance
                    + distance(
                            partner,
                            partnerRequest,
                            options
                    );

            long proposed =
                    distance(
                            partner.x(),
                            partner.y(),
                            partner.rowIndex(),
                            desired,
                            options
                    )
                    + distance(
                            target.x(),
                            target.y(),
                            target.rowIndex(),
                            partnerRequest,
                            options
                    );

            long improvement =
                    previous - proposed;

            if (improvement <= 0) {

                continue;
            }

            Candidate candidate =
                    new Candidate(
                            MoveType.SAME_SIZE_SWAP,
                            target.instanceName(),
                            partner.instanceName(),
                            partner.x(),
                            partner.y(),
                            partner.rowIndex(),
                            improvement
                    );

            unique.putIfAbsent(
                    "SWAP:" + partner.instanceName(),
                    candidate
            );
        }

        List<Candidate> ordered =
                new ArrayList<>(
                        unique.values()
                );

        ordered.sort(
                Comparator
                        .comparingLong(
                                Candidate::improvement
                        )
                        .reversed()
                        .thenComparingInt(
                                Candidate::row
                        )
                        .thenComparingInt(
                                Candidate::x
                        )
                        .thenComparing(
                                Candidate::partner
                        )
        );

        return ordered;
    }

    // ==================================================
    // APPLY IMMUTABLE CANDIDATE
    // ==================================================

    private static List<PlacedGate> apply(
            List<PlacedGate> placement,
            Candidate candidate
    ) {

        return switch (candidate.type()) {

            case RELOCATION ->
                    PlacementCostModel.moveGate(
                            placement,
                            candidate.target(),
                            candidate.x(),
                            candidate.y(),
                            candidate.row()
                    );

            case SAME_SIZE_SWAP ->
                    PlacementCostModel.swapSameSize(
                            placement,
                            candidate.target(),
                            candidate.partner()
                    );
        };
    }

    // ==================================================
    // CSV READER
    // ==================================================

    private static List<String> parseCsvLine(
            String line
    ) {

        List<String> values =
                new ArrayList<>();

        StringBuilder current =
                new StringBuilder();

        boolean quoted = false;

        for (int i = 0; i < line.length(); i++) {

            char c = line.charAt(i);

            if (c == '"') {

                if (quoted
                        && i + 1 < line.length()
                        && line.charAt(i + 1) == '"') {

                    current.append('"');

                    i++;

                } else {

                    quoted = !quoted;
                }

            } else if (c == ',' && !quoted) {

                values.add(current.toString());

                current.setLength(0);

            } else {

                current.append(c);
            }
        }

        if (quoted) {

            throw new IllegalArgumentException(
                    "Malformed CSV record"
            );
        }

        values.add(current.toString());

        return values;
    }

    // ==================================================
    // IMPORT STEP 3 OPTIMIZED PLACEMENT
    // ==================================================

    public static List<PlacedGate> loadPlacement(
            Path file,
            List<PlacedGate> expectedInventory
    ) throws IOException {

        List<String> lines =
                Files.readAllLines(
                        file,
                        StandardCharsets.UTF_8
                );

        if (lines.isEmpty()) {

            throw new IOException(
                    "Empty placement CSV"
            );
        }

        List<String> expectedHeader = List.of(
                "Instance_Name",
                "Gate_Type",
                "X",
                "Y",
                "Width",
                "Height",
                "Row"
        );

        if (!parseCsvLine(lines.get(0))
                .equals(expectedHeader)) {

            throw new IOException(
                    "Unexpected placement CSV header"
            );
        }

        Map<String, PlacedGate> expected =
                indexPlacement(expectedInventory);

        Map<String, PlacedGate> loaded =
                new LinkedHashMap<>();

        for (int i = 1; i < lines.size(); i++) {

            if (lines.get(i).isBlank()) {

                continue;
            }

            List<String> values =
                    parseCsvLine(lines.get(i));

            if (values.size() != 7) {

                throw new IOException(
                        "Invalid placement CSV row "
                        + (i + 1)
                );
            }

            String name = values.get(0);

            PlacedGate original =
                    expected.get(name);

            if (original == null) {

                throw new IOException(
                        "Unknown physical gate: " + name
                );
            }

            int x =
                    Integer.parseInt(values.get(2));

            int y =
                    Integer.parseInt(values.get(3));

            int width =
                    Integer.parseInt(values.get(4));

            int height =
                    Integer.parseInt(values.get(5));

            int row =
                    Integer.parseInt(values.get(6));

            if (width != original.width()
                    || height != original.height()
                    || !values.get(1).equals(
                            String.valueOf(
                                    original.gateType()
                            )
                    )) {

                throw new IOException(
                        "Gate dimensions or type changed: "
                        + name
                );
            }

            PlacedGate gate =
                    new PlacedGate(
                            name,
                            original.gateType(),
                            width,
                            height,
                            x,
                            y,
                            row
                    );

            if (loaded.putIfAbsent(
                    name,
                    gate
            ) != null) {

                throw new IOException(
                        "Duplicate gate in CSV: " + name
                );
            }
        }

        if (!loaded.keySet().equals(
                expected.keySet())) {

            throw new IOException(
                    "Placement CSV inventory mismatch"
            );
        }

        List<PlacedGate> result =
                new ArrayList<>();

        for (PlacedGate original :
                expectedInventory) {

            result.add(
                    loaded.get(
                            original.instanceName()
                    )
            );
        }

        return List.copyOf(result);
    }

    // ==================================================
    // CREATE DELIBERATELY INVALID TEST REQUESTS
    // ==================================================

    private static List<Request> replaceRequest(
            List<Request> requests,
            Request replacement
    ) {

        List<Request> result =
                new ArrayList<>();

        boolean found = false;

        for (Request request : requests) {

            if (request.instanceName().equals(
                    replacement.instanceName())) {

                result.add(replacement);

                found = true;

            } else {

                result.add(request);
            }
        }

        if (!found) {

            throw new IllegalArgumentException(
                    "Unknown requested gate"
            );
        }

        return List.copyOf(result);
    }

    private static List<Request> overlapRequests(
            List<PlacedGate> placement
    ) {

        PlacedGate a = placement.get(0);

        PlacedGate b = placement.get(1);

        return replaceRequest(
                toRequests(placement),
                new Request(
                        b.instanceName(),
                        a.x(),
                        a.y(),
                        a.rowIndex()
                )
        );
    }

    private static List<Request> outsideRequests(
            List<PlacedGate> placement
    ) {

        PlacedGate gate = placement.get(0);

        return replaceRequest(
                toRequests(placement),
                new Request(
                        gate.instanceName(),
                        -5,
                        -7,
                        gate.rowIndex()
                )
        );
    }

    private static List<Request> alignmentRequests(
            List<PlacedGate> placement
    ) {

        PlacedGate gate = placement.get(0);

        return replaceRequest(
                toRequests(placement),
                new Request(
                        gate.instanceName(),
                        gate.x(),
                        gate.y() + 1,
                        gate.rowIndex()
                )
        );
    }

    private static List<Request> spacingRequests(
            List<PlacedGate> placement,
            FloorplanConfig floorplan
    ) {

        if (floorplan.getCellSpacing() <= 0) {

            throw new IllegalStateException(
                    "Spacing test requires positive spacing"
            );
        }

        List<PlacedGate> ordered =
                new ArrayList<>(placement);

        ordered.sort(
                Comparator
                        .comparingInt(
                                PlacedGate::rowIndex
                        )
                        .thenComparingInt(
                                PlacedGate::x
                        )
        );

        for (int i = 1; i < ordered.size(); i++) {

            PlacedGate left =
                    ordered.get(i - 1);

            PlacedGate right =
                    ordered.get(i);

            if (left.rowIndex()
                    != right.rowIndex()) {

                continue;
            }

            return replaceRequest(
                    toRequests(placement),
                    new Request(
                            right.instanceName(),
                            left.x() + left.width(),
                            left.y(),
                            right.rowIndex()
                    )
            );
        }

        throw new IllegalStateException(
                "No neighboring cells for spacing test"
        );
    }

    private static List<Request> stressRequests(
            List<PlacedGate> placement
    ) {

        List<Request> requests =
                new ArrayList<>();

        PlacedGate anchor =
                placement.get(0);

        for (int i = 0;
                i < placement.size();
                i++) {

            PlacedGate gate =
                    placement.get(i);

            if (i > 0 && i % 11 == 0) {

                requests.add(
                        new Request(
                                gate.instanceName(),
                                anchor.x(),
                                anchor.y(),
                                anchor.rowIndex()
                        )
                );

            } else if (i % 17 == 0) {

                requests.add(
                        new Request(
                                gate.instanceName(),
                                -3,
                                gate.y(),
                                gate.rowIndex()
                        )
                );

            } else if (i % 19 == 0) {

                requests.add(
                        new Request(
                                gate.instanceName(),
                                gate.x(),
                                gate.y() + 1,
                                gate.rowIndex()
                        )
                );

            } else if (i % 23 == 0) {

                requests.add(
                        new Request(
                                gate.instanceName(),
                                gate.x(),
                                gate.y(),
                                9999
                        )
                );

            } else {

                requests.add(
                        new Request(
                                gate.instanceName(),
                                gate.x(),
                                gate.y(),
                                gate.rowIndex()
                        )
                );
            }
        }

        return List.copyOf(requests);
    }

    // ==================================================
    // GENERAL UTILITIES
    // ==================================================

    private static double elapsed(long start) {

        return (System.nanoTime() - start)
                / 1_000_000.0;
    }

    private static long area(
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
            List<PlacedGate> first,
            List<PlacedGate> second
    ) {

        Map<String, PlacedGate> a =
                indexPlacement(first);

        Map<String, PlacedGate> b =
                indexPlacement(second);

        if (!a.keySet().equals(b.keySet())) {

            return false;
        }

        for (String name : a.keySet()) {

            PlacedGate ga = a.get(name);

            PlacedGate gb = b.get(name);

            if (ga.width() != gb.width()
                    || ga.height() != gb.height()
                    || !Objects.equals(
                            ga.gateType(),
                            gb.gateType()
                    )) {

                return false;
            }
        }

        return true;
    }

    private static boolean independentValidation(
            Result result,
            YosysDesign design,
            PlacementCostModel model
    ) {

        return result.isLegal()
                && RealGatePlacer.validatePlacement(
                        design,
                        model.getFloorplan(),
                        result.legalizedPlacement()
                ).isEmpty();
    }

    // ==================================================
    // CSV EXPORT UTILITIES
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

            output.append(csv(values[i]));
        }

        output.append('\n');
    }

    private static Path write(
            Path directory,
            String name,
            String content
    ) throws IOException {

        Path file =
                directory.resolve(name);

        Files.writeString(
                file,
                content,
                StandardCharsets.UTF_8
        );

        return file;
    }

    private static String placementCsv(
            List<PlacedGate> placement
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

        for (PlacedGate gate : placement) {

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
    // BUILD FINAL SUMMARY
    // ==================================================

    public String createSummary(
            Result real,
            Result stress,
            Map<String, Result> scenarios
    ) {

        StringBuilder report =
                new StringBuilder();

        report.append(
                "==========================================\n"
        );

        report.append(
                "SILICONROUTE V15 - PLACEMENT LEGALIZER\n"
        );

        report.append(
                "==========================================\n\n"
        );

        report.append(
                "Module: alu_4bit\n"
        );

        report.append(
                "V14 routing reference: 46.1224%\n"
        );

        report.append("Physical cells: ")
                .append(
                        real.legalizedPlacement().size()
                )
                .append('\n');

        report.append("Total cell area: ")
                .append(
                        area(real.legalizedPlacement())
                )
                .append('\n');

        report.append(
                "\nREAL OPTIMIZED PLACEMENT\n"
        );

        report.append(
                "------------------------------------------\n"
        );

        report.append("Status: ")
                .append(real.status())
                .append('\n');

        report.append("Input violations: ")
                .append(real.inputViolations().size())
                .append('\n');

        report.append("Corrected gate requests: ")
                .append(real.correctedRequestCount())
                .append('\n');

        report.append("Placement legality: ")
                .append(
                        real.isLegal()
                                ? "PASSED"
                                : "FAILED"
                )
                .append('\n');

        report.append(
                "\nSYNTHETIC ALU STRESS TEST\n"
        );

        report.append(
                "------------------------------------------\n"
        );

        report.append("Status: ")
                .append(stress.status())
                .append('\n');

        for (ViolationType type :
                ViolationType.values()) {

            report.append(type)
                    .append(": ")
                    .append(
                            stress.violationCount(type)
                    )
                    .append('\n');
        }

        report.append("Total input violations: ")
                .append(
                        stress.inputViolations().size()
                )
                .append('\n');

        report.append("Reference distance score: ")
                .append(stress.referenceDistance())
                .append('\n');

        report.append("Final distance score: ")
                .append(stress.finalDistance())
                .append('\n');

        report.append("Distance improvement: ")
                .append(stress.distanceImprovement())
                .append('\n');

        report.append("Accepted repair transactions: ")
                .append(
                        stress.transactions().size()
                )
                .append('\n');

        report.append("Corrected gate requests: ")
                .append(
                        stress.correctedRequestCount()
                )
                .append('\n');

        report.append("Candidate evaluations: ")
                .append(stress.evaluations())
                .append('\n');

        report.append("Completed passes: ")
                .append(stress.completedPasses())
                .append('\n');

        report.append("Final legality: ")
                .append(
                        stress.isLegal()
                                ? "PASSED"
                                : "FAILED"
                )
                .append('\n');

        report.append(
                "\nSCENARIO RESULTS\n"
        );

        report.append(
                "------------------------------------------\n"
        );

        for (var entry : scenarios.entrySet()) {

            Result result = entry.getValue();

            report.append(entry.getKey())
                    .append(" | Violations=")
                    .append(
                            result.inputViolations().size()
                    )
                    .append(" | Final legal=")
                    .append(result.isLegal())
                    .append(" | Status=")
                    .append(result.status())
                    .append('\n');
        }

        report.append(
                "\nOriginal optimized layout: PRESERVED\n"
        );

        report.append(
                "Synthetic stress layout: EXPORTED SEPARATELY\n"
        );

        report.append(
                "Repair objective: Distance to requested sites\n"
        );

        report.append(
                "Global minimum displacement: NOT GUARANTEED\n"
        );

        report.append(
                "Previous V14 routing: PRESERVED\n"
        );

        report.append(
                "New physical routing: NOT PERFORMED\n"
        );

        report.append(
                "Manufacturing sign-off: NOT PERFORMED\n"
        );

        return report.toString();
    }

    // ==================================================
    // EXPORT SEVEN REPORTS
    // ==================================================

    public List<Path> export(
            Result real,
            Result stress,
            Map<String, Result> scenarios,
            Path directory
    ) throws IOException {

        Files.createDirectories(directory);

        List<Path> files =
                new ArrayList<>();

        // FILE 1: SUMMARY

        files.add(
                write(
                        directory,
                        "alu_legalization_summary.txt",
                        createSummary(
                                real,
                                stress,
                                scenarios
                        )
                )
        );

        // FILE 2: REAL LEGALIZED PLACEMENT

        files.add(
                write(
                        directory,
                        "alu_legalized_placement.csv",
                        placementCsv(
                                real.legalizedPlacement()
                        )
                )
        );

        // FILE 3: STRESS TEST PLACEMENT

        files.add(
                write(
                        directory,
                        "alu_stress_legalized_placement.csv",
                        placementCsv(
                                stress.legalizedPlacement()
                        )
                )
        );

        // FILE 4: STRESS DISPLACEMENT REPORT

        StringBuilder displacement =
                new StringBuilder();

        row(
                displacement,
                "Instance_Name",
                "Requested_X",
                "Requested_Y",
                "Requested_Row",
                "Legal_X",
                "Legal_Y",
                "Legal_Row",
                "Manhattan_Displacement",
                "Row_Changed"
        );

        Map<String, Request> desired =
                indexRequests(stress.requests());

        for (PlacedGate gate :
                stress.legalizedPlacement()) {

            Request request =
                    desired.get(
                            gate.instanceName()
                    );

            long manhattan =
                    Math.abs(
                            (long) gate.x() - request.x()
                    )
                    + Math.abs(
                            (long) gate.y() - request.y()
                    );

            row(
                    displacement,
                    gate.instanceName(),
                    request.x(),
                    request.y(),
                    request.row(),
                    gate.x(),
                    gate.y(),
                    gate.rowIndex(),
                    manhattan,
                    gate.rowIndex() != request.row()
            );
        }

        files.add(
                write(
                        directory,
                        "alu_legalization_displacement.csv",
                        displacement.toString()
                )
        );

        // FILE 5: TRANSACTIONS

        StringBuilder transactions =
                new StringBuilder();

        row(
                transactions,
                "Scenario",
                "Pass",
                "Move_Type",
                "Target",
                "Partner",
                "Original_X",
                "Original_Y",
                "Original_Row",
                "New_X",
                "New_Y",
                "New_Row",
                "Previous_Distance",
                "New_Distance",
                "Improvement"
        );

        for (var entry : scenarios.entrySet()) {

            for (Transaction transaction :
                    entry.getValue().transactions()) {

                row(
                        transactions,
                        entry.getKey(),
                        transaction.pass(),
                        transaction.type(),
                        transaction.target(),
                        transaction.partner(),
                        transaction.originalX(),
                        transaction.originalY(),
                        transaction.originalRow(),
                        transaction.newX(),
                        transaction.newY(),
                        transaction.newRow(),
                        transaction.previousDistance(),
                        transaction.newDistance(),
                        transaction.improvement()
                );
            }
        }

        files.add(
                write(
                        directory,
                        "alu_legalization_transactions.csv",
                        transactions.toString()
                )
        );

        // FILE 6: SCENARIO COMPARISON

        StringBuilder comparison =
                new StringBuilder();

        row(
                comparison,
                "Scenario",
                "Status",
                "Input_Violations",
                "Outside_Core",
                "Invalid_Row",
                "Row_Alignment",
                "Overlaps",
                "Spacing",
                "Reference_Distance",
                "Final_Distance",
                "Corrected_Requests",
                "Evaluations",
                "Transactions",
                "Final_Legal",
                "Elapsed_ms"
        );

        for (var entry : scenarios.entrySet()) {

            Result result = entry.getValue();

            row(
                    comparison,
                    entry.getKey(),
                    result.status(),
                    result.inputViolations().size(),
                    result.violationCount(
                            ViolationType.OUTSIDE_CORE
                    ),
                    result.violationCount(
                            ViolationType.INVALID_ROW
                    ),
                    result.violationCount(
                            ViolationType.ROW_ALIGNMENT
                    ),
                    result.violationCount(
                            ViolationType.OVERLAP
                    ),
                    result.violationCount(
                            ViolationType.CELL_SPACING
                    ),
                    result.referenceDistance(),
                    result.finalDistance(),
                    result.correctedRequestCount(),
                    result.evaluations(),
                    result.transactions().size(),
                    result.isLegal(),
                    result.elapsedMilliseconds()
            );
        }

        files.add(
                write(
                        directory,
                        "alu_legalization_scenarios.csv",
                        comparison.toString()
                )
        );

        // FILE 7: INPUT VIOLATIONS

        StringBuilder violations =
                new StringBuilder();

        row(
                violations,
                "Scenario",
                "Violation_Type",
                "First_Gate",
                "Second_Gate",
                "Description"
        );

        for (var entry : scenarios.entrySet()) {

            for (Violation violation :
                    entry.getValue().inputViolations()) {

                row(
                        violations,
                        entry.getKey(),
                        violation.type(),
                        violation.firstGate(),
                        violation.secondGate(),
                        violation.description()
                );
            }
        }

        files.add(
                write(
                        directory,
                        "alu_legalization_violations.csv",
                        violations.toString()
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

    private static boolean rejects(
            Runnable operation
    ) {

        try {

            operation.run();

            return false;

        } catch (
                IllegalArgumentException exception
        ) {

            return true;
        }
    }

    private static boolean immutable(
            Result result
    ) {

        try {

            result.legalizedPlacement().clear();

            return false;

        } catch (
                UnsupportedOperationException exception
        ) {

            return true;
        }
    }

    private static boolean verifyExports(
            List<Path> files
    ) throws IOException {

        if (files.size() != 7) {

            return false;
        }

        Set<Path> unique =
                new HashSet<>(files);

        if (unique.size() != 7) {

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

        long start = System.nanoTime();

        System.out.println(
                "=========================================="
        );

        System.out.println(
                "SILICONROUTE V15 - PLACEMENT LEGALIZER"
        );

        System.out.println(
                "DAY 16 - STEP 4"
        );

        System.out.println(
                "=========================================="
        );

        // ==============================================
        // PHASE 1: IMPORT REAL HARDWARE
        // ==============================================

        System.out.println(
                "\nPHASE 1: REAL ALU IMPORT"
        );

        Path optimizedFile =
                EDA_DIRECTORY.resolve(
                        "placement_optimization_reports"
                ).resolve(
                        "alu_congestion_aware_placement.csv"
                );

        Path previousRoutes =
                EDA_DIRECTORY.resolve(
                        "negotiated_reports"
                ).resolve(
                        "alu_negotiated_final_routes.csv"
                );

        Path previousCost =
                EDA_DIRECTORY.resolve(
                        "placement_cost_reports"
                ).resolve(
                        "alu_placement_cost_summary.txt"
                );

        byte[] optimizedSnapshot =
                Files.readAllBytes(optimizedFile);

        byte[] routingSnapshot =
                Files.readAllBytes(previousRoutes);

        byte[] costSnapshot =
                Files.readAllBytes(previousCost);

        YosysDesign alu =
                new YosysNetlistImporter()
                        .importNetlist(
                                EDA_DIRECTORY.resolve(
                                        "alu_4bit.json"
                                )
                        );

        DesignRoutingResult originalRouting =
                new MultiLayerRouter().route(alu);

        RoutingConfig config =
                originalRouting.getNetlist()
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

        List<PlacedGate> originalSnapshot =
                List.copyOf(
                        model.getOriginalPlacement()
                );

        var pinSnapshot =
                List.copyOf(
                        model.getPinTemplates()
                );

        List<PlacedGate> optimized =
                loadPlacement(
                        optimizedFile,
                        model.getOriginalPlacement()
                );

        test(
                analysis.connectedSinks() == 113
                        && analysis.failedSinks() == 132
                        && analysis.electricalNets() == 130,
                "Actual 46.1224% V14 ALU reference"
        );

        test(
                optimized.size() == 119
                        && sameInventory(
                                originalSnapshot,
                                optimized
                        ),
                "Step 3 optimized placement imported"
        );

        test(
                RealGatePlacer.validatePlacement(
                        alu,
                        model.getFloorplan(),
                        optimized
                ).isEmpty(),
                "Imported placement geometry verified"
        );

        test(
                model.evaluate(optimized).isLegal(),
                "Imported placement cost-model legality"
        );

        // ==============================================
        // PHASE 2: ACTUAL PLACEMENT LEGALIZATION
        // ==============================================

        System.out.println(
                "\nPHASE 2: REAL PLACEMENT LEGALIZATION"
        );

        PlacementLegalizer legalizer =
                new PlacementLegalizer();

        Options options =
                Options.defaults();

        Result real = legalizer.legalize(
                model,
                toRequests(optimized),
                optimized,
                options
        );

        test(
                real.status() == Status.ALREADY_LEGAL
                        && real.legalizedPlacement()
                                .equals(optimized),
                "Legal optimized placement preserved"
        );

        test(
                real.inputViolations().isEmpty()
                        && real.finalDistance() == 0,
                "No unnecessary placement modification"
        );

        // ==============================================
        // PHASE 3: OVERLAP CORRECTION
        // ==============================================

        System.out.println(
                "\nPHASE 3: OVERLAP CORRECTION"
        );

        Result overlap = legalizer.legalize(
                model,
                overlapRequests(optimized),
                optimized,
                options
        );

        test(
                overlap.violationCount(
                        ViolationType.OVERLAP
                ) > 0,
                "Injected overlap correctly detected"
        );

        test(
                independentValidation(
                        overlap,
                        alu,
                        model
                ),
                "Overlap corrected with legal placement"
        );

        // ==============================================
        // PHASE 4: BOUNDARY CORRECTION
        // ==============================================

        System.out.println(
                "\nPHASE 4: CORE BOUNDARY CORRECTION"
        );

        Result outside = legalizer.legalize(
                model,
                outsideRequests(optimized),
                optimized,
                options
        );

        test(
                outside.violationCount(
                        ViolationType.OUTSIDE_CORE
                ) > 0,
                "Outside-core request detected"
        );

        test(
                independentValidation(
                        outside,
                        alu,
                        model
                ),
                "Outside-core request legalized"
        );

        // ==============================================
        // PHASE 5: ROW ALIGNMENT
        // ==============================================

        System.out.println(
                "\nPHASE 5: ROW ALIGNMENT"
        );

        Result alignment = legalizer.legalize(
                model,
                alignmentRequests(optimized),
                optimized,
                options
        );

        test(
                alignment.violationCount(
                        ViolationType.ROW_ALIGNMENT
                ) > 0,
                "Incorrect row alignment detected"
        );

        test(
                independentValidation(
                        alignment,
                        alu,
                        model
                ),
                "Placement row alignment restored"
        );

        // ==============================================
        // PHASE 6: SPACING CORRECTION
        // ==============================================

        System.out.println(
                "\nPHASE 6: SPACING CORRECTION"
        );

        Result spacing = legalizer.legalize(
                model,
                spacingRequests(
                        optimized,
                        model.getFloorplan()
                ),
                optimized,
                options
        );

        test(
                spacing.violationCount(
                        ViolationType.CELL_SPACING
                ) > 0,
                "Horizontal spacing violation detected"
        );

        test(
                independentValidation(
                        spacing,
                        alu,
                        model
                ),
                "Required cell spacing restored"
        );

        // ==============================================
        // PHASE 7: COMBINED STRESS TEST
        // ==============================================

        System.out.println(
                "\nPHASE 7: 119-GATE ALU STRESS TEST"
        );

        List<Request> stressInput =
                stressRequests(optimized);

        Result stress = legalizer.legalize(
                model,
                stressInput,
                optimized,
                options
        );

        test(
                stress.inputViolations().size() > 1
                        && stress.violationCount(
                                ViolationType.INVALID_ROW
                        ) > 0,
                "Combined stress-test violations detected"
        );

        test(
                independentValidation(
                        stress,
                        alu,
                        model
                ),
                "Combined stress placement legalized"
        );

        Map<String, Result> scenarios =
                new LinkedHashMap<>();

        scenarios.put(
                "REAL_OPTIMIZED",
                real
        );

        scenarios.put(
                "OVERLAP",
                overlap
        );

        scenarios.put(
                "OUTSIDE_CORE",
                outside
        );

        scenarios.put(
                "ROW_ALIGNMENT",
                alignment
        );

        scenarios.put(
                "SPACING",
                spacing
        );

        scenarios.put(
                "COMBINED_STRESS",
                stress
        );

        test(
                scenarios.values().stream()
                        .allMatch(result ->
                                result.finalDistance()
                                <= result.referenceDistance()
                        ),
                "All legalization distances non-increasing"
        );

        // ==============================================
        // PHASE 8: SAFETY AND DETERMINISM
        // ==============================================

        System.out.println(
                "\nPHASE 8: SAFETY AND DETERMINISM"
        );

        Options limited =
                new Options(
                        1,
                        1,
                        1,
                        2
                );

        Result bounded = legalizer.legalize(
                model,
                stressInput,
                optimized,
                limited
        );

        test(
                bounded.evaluations() <= 1
                        && independentValidation(
                                bounded,
                                alu,
                                model
                        ),
                "Bounded search preserves legal fallback"
        );

        Result repeated = legalizer.legalize(
                model,
                overlapRequests(optimized),
                optimized,
                options
        );

        test(
                overlap.legalizedPlacement().equals(
                        repeated.legalizedPlacement()
                )
                && overlap.transactions().equals(
                        repeated.transactions()
                )
                && overlap.evaluations()
                == repeated.evaluations(),
                "Deterministic legalization verified"
        );

        List<Request> duplicate =
                new ArrayList<>(
                        toRequests(optimized)
                );

        duplicate.add(duplicate.get(0));

        test(
                rejects(() ->
                        legalizer.legalize(
                                model,
                                duplicate,
                                optimized,
                                options
                        )),
                "Duplicate gate request rejected"
        );

        List<Request> missing =
                new ArrayList<>(
                        toRequests(optimized)
                );

        missing.remove(0);

        test(
                rejects(() ->
                        legalizer.legalize(
                                model,
                                missing,
                                optimized,
                                options
                        )),
                "Missing gate request rejected"
        );

        test(
                immutable(stress),
                "Legalization results are immutable"
        );

        test(
                scenarios.values().stream()
                        .allMatch(result ->
                                sameInventory(
                                        optimized,
                                        result.legalizedPlacement()
                                )
                                && area(
                                        result.legalizedPlacement()
                                ) == 1017
                        ),
                "Gate inventory and cell area preserved"
        );

        test(
                originalSnapshot.equals(
                        model.getOriginalPlacement()
                )
                && pinSnapshot.equals(
                        model.getPinTemplates()
                ),
                "Original model and pin templates preserved"
        );

        CostResult independentCost =
                model.evaluate(
                        stress.legalizedPlacement()
                );

        test(
                independentCost.isLegal()
                        && Math.abs(
                                independentCost.totalCost()
                                - stress.finalCost()
                                        .totalCost()
                        ) < 0.0000001,
                "Independent repaired placement cost"
        );

        // ==============================================
        // PHASE 9: REPORT EXPORT
        // ==============================================

        System.out.println(
                "\nPHASE 9: REPORT EXPORT"
        );

        scenarios.put(
                "LIMITED_SEARCH",
                bounded
        );

        List<Path> files =
                legalizer.export(
                        real,
                        stress,
                        scenarios,
                        OUTPUT_DIRECTORY
                );

        test(
                verifyExports(files),
                "Seven legalization reports exported"
        );

        test(
                Arrays.equals(
                        optimizedSnapshot,
                        Files.readAllBytes(
                                optimizedFile
                        )
                )
                && Arrays.equals(
                        routingSnapshot,
                        Files.readAllBytes(
                                previousRoutes
                        )
                )
                && Arrays.equals(
                        costSnapshot,
                        Files.readAllBytes(
                                previousCost
                        )
                ),
                "Previous V14 and V15 reports preserved"
        );

        // ==============================================
        // FINAL REPORT
        // ==============================================

        System.out.println(
                "\n"
                + legalizer.createSummary(
                        real,
                        stress,
                        scenarios
                )
        );

        System.out.println(
                "=========================================="
        );

        System.out.println(
                "ALL " + passedTests
                + " PLACEMENT LEGALIZER TESTS PASSED!"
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
                "TOTAL PHYSICAL CELL AREA: 1017"
        );

        System.out.println(
                "V14 ROUTING REFERENCE: 46.1224%"
        );

        System.out.println(
                "REAL OPTIMIZED PLACEMENT: LEGAL"
        );

        System.out.println(
                "STRESS INPUT VIOLATIONS: "
                + stress.inputViolations().size()
        );

        System.out.println(
                "STRESS FINAL GEOMETRY VIOLATIONS: 0"
        );

        System.out.println(
                "STRESS FINAL COST-MODEL LEGALITY: PASSED"
        );

        System.out.println(
                "ACCEPTED REPAIR TRANSACTIONS: "
                + stress.transactions().size()
        );

        System.out.println(
                "OVERLAP CORRECTION: VERIFIED"
        );

        System.out.println(
                "CORE BOUNDARY CORRECTION: VERIFIED"
        );

        System.out.println(
                "ROW ALIGNMENT: VERIFIED"
        );

        System.out.println(
                "CELL SPACING: VERIFIED"
        );

        System.out.println(
                "PREVIOUS FUNCTIONALITY: PRESERVED"
        );

        System.out.println(
                "REPORTS EXPORTED: " + files.size()
        );

        for (Path file : files) {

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
                "\nPLACEMENT LEGALIZATION ENGINE READY!"
        );

        System.out.println(
                "DAY 16 STEP 4 COMPLETE!"
        );

        System.out.println(
                "NEXT: PlacementRoutingBridge.java"
        );

        System.out.println(
                "=========================================="
        );
    }
}