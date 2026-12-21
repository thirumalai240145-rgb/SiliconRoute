package com.siliconroute.floorplan;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;

import com.siliconroute.eda.GateLibrary;
import com.siliconroute.eda.YosysDesign;
import com.siliconroute.eda.YosysNetlistImporter;

import com.siliconroute.floorplan.RealGatePlacer.PlacedGate;
import com.siliconroute.floorplan.RealGatePlacer.GatePlacementResult;
import com.siliconroute.floorplan.ExternalPortPlacer.Terminal;
import com.siliconroute.floorplan.ExternalPortPlacer.TerminalPlacementResult;

public final class FloorplanValidator {

    private static final Path NETLIST_DIRECTORY =
            Path.of(
                    System.getProperty("user.home"),
                    "Documents",
                    "SiliconRoute_EDA"
            );

    private FloorplanValidator() {
    }

    // =========================================
    // VALIDATION SEVERITY
    // =========================================

    public enum Severity {

        ERROR,

        WARNING
    }

    // =========================================
    // VALIDATION CATEGORIES
    // =========================================

    public enum Category {

        LOGICAL_DESIGN,

        CONFIGURATION,

        FLOORPLAN_FEASIBILITY,

        GATE_PLACEMENT,

        TERMINAL_PLACEMENT,

        CORE_BOUNDARY,

        ROW_ALIGNMENT,

        GATE_OVERLAP,

        CELL_SPACING,

        TERMINAL_INTERSECTION,

        AREA_INTEGRITY,

        ELECTRICAL_INTEGRITY,

        UTILIZATION
    }

    public enum ValidationStatus {

        VALID,

        VALID_WITH_WARNINGS,

        INVALID
    }

    // =========================================
    // IMMUTABLE VALIDATION ISSUE
    // =========================================

    public record ValidationIssue(

            Severity severity,

            Category category,

            String message

    ) {

        public ValidationIssue {

            Objects.requireNonNull(severity);
            Objects.requireNonNull(category);
            Objects.requireNonNull(message);
        }

        public void displayDetails() {

            System.out.println(

                    severity

                    + " | "

                    + category

                    + " | "

                    + message
            );
        }
    }

    // =========================================
    // IMMUTABLE VALIDATION REPORT
    // =========================================

    public static final class ValidationReport {

        private final String moduleName;

        private final FloorplanConfig config;

        private final int expectedGateCount;

        private final int placedGateCount;

        private final int expectedTerminalCount;

        private final int placedTerminalCount;

        private final long expectedCellArea;

        private final long placedCellArea;

        private final long gatePairsChecked;

        private final long gateTerminalPairsChecked;

        private final List<ValidationIssue> issues;

        private final long elapsedNanoseconds;

        private ValidationReport(

                String moduleName,

                FloorplanConfig config,

                int expectedGateCount,

                int placedGateCount,

                int expectedTerminalCount,

                int placedTerminalCount,

                long expectedCellArea,

                long placedCellArea,

                long gatePairsChecked,

                long gateTerminalPairsChecked,

                List<ValidationIssue> issues,

                long elapsedNanoseconds

        ) {

            this.moduleName = moduleName;

            this.config = config;

            this.expectedGateCount = expectedGateCount;

            this.placedGateCount = placedGateCount;

            this.expectedTerminalCount = expectedTerminalCount;

            this.placedTerminalCount = placedTerminalCount;

            this.expectedCellArea = expectedCellArea;

            this.placedCellArea = placedCellArea;

            this.gatePairsChecked = gatePairsChecked;

            this.gateTerminalPairsChecked =
                    gateTerminalPairsChecked;

            this.issues = List.copyOf(issues);

            this.elapsedNanoseconds = elapsedNanoseconds;
        }

        public String getModuleName() {

            return moduleName;
        }

        public FloorplanConfig getConfig() {

            return config;
        }

        public int getExpectedGateCount() {

            return expectedGateCount;
        }

        public int getPlacedGateCount() {

            return placedGateCount;
        }

        public int getExpectedTerminalCount() {

            return expectedTerminalCount;
        }

        public int getPlacedTerminalCount() {

            return placedTerminalCount;
        }

        public long getExpectedCellArea() {

            return expectedCellArea;
        }

        public long getPlacedCellArea() {

            return placedCellArea;
        }

        public long getGatePairsChecked() {

            return gatePairsChecked;
        }

        public long getGateTerminalPairsChecked() {

            return gateTerminalPairsChecked;
        }

        public List<ValidationIssue> getIssues() {

            return issues;
        }

        public List<ValidationIssue> getErrors() {

            return issues.stream()

                    .filter(issue ->

                            issue.severity() == Severity.ERROR
                    )

                    .toList();
        }

        public List<ValidationIssue> getWarnings() {

            return issues.stream()

                    .filter(issue ->

                            issue.severity() == Severity.WARNING
                    )

                    .toList();
        }

        public List<ValidationIssue> getIssuesByCategory(

                Category category

        ) {

            return issues.stream()

                    .filter(issue ->

                            issue.category() == category
                    )

                    .toList();
        }

        public int getErrorCount() {

            return getErrors().size();
        }

        public int getWarningCount() {

            return getWarnings().size();
        }

        public int getIssueCount() {

            return issues.size();
        }

        public boolean hasErrorsInCategory(

                Category category

        ) {

            return issues.stream()

                    .anyMatch(issue ->

                            issue.category() == category

                            && issue.severity() == Severity.ERROR
                    );
        }

        public boolean isValid() {

            return getErrorCount() == 0;
        }

        public boolean isWarningFree() {

            return getWarningCount() == 0;
        }

