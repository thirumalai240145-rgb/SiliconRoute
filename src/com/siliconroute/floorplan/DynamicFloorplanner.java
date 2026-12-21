package com.siliconroute.floorplan;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;

import com.siliconroute.eda.GateLibrary;
import com.siliconroute.eda.YosysDesign;
import com.siliconroute.eda.YosysNetlistImporter;

public final class DynamicFloorplanner {

    // =========================================
    // DEFAULT SEARCH PARAMETERS
    // =========================================

    public static final int DEFAULT_MIN_DIMENSION = 7;

    public static final int DEFAULT_MAX_DIMENSION = 128;

    public static final int DEFAULT_DIMENSION_STEP = 1;

    public static final double DEFAULT_MIN_ASPECT_RATIO = 0.75;

    public static final double DEFAULT_MAX_ASPECT_RATIO = 1.50;

    public static final int DEFAULT_MAX_CANDIDATES = 20000;

    public static final int DEFAULT_TOP_CANDIDATES = 5;

    private static final Path NETLIST_DIRECTORY =
            Path.of(
                    System.getProperty("user.home"),
                    "Documents",
                    "SiliconRoute_EDA"
            );

    private DynamicFloorplanner() {
    }

    // =========================================
    // SEARCH STATUS
    // =========================================

    public enum SearchStatus {

        SUCCESS,

        NO_FEASIBLE_CANDIDATE,

        SEARCH_LIMIT_REACHED,

        INVALID_DESIGN,

        UNSUPPORTED_GATE
    }

    // =========================================
    // IMMUTABLE SEARCH CONFIGURATION
    // =========================================

    public record SearchOptions(

            int minDimension,

            int maxDimension,

            int dimensionStep,

            double minAspectRatio,

            double maxAspectRatio,

            int maxCandidates,

            boolean allowWarnings,

            int topCandidateCount

    ) {

        public SearchOptions {

            if (minDimension <= 0) {

                throw new IllegalArgumentException(
                        "Minimum dimension must be positive"
                );
            }

            if (maxDimension < minDimension) {

                throw new IllegalArgumentException(
                        "Maximum dimension must not be smaller "
                                + "than minimum dimension"
                );
            }

            if (maxDimension > 2048) {

                throw new IllegalArgumentException(
                        "Maximum supported search dimension is 2048"
                );
            }

            if (dimensionStep <= 0) {

                throw new IllegalArgumentException(
                        "Dimension step must be positive"
                );
            }

            if (!Double.isFinite(minAspectRatio)
                    || !Double.isFinite(maxAspectRatio)
                    || minAspectRatio <= 0
                    || maxAspectRatio < minAspectRatio) {

                throw new IllegalArgumentException(
                        "Invalid aspect ratio range"
                );
            }

            if (maxCandidates <= 0) {

                throw new IllegalArgumentException(
                        "Candidate limit must be positive"
                );
            }

            if (topCandidateCount <= 0
                    || topCandidateCount > 100) {

                throw new IllegalArgumentException(
                        "Top candidate count must be between 1 and 100"
                );
            }
        }

        public static SearchOptions createDefault() {

            return new SearchOptions(

                    DEFAULT_MIN_DIMENSION,

                    DEFAULT_MAX_DIMENSION,

                    DEFAULT_DIMENSION_STEP,

                    DEFAULT_MIN_ASPECT_RATIO,

                    DEFAULT_MAX_ASPECT_RATIO,

                    DEFAULT_MAX_CANDIDATES,

                    false,

                    DEFAULT_TOP_CANDIDATES
            );
        }

        public void displayDetails() {

            System.out.println(
                    "Minimum dimension: " + minDimension
            );

            System.out.println(
                    "Maximum dimension: " + maxDimension
            );

            System.out.println(
                    "Dimension increment: " + dimensionStep
            );

            System.out.printf(
                    Locale.US,
                    "Aspect ratio range: %.2f to %.2f%n",
                    minAspectRatio,
                    maxAspectRatio
            );

            System.out.println(
                    "Maximum evaluated candidates: "
                            + maxCandidates
            );

            System.out.println(
                    "Allow warnings: " + allowWarnings
            );

            System.out.println(
                    "Top candidates retained: "
                            + topCandidateCount
            );
        }
    }

    // =========================================
    // FLOORPLAN CANDIDATE
    // =========================================

    public record Candidate(

            FloorplanResult result

    ) {

        public Candidate {

            Objects.requireNonNull(
                    result,
                    "Floorplan result cannot be null"
            );
        }

        public int getDieWidth() {

            return result.getDieWidth();
        }

        public int getDieHeight() {

            return result.getDieHeight();
        }

        public long getDieArea() {

            return result.getDieArea();
        }

        public double getAspectRatio() {

            return (double) getDieWidth()
                    / getDieHeight();
        }

        public double getAspectRatioDeviation() {

            return Math.abs(
                    Math.log(getAspectRatio())
            );
        }

        public double getCoreUtilization() {

            return result.getCoreUtilization();
        }

        public double getRowDemandUtilization() {

            return result.getRowDemandUtilization();
        }

        public int getWarningCount() {

            return result.getWarningCount();
        }

        public FloorplanConfig getConfig() {

            return result.getConfig();
        }

        public void displayDetails() {

            System.out.printf(

                    Locale.US,

                    "Die=%dx%d | Area=%d | "
                            + "Aspect=%.3f | Core=%.2f%% | "
                            + "Row demand=%.2f%% | Warnings=%d%n",

                    getDieWidth(),

                    getDieHeight(),

                    getDieArea(),

                    getAspectRatio(),

                    getCoreUtilization(),

                    getRowDemandUtilization(),

                    getWarningCount()
            );
        }
    }