        public ValidationStatus getStatus() {

            if (!isValid()) {

                return ValidationStatus.INVALID;
            }

            if (!isWarningFree()) {

                return ValidationStatus.VALID_WITH_WARNINGS;
            }

            return ValidationStatus.VALID;
        }

        public double getGateCoverage() {

            if (expectedGateCount == 0) {

                return placedGateCount == 0 ? 100.0 : 0.0;
            }

            return placedGateCount

                    * 100.0 / expectedGateCount;
        }

        public double getTerminalCoverage() {

            if (expectedTerminalCount == 0) {

                return placedTerminalCount == 0 ? 100.0 : 0.0;
            }

            return placedTerminalCount

                    * 100.0 / expectedTerminalCount;
        }

        public double getCoreUtilization() {

            return config.calculateCoreUtilization(

                    placedCellArea
            );
        }

        public double getDieUtilization() {

            return config.calculateDieUtilization(

                    placedCellArea
            );
        }

        public double getElapsedMilliseconds() {

            return elapsedNanoseconds / 1_000_000.0;
        }

        public boolean isReadyForRouting() {

            return isValid()

                    && expectedGateCount == placedGateCount

                    && expectedTerminalCount == placedTerminalCount

                    && expectedCellArea == placedCellArea;
        }

        public boolean isRoutingVerified() {

            return false;
        }

        public boolean isManufacturingVerified() {

            return false;
        }

        public void displayIssues() {

            printSection("VALIDATION ISSUES");

            if (issues.isEmpty()) {

                System.out.println("No validation issues.");

                return;
            }

            for (ValidationIssue issue : issues) {

                issue.displayDetails();
            }
        }

        public void displaySummary() {

            printSection("FLOORPLAN VALIDATION REPORT");

            System.out.println(
                    "Module: " + moduleName
            );

            System.out.println(
                    "Status: " + getStatus()
            );

            System.out.println(

                    "Die dimensions: "

                            + config.getDieWidth()

                            + " x "

                            + config.getDieHeight()
            );

            System.out.println(
                    "Die area: " + config.getDieArea()
            );

            System.out.println(
                    "Core area: " + config.getCoreArea()
            );

            printSection("GATE PLACEMENT INTEGRITY");

            System.out.println(
                    "Expected gates: " + expectedGateCount
            );

            System.out.println(
                    "Placed gates: " + placedGateCount
            );

            System.out.println(
                    "Expected cell area: " + expectedCellArea
            );

            System.out.println(
                    "Placed cell area: " + placedCellArea
            );

            System.out.printf(

                    Locale.US,

                    "Gate coverage: %.2f%%%n",

                    getGateCoverage()
            );

            printSection("TERMINAL PLACEMENT INTEGRITY");

            System.out.println(
                    "Expected terminals: " + expectedTerminalCount
            );

            System.out.println(
                    "Placed terminals: " + placedTerminalCount
            );

            System.out.printf(

                    Locale.US,

                    "Terminal coverage: %.2f%%%n",

                    getTerminalCoverage()
            );

            printSection("PHYSICAL DESIGN CHECKS");

            System.out.println(
                    "Gate pairs checked: " + gatePairsChecked
            );

            System.out.println(

                    "Gate-terminal pairs checked: "

                            + gateTerminalPairsChecked
            );

            System.out.printf(

                    Locale.US,

                    "Core utilization: %.2f%%%n",

                    getCoreUtilization()
            );

            System.out.printf(

                    Locale.US,

                    "Die utilization: %.2f%%%n",

                    getDieUtilization()
            );

            for (Category category : Category.values()) {

                String status;

                if (hasErrorsInCategory(category)) {

                    status = "FAILED";

                } else if (!getIssuesByCategory(category).isEmpty()) {

                    status = "WARNING";

                } else {

                    status = "PASSED";
                }

                System.out.println(

                        category + ": " + status
                );
            }

            printSection("FINAL VALIDATION STATUS");

            System.out.println(
                    "Errors: " + getErrorCount()
            );

            System.out.println(
                    "Warnings: " + getWarningCount()
            );

            System.out.println(

                    "Floorplan validation: "

                            + getStatus()
            );

            System.out.println(

                    "Ready for routing stage: "

                            + (isReadyForRouting() ? "YES" : "NO")
            );

            System.out.println(
                    "Actual routing: NOT VERIFIED"
            );

            System.out.println(
                    "Manufacturing signoff: NOT PERFORMED"
            );

            System.out.println(
                    "Units: Abstract layout units"
            );

            System.out.printf(

                    Locale.US,

                    "Validation time: %.3f ms%n",

                    getElapsedMilliseconds()
            );

            if (!issues.isEmpty()) {

                displayIssues();
            }
        }
    }

    // =========================================
    // ADD VALIDATION ISSUES
    // =========================================

    private static void addError(

            List<ValidationIssue> issues,

            Category category,

            String message

    ) {

        issues.add(

                new ValidationIssue(

                        Severity.ERROR,

                        category,

                        message
                )
        );
    }

    private static void addWarning(

            List<ValidationIssue> issues,

            Category category,

            String message

    ) {

        issues.add(

                new ValidationIssue(

                        Severity.WARNING,

                        category,

                        message
                )
        );
    }

    // =========================================
    // CONFIGURATION COMPARISON
    // =========================================

    public static boolean configurationsMatch(

            FloorplanConfig first,

            FloorplanConfig second

    ) {

        Objects.requireNonNull(first);
        Objects.requireNonNull(second);

        return first.getDieWidth() == second.getDieWidth()

                && first.getDieHeight() == second.getDieHeight()

                && first.getLeftMargin() == second.getLeftMargin()

                && first.getRightMargin() == second.getRightMargin()

                && first.getTopMargin() == second.getTopMargin()

                && first.getBottomMargin() == second.getBottomMargin()

                && first.getCellSpacing() == second.getCellSpacing()

                && first.getRowSpacing() == second.getRowSpacing()

                && first.getRowHeight() == second.getRowHeight()

                && first.getTerminalSpacing()

                        == second.getTerminalSpacing()

                && Double.compare(

                        first.getTargetUtilization(),

                        second.getTargetUtilization()

                ) == 0;
    }

    // =========================================
    // RECTANGLE OVERLAP DETECTION
    // =========================================

    public static boolean gatesOverlap(

            PlacedGate first,

            PlacedGate second

    ) {

        long firstRight = (long) first.x() + first.width();

        long firstBottom = (long) first.y() + first.height();

        long secondRight = (long) second.x() + second.width();

        long secondBottom = (long) second.y() + second.height();

        return first.x() < secondRight

                && firstRight > second.x()

                && first.y() < secondBottom

                && firstBottom > second.y();
    }

    // =========================================
    // TERMINAL AND GATE INTERSECTION
    // =========================================

    public static boolean terminalIntersectsGate(

            Terminal terminal,

            PlacedGate gate

    ) {

        return terminal.x() >= gate.x()

                && terminal.x()

                        < (long) gate.x() + gate.width()

                && terminal.y() >= gate.y()

                && terminal.y()

                        < (long) gate.y() + gate.height();
    }

    // =========================================
    // VALIDATE COMPLETE PLACEMENT RESULTS
    // =========================================

    public static ValidationReport validate(

            YosysDesign design,

            GatePlacementResult gateResult,

            TerminalPlacementResult terminalResult

    ) {

        Objects.requireNonNull(design);

        Objects.requireNonNull(gateResult);

        Objects.requireNonNull(terminalResult);

        List<ValidationIssue> initialIssues =
                new ArrayList<>();

        if (!gateResult.isSuccessful()) {

            addError(

                    initialIssues,

                    Category.GATE_PLACEMENT,

                    "Gate placement result is incomplete"
            );
        }

        if (!terminalResult.isSuccessful()) {

            addError(

                    initialIssues,

                    Category.TERMINAL_PLACEMENT,

                    "Terminal placement result is incomplete"
            );
        }

        if (!design.getModuleName().equals(

                gateResult.getModuleName())) {

            addError(

                    initialIssues,

                    Category.CONFIGURATION,

                    "Gate placement module mismatch"
            );
        }

        if (!design.getModuleName().equals(

                terminalResult.getModuleName())) {

            addError(

                    initialIssues,

                    Category.CONFIGURATION,

                    "Terminal placement module mismatch"
            );
        }

        if (!configurationsMatch(

                gateResult.getConfig(),

                terminalResult.getConfig())) {

            addError(

                    initialIssues,

                    Category.CONFIGURATION,

                    "Gate and terminal configurations differ"
            );
        }

        return validateInternal(

                design,

                gateResult.getConfig(),

                gateResult.getPlacedGates(),

                terminalResult.getTerminals(),

                initialIssues
        );
    }

    // =========================================
    // VALIDATE RAW PHYSICAL GEOMETRY
    // =========================================

    public static ValidationReport validate(

            YosysDesign design,

            FloorplanConfig config,

            List<PlacedGate> gates,

            List<Terminal> terminals

    ) {

        return validateInternal(

                design,

                config,

                gates,

                terminals,

                List.of()
        );
    }

    // =========================================
    // MAIN VALIDATION ENGINE
    // =========================================