    // =========================================
    // CANDIDATE RANKING POLICY
    // =========================================

    private static final Comparator<Candidate>
            CANDIDATE_COMPARATOR =

            Comparator.comparingLong(
                    Candidate::getDieArea
            )

            .thenComparingInt(
                    Candidate::getWarningCount
            )

            .thenComparingDouble(
                    Candidate::getAspectRatioDeviation
            )

            .thenComparingDouble(
                    Candidate::getRowDemandUtilization
            )

            .thenComparingInt(
                    Candidate::getDieWidth
            )

            .thenComparingInt(
                    Candidate::getDieHeight
            );

    // =========================================
    // IMMUTABLE SEARCH STATISTICS
    // =========================================

    public record SearchStatistics(

            long dimensionPairsVisited,

            long rejectedByGeometry,

            long rejectedByAspectRatio,

            long rejectedByArea,

            int evaluatedCandidates,

            int rejectedByFeasibility,

            int rejectedByUtilization,

            int rejectedByWarnings,

            int acceptedCandidates,

            long elapsedNanoseconds,

            boolean searchCompleted

    ) {

        public double getElapsedMilliseconds() {

            return elapsedNanoseconds / 1_000_000.0;
        }

        public long getTotalPrefilteredCandidates() {

            return rejectedByGeometry
                    + rejectedByAspectRatio
                    + rejectedByArea;
        }

        public int getTotalEvaluatedRejections() {

            return rejectedByFeasibility
                    + rejectedByUtilization
                    + rejectedByWarnings;
        }

        public double getAcceptanceRate() {

            if (evaluatedCandidates == 0) {

                return 0.0;
            }

            return acceptedCandidates * 100.0
                    / evaluatedCandidates;
        }

        public boolean hasConsistentCounts() {

            boolean pairCountsMatch =

                    dimensionPairsVisited

                    == getTotalPrefilteredCandidates()
                    + evaluatedCandidates;

            boolean evaluationCountsMatch =

                    evaluatedCandidates

                    == acceptedCandidates
                    + getTotalEvaluatedRejections();

            return pairCountsMatch
                    && evaluationCountsMatch;
        }

        public void displayDetails() {

            System.out.println(
                    "Dimension pairs visited: "
                            + dimensionPairsVisited
            );

            System.out.println(
                    "Rejected by geometry: "
                            + rejectedByGeometry
            );

            System.out.println(
                    "Rejected by aspect ratio: "
                            + rejectedByAspectRatio
            );

            System.out.println(
                    "Rejected by minimum area: "
                            + rejectedByArea
            );

            System.out.println(
                    "Detailed evaluations: "
                            + evaluatedCandidates
            );

            System.out.println(
                    "Rejected by feasibility: "
                            + rejectedByFeasibility
            );

            System.out.println(
                    "Rejected by utilization: "
                            + rejectedByUtilization
            );

            System.out.println(
                    "Rejected by warnings: "
                            + rejectedByWarnings
            );

            System.out.println(
                    "Accepted candidates: "
                            + acceptedCandidates
            );

            System.out.printf(
                    Locale.US,
                    "Acceptance rate: %.2f%%%n",
                    getAcceptanceRate()
            );

            System.out.printf(
                    Locale.US,
                    "Execution time: %.3f ms%n",
                    getElapsedMilliseconds()
            );

            System.out.println(
                    "Search completed: "
                            + searchCompleted
            );

            System.out.println(
                    "Statistics consistency: "
                            + (hasConsistentCounts()
                            ? "VERIFIED"
                            : "FAILED")
            );
        }
    }

    // =========================================
    // INTERNAL SEARCH COUNTERS
    // =========================================

    private static final class Counters {

        private long dimensionPairsVisited;

        private long rejectedByGeometry;

        private long rejectedByAspectRatio;

        private long rejectedByArea;

        private int evaluatedCandidates;

        private int rejectedByFeasibility;

        private int rejectedByUtilization;

        private int rejectedByWarnings;

        private int acceptedCandidates;

        private SearchStatistics snapshot(

                long startTime,

                boolean searchCompleted

        ) {

            return new SearchStatistics(

                    dimensionPairsVisited,

                    rejectedByGeometry,

                    rejectedByAspectRatio,

                    rejectedByArea,

                    evaluatedCandidates,

                    rejectedByFeasibility,

                    rejectedByUtilization,

                    rejectedByWarnings,

                    acceptedCandidates,

                    System.nanoTime() - startTime,

                    searchCompleted
            );
        }
    }

    // =========================================
    // IMMUTABLE OPTIMIZATION RESULT
    // =========================================

    public static final class OptimizationResult {

        private final String moduleName;

        private final SearchStatus status;

        private final SearchOptions options;

        private final long totalCellArea;

        private final long minimumRequiredCoreArea;

        private final FloorplanConfig referenceConfig;

        private final List<Candidate> topCandidates;

        private final SearchStatistics statistics;

        private final String message;

        private OptimizationResult(

                String moduleName,

                SearchStatus status,

                SearchOptions options,

                long totalCellArea,

                long minimumRequiredCoreArea,

                FloorplanConfig referenceConfig,

                List<Candidate> topCandidates,

                SearchStatistics statistics,

                String message

        ) {

            this.moduleName = moduleName;

            this.status = status;

            this.options = options;

            this.totalCellArea = totalCellArea;

            this.minimumRequiredCoreArea =
                    minimumRequiredCoreArea;

            this.referenceConfig = referenceConfig;

            this.topCandidates =
                    List.copyOf(topCandidates);

            this.statistics = statistics;

            this.message = message;
        }

        public String getModuleName() {

            return moduleName;
        }

        public SearchStatus getStatus() {

            return status;
        }

        public SearchOptions getOptions() {

            return options;
        }

        public long getTotalCellArea() {

            return totalCellArea;
        }

        public long getMinimumRequiredCoreArea() {

            return minimumRequiredCoreArea;
        }

        public FloorplanConfig getReferenceConfig() {

            return referenceConfig;
        }

        public List<Candidate> getTopCandidates() {

            return topCandidates;
        }

        public SearchStatistics getStatistics() {

            return statistics;
        }

        public String getMessage() {

            return message;
        }

        public boolean hasSolution() {

            return !topCandidates.isEmpty();
        }

        public boolean isSearchComplete() {

            return statistics.searchCompleted();
        }

        public boolean isOptimalWithinSearchSpace() {

            return status == SearchStatus.SUCCESS

                    && isSearchComplete()

                    && hasSolution();
        }

        public Optional<Candidate> getBestCandidate() {

            if (topCandidates.isEmpty()) {

                return Optional.empty();
            }

            return Optional.of(
                    topCandidates.get(0)
            );
        }

        public Optional<FloorplanConfig> getSelectedConfig() {

            return getBestCandidate()
                    .map(Candidate::getConfig);
        }

        public Optional<FloorplanResult> getSelectedResult() {

            return getBestCandidate()
                    .map(Candidate::result);
        }

        public double getAreaReductionPercentage() {

            Candidate best = getBestCandidate()

                    .orElseThrow(
                            () -> new IllegalStateException(
                                    "No accepted floorplan"
                            )
                    );

            long originalArea =
                    referenceConfig.getDieArea();

            return (originalArea - best.getDieArea())

                    * 100.0 / originalArea;
        }

        public void displaySummary() {

            printSection(
                    "DYNAMIC FLOORPLAN OPTIMIZATION RESULT"
            );

            System.out.println(
                    "Module: " + moduleName
            );

            System.out.println(
                    "Search status: " + status
            );

            System.out.println(
                    "Total physical cell area: "
                            + totalCellArea
            );

            System.out.println(
                    "Minimum required core area: "
                            + minimumRequiredCoreArea
            );

            System.out.printf(

                    Locale.US,

                    "Reference die: %d x %d%n",

                    referenceConfig.getDieWidth(),

                    referenceConfig.getDieHeight()
            );

            System.out.printf(

                    Locale.US,

                    "Target core utilization: %.2f%%%n",

                    referenceConfig.getTargetUtilization()
            );

            printSection("SEARCH PARAMETERS");

            options.displayDetails();

            printSection("SEARCH STATISTICS");

            statistics.displayDetails();

            if (hasSolution()) {

                Candidate best =
                        getBestCandidate().orElseThrow();

                printSection("SELECTED FLOORPLAN");

                best.displayDetails();

                System.out.println(
                        "Available rows: "
                                + best.result().getAvailableRows()
                );

                System.out.println(
                        "Adjusted row demand: "
                                + best.result().getAdjustedRowDemand()
                );

                System.out.println(
                        "Adjusted row capacity: "
                                + best.result()
                                .getTotalAdjustedRowCapacity()
                );

                System.out.printf(

                        Locale.US,

                        "Area reduction vs reference: %.2f%%%n",

                        getAreaReductionPercentage()
                );

                System.out.println(
                        "Optimal within completed search: "
                                + isOptimalWithinSearchSpace()
                );

                printSection("TOP RANKED CANDIDATES");

                for (int i = 0;
                        i < topCandidates.size();
                        i++) {

                    System.out.print(
                            (i + 1) + ". "
                    );

                    topCandidates.get(i)
                            .displayDetails();
                }

            } else {

                System.out.println(
                        "No accepted floorplan available."
                );
            }

            printSection("FINAL ASSESSMENT");

            System.out.println(message);

            System.out.println(
                    "Actual placement: NOT PERFORMED"
            );

            System.out.println(
                    "Actual routing: NOT PERFORMED"
            );

            System.out.println(
                    "Units: Abstract layout units"
            );
        }
    }

    // =========================================
    // DEFAULT OPTIMIZATION METHOD
    // =========================================

    public static OptimizationResult optimize(

            YosysDesign design

    ) {

        return optimize(

                design,

                FloorplanConfig.createDefault(),

                SearchOptions.createDefault()
        );
    }

    // =========================================
    // CUSTOM OPTIMIZATION METHOD
    // =========================================