    private static ValidationReport validateInternal(

            YosysDesign design,

            FloorplanConfig config,

            List<PlacedGate> gates,

            List<Terminal> terminals,

            List<ValidationIssue> initialIssues

    ) {

        Objects.requireNonNull(design);

        Objects.requireNonNull(config);

        Objects.requireNonNull(gates);

        Objects.requireNonNull(terminals);

        long start = System.nanoTime();

        List<ValidationIssue> issues =

                new ArrayList<>(initialIssues);

        List<PlacedGate> safeGates = new ArrayList<>();

        List<Terminal> safeTerminals = new ArrayList<>();

        for (PlacedGate gate : gates) {

            if (gate == null) {

                addError(

                        issues,

                        Category.GATE_PLACEMENT,

                        "Null physical gate"
                );

            } else {

                safeGates.add(gate);
            }
        }

        for (Terminal terminal : terminals) {

            if (terminal == null) {

                addError(

                        issues,

                        Category.TERMINAL_PLACEMENT,

                        "Null physical terminal"
                );

            } else {

                safeTerminals.add(terminal);
            }
        }

        // =====================================
        // LOGICAL DESIGN VALIDATION
        // =====================================

        if (!design.isConnectivityBuilt()) {

            addError(

                    issues,

                    Category.LOGICAL_DESIGN,

                    "Logical connectivity has not been built"
            );

        } else {

            YosysDesign.ValidationReport logicalReport =

                    design.validateDesign();

            for (String error : logicalReport.errors()) {

                addError(

                        issues,

                        Category.LOGICAL_DESIGN,

                        error
                );
            }

            for (String warning : logicalReport.warnings()) {

                addWarning(

                        issues,

                        Category.LOGICAL_DESIGN,

                        warning
                );
            }
        }

        // =====================================
        // PHYSICAL AREA EXPECTATION
        // =====================================

        long expectedArea = -1;

        boolean mappingSuccessful = false;

        try {

            GateLibrary.PhysicalDesign physical =

                    GateLibrary.convertDesign(design);

            expectedArea = physical.getTotalCellArea();

            mappingSuccessful = true;

        } catch (IllegalArgumentException exception) {

            addError(

                    issues,

                    Category.LOGICAL_DESIGN,

                    "Physical gate mapping failed: "

                            + exception.getMessage()
            );
        }

        // =====================================
        // PRELIMINARY FLOORPLAN FEASIBILITY
        // =====================================

        if (mappingSuccessful && design.isConnectivityBuilt()) {

            FloorplanResult feasibility =

                    FloorplanResult.evaluate(design, config);

            for (String error : feasibility.getErrors()) {

                addError(

                        issues,

                        Category.FLOORPLAN_FEASIBILITY,

                        error
                );
            }

            for (String warning : feasibility.getWarnings()) {

                if (!warning.equals(

                        "Target core utilization exceeded")) {

                    addWarning(

                            issues,

                            Category.FLOORPLAN_FEASIBILITY,

                            warning
                    );
                }
            }
        }

        // =====================================
        // GATE COUNT VALIDATION
        // =====================================

        if (safeGates.size() != design.getCellCount()) {

            addError(

                    issues,

                    Category.GATE_PLACEMENT,

                    "Gate count mismatch: expected="

                            + design.getCellCount()

                            + ", actual="

                            + safeGates.size()
            );
        }

        // =====================================
        // TERMINAL COUNT VALIDATION
        // =====================================

        if (safeTerminals.size() != design.getTotalPortBits()) {

            addError(

                    issues,

                    Category.TERMINAL_PLACEMENT,

                    "Terminal count mismatch: expected="

                            + design.getTotalPortBits()

                            + ", actual="

                            + safeTerminals.size()
            );
        }

        // =====================================
        // UNIQUE GATE INSTANCE NAMES
        // =====================================

        Set<String> names = new HashSet<>();

        long placedArea = 0;

        for (PlacedGate gate : safeGates) {

            placedArea += (long) gate.width() * gate.height();

            if (!names.add(gate.instanceName())) {

                addError(

                        issues,

                        Category.GATE_PLACEMENT,

                        "Duplicate gate: "

                                + gate.instanceName()
                );
            }

            // Core boundary verification.

            if (!config.isInsideCore(

                    gate.x(),

                    gate.y(),

                    gate.width(),

                    gate.height())) {

                addError(

                        issues,

                        Category.CORE_BOUNDARY,

                        "Gate outside core: "

                                + gate.instanceName()
                );
            }

            // Row alignment verification.

            if (gate.rowIndex() >= config.getRowCount()) {

                addError(

                        issues,

                        Category.ROW_ALIGNMENT,

                        "Invalid row index: "

                                + gate.instanceName()
                );

            } else {

                if (!config.isInsidePlacementRow(

                        gate.rowIndex(),

                        gate.x(),

                        gate.y(),

                        gate.width(),

                        gate.height())) {

                    addError(

                            issues,

                            Category.ROW_ALIGNMENT,

                            "Gate outside assigned row: "

                                    + gate.instanceName()
                    );
                }

                if (gate.y()

                        != config.getRowY(gate.rowIndex())) {

                    addError(

                            issues,

                            Category.ROW_ALIGNMENT,

                            "Gate not aligned to row origin: "

                                    + gate.instanceName()
                    );
                }
            }
        }

        // =====================================
        // AREA INTEGRITY
        // =====================================

        if (mappingSuccessful && placedArea != expectedArea) {

            addError(

                    issues,

                    Category.AREA_INTEGRITY,

                    "Cell area mismatch: expected="

                            + expectedArea

                            + ", actual="

                            + placedArea
            );
        }

        // =====================================
        // GATE OVERLAP AND SPACING
        // =====================================

        long gatePairsChecked = 0;

        for (int i = 0; i < safeGates.size(); i++) {

            PlacedGate first = safeGates.get(i);

            for (int j = i + 1; j < safeGates.size(); j++) {

                PlacedGate second = safeGates.get(j);

                gatePairsChecked++;

                if (gatesOverlap(first, second)) {

                    addError(

                            issues,

                            Category.GATE_OVERLAP,

                            first.instanceName()

                                    + " overlaps "

                                    + second.instanceName()
                    );
                }

                if (first.rowIndex() == second.rowIndex()) {

                    long gap;

                    if (first.x() <= second.x()) {

                        gap = (long) second.x()

                                - first.x()

                                - first.width();

                    } else {

                        gap = (long) first.x()

                                - second.x()

                                - second.width();
                    }

                    if (gap < config.getCellSpacing()) {

                        addError(

                                issues,

                                Category.CELL_SPACING,

                                "Insufficient horizontal spacing: "

                                        + first.instanceName()

                                        + " and "

                                        + second.instanceName()
                        );
                    }
                }
            }
        }

        // =====================================
        // GATE IDENTITY AND SPECIFICATION
        // =====================================

        if (mappingSuccessful) {

            for (String error :

                    RealGatePlacer.validatePlacement(

                            design,

                            config,

                            safeGates
                    )) {

                addError(

                        issues,

                        Category.GATE_PLACEMENT,

                        error
                );
            }
        }

        // =====================================
        // EXTERNAL TERMINAL VALIDATION
        // =====================================

        for (String error :

                ExternalPortPlacer.validateTerminals(

                        design,

                        config,

                        safeTerminals
                )) {

            addError(

                    issues,

                    Category.TERMINAL_PLACEMENT,

                    error
            );
        }

        // =====================================
        // ELECTRICAL REFERENCE VALIDATION
        // =====================================

        if (design.isConnectivityBuilt()) {

            for (Terminal terminal : safeTerminals) {

                if (terminal.bit().isSignal()) {

                    int signalId = terminal.bit().getSignalId();

                    if (design.findSignalNet(signalId).isEmpty()) {

                        addError(

                                issues,

                                Category.ELECTRICAL_INTEGRITY,

                                "Unknown signal reference: "

                                        + terminal.getName()

                                        + " -> "

                                        + signalId
                        );
                    }
                }
            }
        }

        // =====================================
        // GATE AND TERMINAL INTERSECTIONS
        // =====================================

        long gateTerminalPairsChecked = 0;

        for (Terminal terminal : safeTerminals) {

            for (PlacedGate gate : safeGates) {

                gateTerminalPairsChecked++;

                if (terminalIntersectsGate(terminal, gate)) {

                    addError(

                            issues,

                            Category.TERMINAL_INTERSECTION,

                            terminal.getName()

                                    + " intersects "

                                    + gate.instanceName()
                    );
                }
            }
        }

        // =====================================
        // UTILIZATION VALIDATION
        // =====================================

        double coreUtilization =

                config.calculateCoreUtilization(placedArea);

        if (coreUtilization > config.getTargetUtilization()) {

            addWarning(

                    issues,

                    Category.UTILIZATION,

                    "Target core utilization exceeded"
            );
        }

        if (placedArea > config.getCoreArea()) {

            addError(

                    issues,

                    Category.AREA_INTEGRITY,

                    "Placed cell area exceeds core area"
            );
        }

        // =====================================
        // RETURN IMMUTABLE VALIDATION REPORT
        // =====================================

        return new ValidationReport(

                design.getModuleName(),

                config,

                design.getCellCount(),

                safeGates.size(),

                design.getTotalPortBits(),

                safeTerminals.size(),

                expectedArea,

                placedArea,

                gatePairsChecked,

                gateTerminalPairsChecked,

                issues,

                System.nanoTime() - start
        );
    }