    public static OptimizationResult optimize(

            YosysDesign design,

            FloorplanConfig referenceConfig,

            SearchOptions options

    ) {

        Objects.requireNonNull(
                design,
                "Design cannot be null"
        );

        Objects.requireNonNull(
                referenceConfig,
                "Reference configuration cannot be null"
        );

        Objects.requireNonNull(
                options,
                "Search options cannot be null"
        );

        long startTime = System.nanoTime();

        Counters counters = new Counters();

        ArrayList<Candidate> topCandidates =
                new ArrayList<>();

        // -------------------------------------
        // Validate logical design
        // -------------------------------------

        if (!design.isConnectivityBuilt()) {

            return new OptimizationResult(

                    design.getModuleName(),

                    SearchStatus.INVALID_DESIGN,

                    options,

                    0,

                    0,

                    referenceConfig,

                    topCandidates,

                    counters.snapshot(startTime, false),

                    "Electrical connectivity has not been built."
            );
        }

        YosysDesign.ValidationReport validation =
                design.validateDesign();

        if (!validation.isValid()) {

            return new OptimizationResult(

                    design.getModuleName(),

                    SearchStatus.INVALID_DESIGN,

                    options,

                    0,

                    0,

                    referenceConfig,

                    topCandidates,

                    counters.snapshot(startTime, false),

                    "Logical validation failed: "
                            + validation.errors()
            );
        }

        // -------------------------------------
        // Map logical gates to physical cells
        // -------------------------------------

        GateLibrary.PhysicalDesign physicalDesign;

        try {

            physicalDesign =
                    GateLibrary.convertDesign(design);

        } catch (IllegalArgumentException exception) {

            return new OptimizationResult(

                    design.getModuleName(),

                    SearchStatus.UNSUPPORTED_GATE,

                    options,

                    0,

                    0,

                    referenceConfig,

                    topCandidates,

                    counters.snapshot(startTime, false),

                    "Physical mapping failed: "
                            + exception.getMessage()
            );
        }

        long totalCellArea =
                physicalDesign.getTotalCellArea();

        long minimumRequiredCoreArea =

                FloorplanConfig.estimateRequiredCoreArea(

                        totalCellArea,

                        referenceConfig.getTargetUtilization()
                );

        // -------------------------------------
        // Search every configured dimension pair
        // -------------------------------------

        boolean searchCompleted = true;

        searchLoop:

        for (int width = options.minDimension();

                width <= options.maxDimension();

                width += options.dimensionStep()) {

            for (int height = options.minDimension();

                    height <= options.maxDimension();

                    height += options.dimensionStep()) {

                // -----------------------------
                // Candidate evaluation limit
                // -----------------------------

                if (counters.evaluatedCandidates
                        >= options.maxCandidates()) {

                    searchCompleted = false;

                    break searchLoop;
                }

                counters.dimensionPairsVisited++;

                // -----------------------------
                // Geometry prefilter
                // -----------------------------

                long coreWidth =

                        (long) width

                        - referenceConfig.getLeftMargin()

                        - referenceConfig.getRightMargin();

                long coreHeight =

                        (long) height

                        - referenceConfig.getTopMargin()

                        - referenceConfig.getBottomMargin();

                if (coreWidth <= 0

                        || coreHeight <= 0

                        || coreHeight
                        < referenceConfig.getRowHeight()

                        || coreWidth
                        < physicalDesign.getMaximumCellWidth()

                        || coreHeight
                        < physicalDesign.getMaximumCellHeight()) {

                    counters.rejectedByGeometry++;

                    continue;
                }

                // -----------------------------
                // Aspect ratio prefilter
                // -----------------------------

                double aspectRatio =
                        (double) width / height;

                if (aspectRatio
                        < options.minAspectRatio()

                        || aspectRatio
                        > options.maxAspectRatio()) {

                    counters.rejectedByAspectRatio++;

                    continue;
                }

                // -----------------------------
                // Minimum core area prefilter
                // -----------------------------

                long coreArea =
                        coreWidth * coreHeight;

                if (coreArea < minimumRequiredCoreArea) {

                    counters.rejectedByArea++;

                    continue;
                }

                // -----------------------------
                // Create candidate configuration
                // -----------------------------

                FloorplanConfig candidateConfig;

                try {

                    candidateConfig =

                            referenceConfig
                            .withDieDimensions(
                                    width,
                                    height
                            );

                } catch (IllegalArgumentException exception) {

                    counters.rejectedByGeometry++;

                    continue;
                }

                // -----------------------------
                // Detailed feasibility analysis
                // -----------------------------

                FloorplanResult result =

                        FloorplanResult.evaluate(

                                design,

                                candidateConfig
                        );

                counters.evaluatedCandidates++;

                // -----------------------------
                // Reject infeasible candidates
                // -----------------------------

                if (!result.isFeasible()) {

                    counters.rejectedByFeasibility++;

                    continue;
                }

                // -----------------------------
                // Enforce target utilization
                // -----------------------------

                if (!result.meetsTargetUtilization()) {

                    counters.rejectedByUtilization++;

                    continue;
                }

                // -----------------------------
                // Enforce warning policy
                // -----------------------------

                if (!options.allowWarnings()

                        && !result.isWarningFree()) {

                    counters.rejectedByWarnings++;

                    continue;
                }

                // -----------------------------
                // Accept and rank candidate
                // -----------------------------

                counters.acceptedCandidates++;

                Candidate candidate =
                        new Candidate(result);

                retainTopCandidate(

                        topCandidates,

                        candidate,

                        options.topCandidateCount()
                );
            }
        }

        // -------------------------------------
        // Determine final search status
        // -------------------------------------

        SearchStatus status;

        String message;

        if (!searchCompleted) {

            status = SearchStatus.SEARCH_LIMIT_REACHED;

            if (topCandidates.isEmpty()) {

                message =

                        "Candidate evaluation limit reached. "
                        + "No accepted floorplan found so far.";

            } else {

                message =

                        "Candidate evaluation limit reached. "
                        + "Returning the best candidate found "
                        + "so far; optimality is not established.";
            }

        } else if (topCandidates.isEmpty()) {

            status = SearchStatus.NO_FEASIBLE_CANDIDATE;

            message =

                    "No candidate satisfies all constraints "
                    + "within the configured search space.";

        } else {

            status = SearchStatus.SUCCESS;

            message =

                    "Best accepted candidate selected "
                    + "within the completed bounded search. "
                    + "Actual physical placement and routing "
                    + "must still be verified.";
        }

        SearchStatistics statistics =

                counters.snapshot(

                        startTime,

                        searchCompleted
                );

        return new OptimizationResult(

                design.getModuleName(),

                status,

                options,

                totalCellArea,

                minimumRequiredCoreArea,

                referenceConfig,

                topCandidates,

                statistics,

                message
        );
    }

    // =========================================
    // RETAIN ONLY THE BEST CANDIDATES
    // =========================================

    private static void retainTopCandidate(

            ArrayList<Candidate> topCandidates,

            Candidate candidate,

            int maximumCount

    ) {

        topCandidates.add(candidate);

        topCandidates.sort(
                CANDIDATE_COMPARATOR
        );

        if (topCandidates.size() > maximumCount) {

            topCandidates.remove(
                    topCandidates.size() - 1
            );
        }
    }

    // =========================================
    // PUBLIC CANDIDATE COMPARISON
    // =========================================

    public static int compareCandidates(

            Candidate first,

            Candidate second

    ) {

        Objects.requireNonNull(first);

        Objects.requireNonNull(second);

        return CANDIDATE_COMPARATOR.compare(

                first,

                second
        );
    }

    // =========================================
    // LOAD REAL HARDWARE DESIGN
    // =========================================

    private static YosysDesign loadDesign(

            String moduleName

    ) throws IOException {

        Path jsonPath =

                NETLIST_DIRECTORY.resolve(
                        moduleName + ".json"
                );

        YosysNetlistImporter importer =
                new YosysNetlistImporter();

        return importer.importNetlist(

                jsonPath,

                moduleName
        );
    }

    // =========================================
    // TEST ASSERTION HELPER
    // =========================================

    private static void require(

            boolean condition,

            String message

    ) {

        if (!condition) {

            throw new AssertionError(message);
        }
    }

    private static void printSection(

            String title

    ) {

        System.out.println();

        System.out.println(
                "========================================"
        );

        System.out.println(title);

        System.out.println(
                "========================================"
        );
    }

    private static void printPassed(

            int testNumber

    ) {

        System.out.println(

                "TEST " + testNumber + " PASSED"
        );
    }

    // =========================================
    // VERIFY AN ACCEPTED FLOORPLAN
    // =========================================

    private static void verifySolution(

            OptimizationResult optimization

    ) {

        require(

                optimization.hasSolution(),

                "Expected an accepted floorplan"
        );

        Candidate best =

                optimization.getBestCandidate()
                .orElseThrow();

        FloorplanResult result = best.result();

        SearchOptions options =
                optimization.getOptions();

        require(

                result.isFeasible(),

                "Selected floorplan is infeasible"
        );

        require(

                result.meetsTargetUtilization(),

                "Selected floorplan exceeds target utilization"
        );

        require(

                options.allowWarnings()

                        || result.isWarningFree(),

                "Selected floorplan violates warning policy"
        );

        require(

                best.getAspectRatio()
                        >= options.minAspectRatio()

                        && best.getAspectRatio()
                        <= options.maxAspectRatio(),

                "Selected aspect ratio is invalid"
        );

        require(

                best.getDieWidth()
                        >= options.minDimension()

                        && best.getDieWidth()
                        <= options.maxDimension()

                        && best.getDieHeight()
                        >= options.minDimension()

                        && best.getDieHeight()
                        <= options.maxDimension(),

                "Selected dimensions are outside search bounds"
        );

        require(

                (best.getDieWidth()
                        - options.minDimension())

                        % options.dimensionStep() == 0

                        && (best.getDieHeight()
                        - options.minDimension())

                        % options.dimensionStep() == 0,

                "Selected dimensions violate search increment"
        );

        require(

                optimization.getStatistics()
                        .hasConsistentCounts(),

                "Search statistics are inconsistent"
        );
    }

    // =========================================
    // MAIN TEST PROGRAM
    // =========================================

    public static void main(String[] args)