    // =========================================
    // TEST UTILITIES
    // =========================================

    private static YosysDesign loadDesign(

            String module

    ) throws IOException {

        return new YosysNetlistImporter()

                .importNetlist(

                        NETLIST_DIRECTORY.resolve(

                                module + ".json"
                        ),

                        module
                );
    }

    private static void require(

            boolean condition,

            String message

    ) {

        if (!condition) {

            throw new AssertionError(message);
        }
    }

    private static void printSection(String title) {

        System.out.println();

        System.out.println(
                "========================================"
        );

        System.out.println(title);

        System.out.println(
                "========================================"
        );
    }

    private static void passed(int number) {

        System.out.println(
                "TEST " + number + " PASSED"
        );
    }

    private static PlacedGate moveGate(

            PlacedGate original,

            int x,

            int y,

            int rowIndex

    ) {

        return new PlacedGate(

                original.instanceName(),

                original.gateType(),

                original.width(),

                original.height(),

                x,

                y,

                rowIndex
        );
    }

    // =========================================
    // MAIN TEST PROGRAM
    // =========================================

    public static void main(String[] args)

            throws IOException {

        printSection(

                "SILICONROUTE V12 - FLOORPLAN VALIDATOR"
        );

        System.out.println(
                "Development: Day 13 - Step 6"
        );

        System.out.println(
                "Netlist directory: " + NETLIST_DIRECTORY
        );

        YosysDesign alu = loadDesign("alu_4bit");

        DynamicFloorplanner.OptimizationResult plan =

                DynamicFloorplanner.optimize(alu);

        FloorplanConfig config =

                plan.getSelectedConfig().orElseThrow();

        GatePlacementResult gateResult =

                RealGatePlacer.place(alu, config);

        TerminalPlacementResult terminalResult =

                ExternalPortPlacer.place(alu, config);

        List<PlacedGate> gates =

                gateResult.getPlacedGates();

        List<Terminal> terminals =

                terminalResult.getTerminals();

        // =====================================
        // TEST 1: VALID ALU FLOORPLAN
        // =====================================

        printSection("TEST 1: VALID ALU FLOORPLAN");

        ValidationReport report = validate(

                alu,

                gateResult,

                terminalResult
        );

        report.displaySummary();

        require(

                report.isValid(),

                report.getErrors().toString()
        );

        require(

                report.getWarningCount() == 0,

                "Unexpected ALU warnings"
        );

        require(

                report.getStatus() == ValidationStatus.VALID,

                "Incorrect validation status"
        );

        passed(1);

        // =====================================
        // TEST 2: GATE COUNT INTEGRITY
        // =====================================

        printSection("TEST 2: GATE COUNT INTEGRITY");

        require(

                report.getExpectedGateCount() == 119,

                "Incorrect expected gate count"
        );

        require(

                report.getPlacedGateCount() == 119,

                "Incorrect placed gate count"
        );

        require(

                report.getGateCoverage() == 100.0,

                "Gate coverage incomplete"
        );

        passed(2);

        // =====================================
        // TEST 3: TERMINAL COUNT INTEGRITY
        // =====================================

        printSection("TEST 3: TERMINAL COUNT INTEGRITY");

        require(

                report.getExpectedTerminalCount() == 18,

                "Incorrect expected terminal count"
        );

        require(

                report.getPlacedTerminalCount() == 18,

                "Incorrect placed terminal count"
        );

        require(

                report.getTerminalCoverage() == 100.0,

                "Terminal coverage incomplete"
        );

        passed(3);

        // =====================================
        // TEST 4: AREA INTEGRITY
        // =====================================

        printSection("TEST 4: AREA INTEGRITY");

        require(

                report.getExpectedCellArea() == 1017,

                "Incorrect expected cell area"
        );

        require(

                report.getPlacedCellArea() == 1017,

                "Incorrect placed cell area"
        );

        passed(4);

        // =====================================
        // TEST 5: PAIR CHECK STATISTICS
        // =====================================

        printSection("TEST 5: PAIR CHECK STATISTICS");

        require(

                report.getGatePairsChecked() == 7021,

                "Incorrect gate pair count"
        );

        require(

                report.getGateTerminalPairsChecked() == 2142,

                "Incorrect gate-terminal pair count"
        );

        System.out.println(

                "Gate pairs checked: "

                        + report.getGatePairsChecked()
        );

        System.out.println(

                "Gate-terminal pairs checked: "

                        + report.getGateTerminalPairsChecked()
        );

        passed(5);

        // =====================================
        // TEST 6: OVERLAP DETECTION
        // =====================================

        printSection("TEST 6: OVERLAP DETECTION");

        List<PlacedGate> overlapping =

                new ArrayList<>(gates);

        PlacedGate first = overlapping.get(0);

        PlacedGate second = overlapping.get(1);

        overlapping.set(

                1,

                moveGate(

                        second,

                        first.x(),

                        first.y(),

                        first.rowIndex()
                )
        );

        ValidationReport overlapReport = validate(

                alu,

                config,

                overlapping,

                terminals
        );

        require(

                !overlapReport.isValid(),

                "Overlapping gates accepted"
        );

        require(

                overlapReport.hasErrorsInCategory(

                        Category.GATE_OVERLAP
                ),

                "Gate overlap not detected"
        );

        System.out.println("Gate overlap: DETECTED");

        passed(6);

        // =====================================
        // TEST 7: CORE BOUNDARY VIOLATION
        // =====================================

        printSection("TEST 7: CORE BOUNDARY VIOLATION");

        List<PlacedGate> outside =

                new ArrayList<>(gates);

        outside.set(

                0,

                moveGate(

                        first,

                        0,

                        0,

                        first.rowIndex()
                )
        );

        ValidationReport outsideReport = validate(

                alu,

                config,

                outside,

                terminals
        );

        require(

                outsideReport.hasErrorsInCategory(

                        Category.CORE_BOUNDARY
                ),

                "Core boundary violation not detected"
        );

        passed(7);

        // =====================================
        // TEST 8: ROW ALIGNMENT VIOLATION
        // =====================================

        printSection("TEST 8: ROW ALIGNMENT VIOLATION");

        List<PlacedGate> invalidRow =

                new ArrayList<>(gates);

        invalidRow.set(

                0,

                moveGate(

                        first,

                        first.x(),

                        first.y(),

                        config.getRowCount()
                )
        );

        ValidationReport rowReport = validate(

                alu,

                config,

                invalidRow,

                terminals
        );

        require(

                rowReport.hasErrorsInCategory(

                        Category.ROW_ALIGNMENT
                ),

                "Invalid row not detected"
        );

        passed(8);

        // =====================================
        // TEST 9: CELL SPACING VIOLATION
        // =====================================

        printSection("TEST 9: CELL SPACING VIOLATION");

        List<PlacedGate> insufficientSpacing =

                new ArrayList<>(gates);

        insufficientSpacing.set(

                1,

                moveGate(

                        second,

                        first.getRight(),

                        first.y(),

                        first.rowIndex()
                )
        );

        ValidationReport spacingReport = validate(

                alu,

                config,

                insufficientSpacing,

                terminals
        );

        require(

                spacingReport.hasErrorsInCategory(

                        Category.CELL_SPACING
                ),

                "Spacing violation not detected"
        );

        passed(9);

        // =====================================
        // TEST 10: MISSING GATE
        // =====================================

        printSection("TEST 10: MISSING GATE");

        List<PlacedGate> missingGate =

                new ArrayList<>(gates);

        missingGate.remove(0);

        ValidationReport missingGateReport = validate(

                alu,

                config,

                missingGate,

                terminals
        );

        require(

                missingGateReport.hasErrorsInCategory(

                        Category.GATE_PLACEMENT
                ),

                "Missing gate not detected"
        );

        require(

                missingGateReport.hasErrorsInCategory(

                        Category.AREA_INTEGRITY
                ),

                "Missing gate area not detected"
        );

        passed(10);

        // =====================================
        // TEST 11: DUPLICATE GATE
        // =====================================

        printSection("TEST 11: DUPLICATE GATE");

        List<PlacedGate> duplicateGate =

                new ArrayList<>(gates);

        duplicateGate.add(first);

        ValidationReport duplicateGateReport = validate(

                alu,

                config,

                duplicateGate,

                terminals
        );

        require(

                duplicateGateReport.hasErrorsInCategory(

                        Category.GATE_PLACEMENT
                ),

                "Duplicate gate not detected"
        );

        passed(11);

        // =====================================
        // TEST 12: MISSING TERMINAL
        // =====================================

        printSection("TEST 12: MISSING TERMINAL");

        List<Terminal> missingTerminal =

                new ArrayList<>(terminals);

        missingTerminal.remove(0);

        ValidationReport missingTerminalReport = validate(

                alu,

                config,

                gates,

                missingTerminal
        );

        require(

                missingTerminalReport.hasErrorsInCategory(

                        Category.TERMINAL_PLACEMENT
                ),

                "Missing terminal not detected"
        );

        passed(12);

        // =====================================
        // TEST 13: DUPLICATE TERMINAL
        // =====================================

        printSection("TEST 13: DUPLICATE TERMINAL");

        List<Terminal> duplicateTerminal =

                new ArrayList<>(terminals);

        duplicateTerminal.add(terminals.get(0));

        ValidationReport duplicateTerminalReport = validate(

                alu,

                config,

                gates,

                duplicateTerminal
        );

        require(

                duplicateTerminalReport.hasErrorsInCategory(

                        Category.TERMINAL_PLACEMENT
                ),

                "Duplicate terminal not detected"
        );

        passed(13);

        // =====================================
        // TEST 14: GATE-TERMINAL INTERSECTION
        // =====================================

        printSection(

                "TEST 14: GATE-TERMINAL INTERSECTION"
        );

        List<Terminal> intersecting =

                new ArrayList<>(terminals);

        Terminal original = intersecting.get(0);

        intersecting.set(

                0,

                new Terminal(

                        original.portName(),

                        original.portWidth(),

                        original.bitPosition(),

                        original.verilogIndex(),

                        original.direction(),

                        original.bit(),

                        original.side(),

                        original.slotIndex(),

                        first.x(),

                        first.y()
                )
        );

        ValidationReport intersectionReport = validate(

                alu,

                config,

                gates,

                intersecting
        );

        require(

                intersectionReport.hasErrorsInCategory(

                        Category.TERMINAL_INTERSECTION
                ),

                "Gate-terminal intersection not detected"
        );

        passed(14);

        // =====================================
        // TEST 15: ELECTRICAL REFERENCE ERROR
        // =====================================

        printSection("TEST 15: ELECTRICAL REFERENCE ERROR");

        List<Terminal> invalidElectrical =

                new ArrayList<>(terminals);

        int unknownSignal = Integer.MAX_VALUE;

        require(

                alu.findSignalNet(unknownSignal).isEmpty(),

                "Test signal unexpectedly exists"
        );

        invalidElectrical.set(

                0,

                new Terminal(

                        original.portName(),

                        original.portWidth(),

                        original.bitPosition(),

                        original.verilogIndex(),

                        original.direction(),

                        com.siliconroute.eda.YosysCell.BitRef

                                .signal(unknownSignal),

                        original.side(),

                        original.slotIndex(),

                        original.x(),

                        original.y()
                )
        );

        ValidationReport electricalReport = validate(

                alu,

                config,

                gates,

                invalidElectrical
        );

        require(

                electricalReport.hasErrorsInCategory(

                        Category.ELECTRICAL_INTEGRITY
                ),

                "Unknown electrical signal not detected"
        );

        passed(15);

        // =====================================
        // TEST 16: CONFIGURATION MISMATCH
        // =====================================

        printSection("TEST 16: CONFIGURATION MISMATCH");

        TerminalPlacementResult differentConfig =

                ExternalPortPlacer.place(

                        alu,

                        FloorplanConfig.createDefault()
                );

        ValidationReport mismatchReport = validate(

                alu,

                gateResult,

                differentConfig
        );

        require(

                mismatchReport.hasErrorsInCategory(

                        Category.CONFIGURATION
                ),

                "Configuration mismatch not detected"
        );

        passed(16);

        // =====================================
        // TEST 17: UTILIZATION WARNING
        // =====================================

        printSection("TEST 17: UTILIZATION WARNING");

        FloorplanConfig strictTarget =

                config.withTargetUtilization(35.0);

        ValidationReport utilizationReport = validate(

                alu,

                strictTarget,

                gates,

                terminals
        );

        require(

                utilizationReport.isValid(),

                "Utilization warning incorrectly became error"
        );

        require(

                utilizationReport.getStatus()

                        == ValidationStatus.VALID_WITH_WARNINGS,

                "Incorrect warning status"
        );

        require(

                !utilizationReport.getIssuesByCategory(

                        Category.UTILIZATION

                ).isEmpty(),

                "Utilization warning missing"
        );

        passed(17);

        // =====================================
        // TEST 18: IMMUTABLE VALIDATION REPORT
        // =====================================

        printSection("TEST 18: IMMUTABLE VALIDATION REPORT");

        boolean immutable = false;

        try {

            overlapReport.getIssues().clear();

        } catch (UnsupportedOperationException exception) {

            immutable = true;
        }

        require(

                immutable,

                "Validation issues are mutable"
        );

        passed(18);

        // =====================================
        // TEST 19: ROUTING STATUS INTEGRITY
        // =====================================

        printSection("TEST 19: ROUTING STATUS INTEGRITY");

        require(

                report.isReadyForRouting(),

                "Valid floorplan not ready for routing stage"
        );

        require(

                !overlapReport.isReadyForRouting(),

                "Invalid floorplan marked routing-ready"
        );

        require(

                !report.isRoutingVerified(),

                "Routing has not been performed"
        );

        require(

                !report.isManufacturingVerified(),

                "Manufacturing signoff has not been performed"
        );

        passed(19);

        // =====================================
        // TEST 20: ALL FIVE HARDWARE DESIGNS
        // =====================================

        printSection("TEST 20: ALL FIVE HARDWARE DESIGNS");

        String[] modules = {

                "simple_and",

                "half_adder",

                "full_adder",

                "ripple_carry_adder",

                "alu_4bit"
        };

        int totalGates = 0;

        int totalTerminals = 0;

        int totalErrors = 0;

        int totalWarnings = 0;

        long totalArea = 0;

        long totalGatePairs = 0;

        long totalGateTerminalPairs = 0;

        double totalTime = 0.0;

        for (String module : modules) {

            YosysDesign design = loadDesign(module);

            DynamicFloorplanner.OptimizationResult optimized =

                    DynamicFloorplanner.optimize(design);

            FloorplanConfig selected =

                    optimized.getSelectedConfig().orElseThrow();

            GatePlacementResult placed =

                    RealGatePlacer.place(design, selected);

            TerminalPlacementResult ports =

                    ExternalPortPlacer.place(design, selected);

            ValidationReport result = validate(

                    design,

                    placed,

                    ports
            );

            require(

                    result.isValid(),

                    module + ": " + result.getErrors()
            );

            require(

                    result.isReadyForRouting(),

                    module + " is not routing-ready"
            );

            totalGates += result.getPlacedGateCount();

            totalTerminals += result.getPlacedTerminalCount();

            totalArea += result.getPlacedCellArea();

            totalErrors += result.getErrorCount();

            totalWarnings += result.getWarningCount();

            totalGatePairs += result.getGatePairsChecked();

            totalGateTerminalPairs +=

                    result.getGateTerminalPairsChecked();

            totalTime += result.getElapsedMilliseconds();

            System.out.printf(

                    Locale.US,

                    "%s | Die=%dx%d | Gates=%d | "
                            + "Terminals=%d | Errors=%d | "
                            + "Warnings=%d | Status=%s | "
                            + "Time=%.3f ms%n",

                    module,

                    selected.getDieWidth(),

                    selected.getDieHeight(),

                    result.getPlacedGateCount(),

                    result.getPlacedTerminalCount(),

                    result.getErrorCount(),

                    result.getWarningCount(),

                    result.getStatus(),

                    result.getElapsedMilliseconds()
            );
        }

        require(

                totalGates == 147,

                "Combined gate count mismatch"
        );

        require(

                totalArea == 1290,

                "Combined cell area mismatch"
        );

        require(

                totalErrors == 0,

                "Combined validation errors detected"
        );

        require(

                totalGatePairs == 7222,

                "Combined gate pair count mismatch"
        );

        System.out.println(

                "Validated designs: " + modules.length
        );

        System.out.println(
                "Combined gates: " + totalGates
        );

        System.out.println(
                "Combined terminals: " + totalTerminals
        );

        System.out.println(
                "Combined cell area: " + totalArea
        );

        System.out.println(
                "Combined gate pairs: " + totalGatePairs
        );

        System.out.println(

                "Combined gate-terminal pairs: "

                        + totalGateTerminalPairs
        );

        System.out.println(
                "Combined errors: " + totalErrors
        );

        System.out.println(
                "Combined warnings: " + totalWarnings
        );

        System.out.printf(

                Locale.US,

                "Combined validation time: %.3f ms%n",

                totalTime
        );

        passed(20);

        // =====================================
        // TEST 21: EXISTING DESIGN INTEGRITY
        // =====================================

        printSection("TEST 21: EXISTING DESIGN INTEGRITY");

        require(

                alu.getCellCount() == 119,

                "Original ALU cell count changed"
        );

        require(

                alu.getConnectedSignalCount() == 130,

                "Original ALU connectivity changed"
        );

        require(

                alu.getTotalEndpointCount() == 375,

                "Original ALU endpoint count changed"
        );

        require(

                gateResult.isSuccessful(),

                "Original gate placement changed"
        );

        require(

                terminalResult.isSuccessful(),

                "Original terminal placement changed"
        );

        require(

                validate(

                        alu,

                        gateResult,

                        terminalResult

                ).isValid(),

                "Original floorplan changed"
        );

        System.out.println("Original logical design: PRESERVED");

        System.out.println("Original gate placement: PRESERVED");

        System.out.println("Original terminal placement: PRESERVED");

        passed(21);

        // =====================================
        // FINAL VERIFICATION REPORT
        // =====================================

        printSection("FINAL VERIFICATION REPORT");

        System.out.println("Valid ALU floorplan: PASSED");

        System.out.println("Gate count integrity: PASSED");

        System.out.println("Terminal count integrity: PASSED");

        System.out.println("Area integrity: PASSED");

        System.out.println("Pair check statistics: PASSED");

        System.out.println("Overlap detection: PASSED");

        System.out.println("Core boundary detection: PASSED");

        System.out.println("Row alignment detection: PASSED");

        System.out.println("Spacing violation detection: PASSED");

        System.out.println("Missing gate detection: PASSED");

        System.out.println("Duplicate gate detection: PASSED");

        System.out.println("Missing terminal detection: PASSED");

        System.out.println("Duplicate terminal detection: PASSED");

        System.out.println("Gate-terminal intersection: PASSED");

        System.out.println("Electrical integrity: PASSED");

        System.out.println("Configuration integrity: PASSED");

        System.out.println("Utilization warnings: PASSED");

        System.out.println("Immutable validation report: PASSED");

        System.out.println("Routing status integrity: PASSED");

        System.out.println("All five hardware designs: PASSED");

        System.out.println("Existing design integrity: PASSED");

        printSection(

                "ALL 21 FLOORPLAN VALIDATOR TESTS PASSED!"
        );

        System.out.println(
                "ALL 5 REAL HARDWARE FLOORPLANS VALIDATED!"
        );

        System.out.println(
                "TOTAL VALIDATED GATES: " + totalGates
        );

        System.out.println(
                "TOTAL VALIDATED TERMINALS: " + totalTerminals
        );

        System.out.println(
                "TOTAL VALIDATED CELL AREA: " + totalArea
        );

        System.out.println(
                "TOTAL GATE PAIRS CHECKED: " + totalGatePairs
        );

        System.out.println(
                "ALU VALIDATION ERRORS: " + report.getErrorCount()
        );

        System.out.println(
                "ALU VALIDATION WARNINGS: " + report.getWarningCount()
        );

        System.out.println(
                "COMBINED VALIDATION ERRORS: " + totalErrors
        );

        System.out.println(
                "PHYSICAL FLOORPLAN VALIDATION ENGINE READY"
        );

        System.out.println(
                "READY FOR ROUTING STAGE: YES"
        );

        System.out.println(
                "ACTUAL ROUTING: NOT PERFORMED"
        );

        System.out.println(
                "MANUFACTURING SIGNOFF: NOT PERFORMED"
        );

        System.out.println(
                "DAY 13 - STEP 6 COMPLETE"
        );

        System.out.println(
                "========================================"
        );
    }
}