            throws IOException {

        printSection(
                "SILICONROUTE V12 - DYNAMIC FLOORPLANNER"
        );

        System.out.println(
                "Development: Day 13 - Step 3"
        );

        System.out.println(
                "Netlist directory: "
                        + NETLIST_DIRECTORY
        );

        FloorplanConfig reference =
                FloorplanConfig.createDefault();

        SearchOptions defaults =
                SearchOptions.createDefault();

        // =====================================
        // TEST 1: DEFAULT SEARCH PARAMETERS
        // =====================================

        printSection(
                "TEST 1: DEFAULT SEARCH PARAMETERS"
        );

        defaults.displayDetails();

        require(

                defaults.minDimension() == 7,

                "Incorrect minimum dimension"
        );

        require(

                defaults.maxDimension() == 128,

                "Incorrect maximum dimension"
        );

        require(

                !defaults.allowWarnings(),

                "Warnings should be rejected by default"
        );

        printPassed(1);

        // =====================================
        // TEST 2: INVALID SEARCH PARAMETERS
        // =====================================

        printSection(
                "TEST 2: INVALID SEARCH PARAMETERS"
        );

        boolean invalidOptionsRejected = false;

        try {

            new SearchOptions(

                    50,

                    20,

                    1,

                    0.75,

                    1.50,

                    100,

                    false,

                    5
            );

        } catch (IllegalArgumentException exception) {

            invalidOptionsRejected = true;

            System.out.println(
                    exception.getMessage()
            );
        }

        require(

                invalidOptionsRejected,

                "Invalid search parameters were accepted"
        );

        printPassed(2);

        // =====================================
        // TEST 3: SIMPLE AND OPTIMIZATION
        // =====================================

        printSection(
                "TEST 3: SIMPLE AND OPTIMIZATION"
        );

        YosysDesign simpleAnd =
                loadDesign("simple_and");

        OptimizationResult andResult =
                optimize(simpleAnd);

        verifySolution(andResult);

        require(

                andResult.getTotalCellArea() == 9,

                "Incorrect AND cell area"
        );

        require(

                andResult.isOptimalWithinSearchSpace(),

                "AND search should be complete"
        );

        andResult.getBestCandidate()
                .orElseThrow()
                .displayDetails();

        printPassed(3);

        // =====================================
        // TEST 4: REAL ALU OPTIMIZATION
        // =====================================

        printSection(
                "TEST 4: REAL ALU OPTIMIZATION"
        );

        YosysDesign alu =
                loadDesign("alu_4bit");

        OptimizationResult aluResult =
                optimize(alu);

        verifySolution(aluResult);

        require(

                aluResult.getTotalCellArea() == 1017,

                "Incorrect ALU cell area"
        );

        require(

                aluResult.getMinimumRequiredCoreArea()
                        == 2260,

                "Incorrect minimum ALU core area"
        );

        require(

                aluResult.isOptimalWithinSearchSpace(),

                "Default ALU search should be complete"
        );

        aluResult.displaySummary();

        printPassed(4);

        // =====================================
        // TEST 5: AREA OPTIMIZATION
        // =====================================

        printSection(
                "TEST 5: AREA OPTIMIZATION"
        );

        Candidate bestAlu =

                aluResult.getBestCandidate()
                .orElseThrow();

        require(

                bestAlu.getDieArea() <= 2916,

                "Selected ALU is worse than known "
                        + "54 x 54 feasible candidate"
        );

        require(

                bestAlu.getDieArea()
                        <= reference.getDieArea(),

                "Optimized die exceeds reference area"
        );

        System.out.printf(

                Locale.US,

                "Area reduction: %.2f%%%n",

                aluResult.getAreaReductionPercentage()
        );

        printPassed(5);

        // =====================================
        // TEST 6: ASPECT RATIO CONSTRAINT
        // =====================================

        printSection(
                "TEST 6: ASPECT RATIO CONSTRAINT"
        );

        SearchOptions squareOnly =

                new SearchOptions(

                        7,

                        128,

                        1,

                        1.0,

                        1.0,

                        20000,

                        false,

                        5
                );

        OptimizationResult squareResult =

                optimize(

                        alu,

                        reference,

                        squareOnly
                );

        verifySolution(squareResult);

        Candidate squareBest =

                squareResult.getBestCandidate()
                .orElseThrow();

        require(

                squareBest.getDieWidth()
                        == squareBest.getDieHeight(),

                "Square-only search returned a rectangle"
        );

        squareBest.displayDetails();

        printPassed(6);

        // =====================================
        // TEST 7: TARGET UTILIZATION
        // =====================================

        printSection(
                "TEST 7: TARGET UTILIZATION"
        );

        FloorplanConfig lowerTarget =

                reference.withTargetUtilization(35.0);

        OptimizationResult lowerTargetResult =

                optimize(

                        alu,

                        lowerTarget,

                        defaults
                );

        verifySolution(lowerTargetResult);

        Candidate lowerTargetBest =

                lowerTargetResult.getBestCandidate()
                .orElseThrow();

        require(

                lowerTargetBest.getCoreUtilization()
                        <= 35.0,

                "35 percent utilization target exceeded"
        );

        require(

                lowerTargetBest.getDieArea()
                        >= bestAlu.getDieArea(),

                "Stricter utilization unexpectedly "
                        + "reduced minimum area"
        );

        lowerTargetBest.displayDetails();

        printPassed(7);

        // =====================================
        // TEST 8: NO FEASIBLE FLOORPLAN
        // =====================================

        printSection(
                "TEST 8: NO FEASIBLE FLOORPLAN"
        );

        SearchOptions smallSearch =

                new SearchOptions(

                        10,

                        30,

                        1,

                        0.75,

                        1.50,

                        20000,

                        false,

                        5
                );

        OptimizationResult impossibleResult =

                optimize(

                        alu,

                        reference,

                        smallSearch
                );

        require(

                !impossibleResult.hasSolution(),

                "Small search unexpectedly found a solution"
        );

        require(

                impossibleResult.getStatus()

                        == SearchStatus.NO_FEASIBLE_CANDIDATE,

                "Incorrect no-solution status"
        );

        System.out.println(
                impossibleResult.getMessage()
        );

        printPassed(8);

        // =====================================
        // TEST 9: CANDIDATE LIMIT
        // =====================================

        printSection(
                "TEST 9: CANDIDATE LIMIT"
        );

        SearchOptions limitedSearch =

                new SearchOptions(

                        7,

                        128,

                        1,

                        0.75,

                        1.50,

                        1,

                        false,

                        5
                );

        OptimizationResult limitedResult =

                optimize(

                        alu,

                        reference,

                        limitedSearch
                );

        require(

                limitedResult.getStatistics()
                        .evaluatedCandidates() == 1,

                "Candidate limit was not enforced"
        );

        require(

                limitedResult.getStatus()

                        == SearchStatus.SEARCH_LIMIT_REACHED,

                "Incorrect search-limit status"
        );

        require(

                !limitedResult.isOptimalWithinSearchSpace(),

                "Incomplete search cannot establish optimality"
        );

        System.out.println(
                limitedResult.getMessage()
        );

        printPassed(9);

        // =====================================
        // TEST 10: DETERMINISTIC RESULTS
        // =====================================

        printSection(
                "TEST 10: DETERMINISTIC RESULTS"
        );

        OptimizationResult repeatedResult =
                optimize(alu);

        Candidate repeatedBest =

                repeatedResult.getBestCandidate()
                .orElseThrow();

        require(

                repeatedBest.getDieWidth()
                        == bestAlu.getDieWidth()

                        && repeatedBest.getDieHeight()
                        == bestAlu.getDieHeight(),

                "Repeated search selected different dimensions"
        );

        require(

                repeatedResult.getStatistics()
                        .evaluatedCandidates()

                        == aluResult.getStatistics()
                        .evaluatedCandidates(),

                "Repeated evaluation counts differ"
        );

        System.out.println(
                "Repeatable dimensions: VERIFIED"
        );

        System.out.println(
                "Repeatable evaluation counts: VERIFIED"
        );

        printPassed(10);

        // =====================================
        // TEST 11: CANDIDATE RANKING
        // =====================================

        printSection(
                "TEST 11: CANDIDATE RANKING"
        );

        List<Candidate> ranked =
                aluResult.getTopCandidates();

        require(

                ranked.size()
                        <= defaults.topCandidateCount(),

                "Too many retained candidates"
        );

        for (int i = 1;
                i < ranked.size();
                i++) {

            require(

                    compareCandidates(

                            ranked.get(i - 1),

                            ranked.get(i)

                    ) <= 0,

                    "Candidate ranking is incorrect"
            );
        }

        for (Candidate candidate : ranked) {

            candidate.displayDetails();
        }

        printPassed(11);

        // =====================================
        // TEST 12: IMMUTABLE RESULTS
        // =====================================

        printSection(
                "TEST 12: IMMUTABLE RESULTS"
        );

        boolean modificationRejected = false;

        try {

            ranked.clear();

        } catch (UnsupportedOperationException exception) {

            modificationRejected = true;
        }

        require(

                modificationRejected,

                "Ranked candidate collection is mutable"
        );

        require(

                aluResult.hasSolution(),

                "Optimization result was modified"
        );

        System.out.println(
                "Immutable candidates: VERIFIED"
        );

        printPassed(12);

        // =====================================
        // TEST 13: ALL FIVE REAL DESIGNS
        // =====================================

        printSection(
                "TEST 13: ALL FIVE REAL HARDWARE DESIGNS"
        );

        String[] modules = {

                "simple_and",

                "half_adder",

                "full_adder",

                "ripple_carry_adder",

                "alu_4bit"
        };

        int[] expectedCells = {

                1, 2, 5, 20, 119
        };

        long[] expectedAreas = {

                9, 24, 48, 192, 1017
        };

        int combinedCells = 0;

        long combinedArea = 0;

        long combinedDieArea = 0;

        double combinedExecutionTime = 0.0;

        for (int i = 0;
                i < modules.length;
                i++) {

            YosysDesign design =
                    loadDesign(modules[i]);

            OptimizationResult optimization =
                    optimize(design);

            verifySolution(optimization);

            Candidate best =

                    optimization.getBestCandidate()
                    .orElseThrow();

            require(

                    best.result().getComponentCount()
                            == expectedCells[i],

                    "Incorrect cell count for "
                            + modules[i]
            );

            require(

                    optimization.getTotalCellArea()
                            == expectedAreas[i],

                    "Incorrect physical area for "
                            + modules[i]
            );

            require(

                    optimization.isOptimalWithinSearchSpace(),

                    "Incomplete search for "
                            + modules[i]
            );

            combinedCells +=
                    best.result().getComponentCount();

            combinedArea +=
                    optimization.getTotalCellArea();

            combinedDieArea +=
                    best.getDieArea();

            combinedExecutionTime +=

                    optimization.getStatistics()
                    .getElapsedMilliseconds();

            System.out.printf(

                    Locale.US,

                    "%s | Cells=%d | Die=%dx%d | "
                            + "Area=%d | Core=%.2f%% | "
                            + "Time=%.3f ms%n",

                    modules[i],

                    best.result().getComponentCount(),

                    best.getDieWidth(),

                    best.getDieHeight(),

                    best.getDieArea(),

                    best.getCoreUtilization(),

                    optimization.getStatistics()
                    .getElapsedMilliseconds()
            );
        }

        require(

                combinedCells == 147,

                "Incorrect combined physical cell count"
        );

        require(

                combinedArea == 1290,

                "Incorrect combined physical area"
        );

        System.out.println(
                "Real designs optimized: "
                        + modules.length
        );

        System.out.println(
                "Combined physical cells: "
                        + combinedCells
        );

        System.out.println(
                "Combined physical cell area: "
                        + combinedArea
        );

        System.out.println(
                "Combined selected die area: "
                        + combinedDieArea
        );

        System.out.printf(

                Locale.US,

                "Combined search time: %.3f ms%n",

                combinedExecutionTime
        );

        printPassed(13);

        // =====================================
        // TEST 14: SEARCH STATISTICS
        // =====================================

        printSection(
                "TEST 14: SEARCH STATISTICS"
        );

        SearchStatistics statistics =
                aluResult.getStatistics();

        require(

                statistics.hasConsistentCounts(),

                "Search statistics do not balance"
        );

        require(

                statistics.elapsedNanoseconds() >= 0,

                "Invalid execution time"
        );

        require(

                statistics.acceptedCandidates() > 0,

                "No accepted candidates recorded"
        );

        require(

                statistics.dimensionPairsVisited()
                        == 122L * 122L,

                "Default search did not visit "
                        + "all configured dimension pairs"
        );

        statistics.displayDetails();

        printPassed(14);

        // =====================================
        // TEST 15: PRESERVE EXISTING CONFIGURATION
        // =====================================

        printSection(
                "TEST 15: CONFIGURATION INTEGRITY"
        );

        require(

                reference.getDieWidth() == 60,

                "Reference width was modified"
        );

        require(

                reference.getDieHeight() == 50,

                "Reference height was modified"
        );

        require(

                reference.getTargetUtilization() == 45.0,

                "Reference utilization was modified"
        );

        require(

                alu.getCellCount() == 119,

                "Original ALU logical design was modified"
        );

        require(

                alu.getConnectedSignalCount() == 130,

                "Original ALU connectivity was modified"
        );

        System.out.println(
                "Reference configuration: PRESERVED"
        );

        System.out.println(
                "Original logical design: PRESERVED"
        );

        printPassed(15);

        // =====================================
        // TEST 16: PLACEMENT STATUS INTEGRITY
        // =====================================

        printSection(
                "TEST 16: PLACEMENT STATUS INTEGRITY"
        );

        require(

                !bestAlu.result().isPlacementPerformed(),

                "Actual placement has not been implemented"
        );

        require(

                !bestAlu.result().isRoutingPerformed(),

                "Actual routing has not been implemented"
        );

        System.out.println(
                "Automatic chip sizing: VERIFIED"
        );

        System.out.println(
                "Actual placement: NOT PERFORMED"
        );

        System.out.println(
                "Actual routing: NOT PERFORMED"
        );

        printPassed(16);

        // =====================================
        // FINAL VERIFICATION REPORT
        // =====================================

        printSection(
                "FINAL VERIFICATION REPORT"
        );

        System.out.println(
                "Default search parameters: PASSED"
        );

        System.out.println(
                "Invalid parameter detection: PASSED"
        );

        System.out.println(
                "Simple AND optimization: PASSED"
        );

        System.out.println(
                "Real ALU optimization: PASSED"
        );

        System.out.println(
                "Area optimization: PASSED"
        );

        System.out.println(
                "Aspect ratio constraints: PASSED"
        );

        System.out.println(
                "Target utilization constraints: PASSED"
        );

        System.out.println(
                "No-solution detection: PASSED"
        );

        System.out.println(
                "Candidate evaluation limit: PASSED"
        );

        System.out.println(
                "Deterministic results: PASSED"
        );

        System.out.println(
                "Candidate ranking: PASSED"
        );

        System.out.println(
                "Immutable results: PASSED"
        );

        System.out.println(
                "All five real hardware designs: PASSED"
        );

        System.out.println(
                "Search statistics: PASSED"
        );

        System.out.println(
                "Configuration integrity: PASSED"
        );

        System.out.println(
                "Placement status integrity: PASSED"
        );

        printSection(
                "ALL 16 DYNAMIC FLOORPLANNER TESTS PASSED!"
        );

        System.out.println(
                "ALL 5 REAL HARDWARE DESIGNS OPTIMIZED!"
        );

        System.out.println(
                "147 PHYSICAL CELLS ANALYZED!"
        );

        System.out.println(
                "1290 TOTAL PHYSICAL CELL AREA!"
        );

        System.out.printf(

                Locale.US,

                "OPTIMIZED ALU DIE: %d x %d%n",

                bestAlu.getDieWidth(),

                bestAlu.getDieHeight()
        );

        System.out.println(
                "OPTIMIZED ALU DIE AREA: "
                        + bestAlu.getDieArea()
        );

        System.out.printf(

                Locale.US,

                "ALU AREA REDUCTION: %.2f%%%n",

                aluResult.getAreaReductionPercentage()
        );

        System.out.println(
                "AUTOMATIC CHIP SIZING ENGINE READY"
        );

        System.out.println(
                "DAY 13 - STEP 3 COMPLETE"
        );

        System.out.println(
                "========================================"
        );
    }
}