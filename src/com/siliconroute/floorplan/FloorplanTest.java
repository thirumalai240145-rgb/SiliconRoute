package com.siliconroute.floorplan;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import com.siliconroute.eda.GateLibrary;
import com.siliconroute.eda.YosysDesign;
import com.siliconroute.eda.YosysNetlistImporter;

import com.siliconroute.floorplan.RealGatePlacer.PlacedGate;
import com.siliconroute.floorplan.RealGatePlacer.PlacementStrategy;
import com.siliconroute.floorplan.RealGatePlacer.GatePlacementResult;

import com.siliconroute.floorplan.ExternalPortPlacer.Terminal;
import com.siliconroute.floorplan.ExternalPortPlacer.TerminalPlacementResult;

import com.siliconroute.floorplan.FloorplanValidator.ValidationReport;
import com.siliconroute.floorplan.FloorplanVisualizer.FloorplanSnapshot;

public final class FloorplanTest {

    private static final Path NETLIST_DIRECTORY =
            Path.of(
                    System.getProperty("user.home"),
                    "Documents",
                    "SiliconRoute_EDA"
            );

    private static final String[] MODULES = {
            "simple_and",
            "half_adder",
            "full_adder",
            "ripple_carry_adder",
            "alu_4bit"
    };

    private static final int[] EXPECTED_GATES = {
            1, 2, 5, 20, 119
    };

    private static final long[] EXPECTED_AREAS = {
            9, 24, 48, 192, 1017
    };

    private static final int[] EXPECTED_SIGNALS = {
            3, 4, 8, 29, 130
    };

    private static final int[] EXPECTED_ENDPOINTS = {
            6, 10, 20, 74, 375
    };

    private static final int[] EXPECTED_WIDTHS = {
            10, 12, 15, 24, 64
    };

    private static final int[] EXPECTED_HEIGHTS = {
            11, 15, 18, 30, 45
    };

    private static int passedTests = 0;
    private static int failedTests = 0;

    private FloorplanTest() {
    }

    // =========================================
    // INTEGRATION TEST DATA
    // =========================================

    private record TestDesign(
            YosysDesign design,
            GateLibrary.PhysicalDesign physical,
            DynamicFloorplanner.OptimizationResult optimization,
            FloorplanConfig config,
            FloorplanResult feasibility,
            GatePlacementResult firstFit,
            GatePlacementResult bestFit,
            TerminalPlacementResult terminals,
            ValidationReport firstValidation,
            ValidationReport bestValidation
    ) {
    }

    // =========================================
    // TEST EXECUTION INTERFACE
    // =========================================

    @FunctionalInterface
    private interface TestAction {

        void execute() throws Exception;
    }

    private static void require(
            boolean condition,
            String message
    ) {

        if (!condition) {
            throw new AssertionError(message);
        }
    }

    private static void requireClose(
            double actual,
            double expected,
            double tolerance,
            String message
    ) {

        require(
                Double.isFinite(actual)
                        && Math.abs(actual - expected) <= tolerance,
                message
                        + " | Expected=" + expected
                        + " | Actual=" + actual
        );
    }

    private static void runTest(
            String name,
            TestAction action
    ) {

        int number = passedTests + failedTests + 1;

        try {

            action.execute();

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

    private static void printSection(String title) {

        System.out.println();

        System.out.println(
                "=================================================="
        );

        System.out.println(title);

        System.out.println(
                "=================================================="
        );
    }

    // =========================================
    // COMPLETE FLOORPLAN PIPELINE
    // =========================================

    private static TestDesign prepareDesign(
            String module
    ) throws Exception {

        YosysDesign design =
                new YosysNetlistImporter().importNetlist(
                        NETLIST_DIRECTORY.resolve(module + ".json"),
                        module
                );

        GateLibrary.PhysicalDesign physical =
                GateLibrary.convertDesign(design);

        DynamicFloorplanner.OptimizationResult optimization =
                DynamicFloorplanner.optimize(design);

        FloorplanConfig config =
                optimization.getSelectedConfig().orElseThrow(
                        () -> new IllegalStateException(
                                "No floorplan found for " + module
                        )
                );

        FloorplanResult feasibility =
                FloorplanResult.evaluate(design, config);

        GatePlacementResult firstFit =
                RealGatePlacer.place(
                        design,
                        config,
                        PlacementStrategy.FIRST_FIT_DECREASING
                );

        GatePlacementResult bestFit =
                RealGatePlacer.place(
                        design,
                        config,
                        PlacementStrategy.BEST_FIT_DECREASING
                );

        TerminalPlacementResult terminals =
                ExternalPortPlacer.place(design, config);

        ValidationReport firstValidation =
                FloorplanValidator.validate(
                        design,
                        firstFit,
                        terminals
                );

        ValidationReport bestValidation =
                FloorplanValidator.validate(
                        design,
                        bestFit,
                        terminals
                );

        return new TestDesign(
                design,
                physical,
                optimization,
                config,
                feasibility,
                firstFit,
                bestFit,
                terminals,
                firstValidation,
                bestValidation
        );
    }

    // =========================================
    // INDEPENDENT GEOMETRY VERIFICATION
    // =========================================

    private static boolean independentlyOverlap(
            PlacedGate first,
            PlacedGate second
    ) {

        long left = Math.max(first.x(), second.x());

        long right = Math.min(
                (long) first.x() + first.width(),
                (long) second.x() + second.width()
        );

        long top = Math.max(first.y(), second.y());

        long bottom = Math.min(
                (long) first.y() + first.height(),
                (long) second.y() + second.height()
        );

        return right > left && bottom > top;
    }

    private static void verifyGateGeometry(
            FloorplanConfig config,
            List<PlacedGate> gates
    ) {

        Set<String> names = new HashSet<>();

        for (PlacedGate gate : gates) {

            require(
                    names.add(gate.instanceName()),
                    "Duplicate gate: " + gate.instanceName()
            );

            require(
                    gate.width() > 0 && gate.height() > 0,
                    "Invalid gate dimensions"
            );

            require(
                    gate.x() >= config.getCoreX()
                            && gate.y() >= config.getCoreY()
                            && (long) gate.x() + gate.width()
                                    <= config.getCoreRight()
                            && (long) gate.y() + gate.height()
                                    <= config.getCoreBottom(),
                    "Gate outside core: " + gate.instanceName()
            );

            require(
                    gate.rowIndex() >= 0
                            && gate.rowIndex() < config.getRowCount(),
                    "Invalid row index"
            );

            require(
                    gate.y() == config.getRowY(gate.rowIndex()),
                    "Gate is not row aligned"
            );

            require(
                    gate.height() <= config.getRowHeight(),
                    "Gate exceeds row height"
            );
        }

        for (int i = 0; i < gates.size(); i++) {

            PlacedGate first = gates.get(i);

            for (int j = i + 1; j < gates.size(); j++) {

                PlacedGate second = gates.get(j);

                require(
                        !independentlyOverlap(first, second),
                        "Overlapping gates detected"
                );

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

                    require(
                            gap >= config.getCellSpacing(),
                            "Horizontal cell spacing violation"
                    );
                }
            }
        }
    }

    // =========================================
    // INDEPENDENT TERMINAL VERIFICATION
    // =========================================

    private static void verifyTerminalGeometry(
            TestDesign test
    ) {

        FloorplanConfig config = test.config();

        List<Terminal> terminals =
                test.terminals().getTerminals();

        Set<String> positions = new HashSet<>();

        Set<String> identities = new HashSet<>();

        for (Terminal terminal : terminals) {

            int x = terminal.x();

            int y = terminal.y();

            require(
                    x >= 0 && x < config.getDieWidth()
                            && y >= 0 && y < config.getDieHeight(),
                    "Terminal outside die"
            );

            boolean left = x == 0;

            boolean right =
                    x == config.getDieWidth() - 1;

            boolean top = y == 0;

            boolean bottom =
                    y == config.getDieHeight() - 1;

            require(
                    left || right || top || bottom,
                    "Terminal not on die boundary"
            );

            require(
                    !((left || right) && (top || bottom)),
                    "Terminal occupies reserved corner"
            );

            require(
                    positions.add(x + ":" + y),
                    "Duplicate terminal coordinate"
            );

            require(
                    identities.add(
                            terminal.portName()
                                    + ":" + terminal.bitPosition()
                    ),
                    "Duplicate terminal identity"
            );

            String direction =
                    terminal.direction()
                            .toString()
                            .toLowerCase(Locale.ROOT);

            switch (direction) {

                case "input" ->
                    require(left, "Input not on left edge");

                case "output" ->
                    require(right, "Output not on right edge");

                case "inout" ->
                    require(top, "Inout not on top edge");

                default ->
                    throw new AssertionError(
                            "Unknown terminal direction"
                    );
            }

            var port =
                    test.design().getPorts().get(
                            terminal.portName()
                    );

            require(port != null, "Unknown logical port");

            require(
                    terminal.bitPosition() >= 0
                            && terminal.bitPosition() < port.getWidth(),
                    "Invalid port bit position"
            );

            require(
                    terminal.bit().equals(
                            port.getBit(terminal.bitPosition())
                    ),
                    "Terminal electrical reference mismatch"
            );

            require(
                    terminal.verilogIndex()
                            == port.getVerilogIndex(
                                    terminal.bitPosition()
                            ),
                    "Verilog bit index mismatch"
            );
        }

        for (int i = 0; i < terminals.size(); i++) {

            Terminal first = terminals.get(i);

            for (int j = i + 1; j < terminals.size(); j++) {

                Terminal second = terminals.get(j);

                if (first.side().equals(second.side())) {

                    long distance =
                            Math.abs((long) first.x() - second.x())
                            + Math.abs((long) first.y() - second.y());

                    require(
                            distance >= config.getTerminalSpacing(),
                            "Terminal spacing violation"
                    );
                }
            }
        }
    }

    // =========================================
    // MAIN INTEGRATION TEST PROGRAM
    // =========================================

    public static void main(String[] args) throws Exception {

        passedTests = 0;

        failedTests = 0;

        long start = System.nanoTime();

        printSection(
                "SILICONROUTE V12 - FINAL INTEGRATION TEST"
        );

        System.out.println(
                "Development: Day 13 - Step 8"
        );

        System.out.println(
                "Java version: " + System.getProperty("java.version")
        );

        System.out.println(
                "Operating system: " + System.getProperty("os.name")
        );

        System.out.println(
                "Architecture: " + System.getProperty("os.arch")
        );

        System.out.println(
                "Netlist directory: " + NETLIST_DIRECTORY
        );

        List<TestDesign> designs = new ArrayList<>();

        printSection("PREPARING ALL FIVE HARDWARE DESIGNS");

        for (String module : MODULES) {

            System.out.println("Preparing: " + module);

            designs.add(prepareDesign(module));

            System.out.println("Pipeline executed: " + module);
        }

        TestDesign alu = designs.get(4);

        printSection("INTEGRATION AND REGRESSION TESTS");

        // =====================================
        // TEST 1: ALL NETLISTS IMPORTED
        // =====================================

        runTest("All five netlists imported", () -> {

            require(
                    designs.size() == 5,
                    "Incorrect design count"
            );

            for (int i = 0; i < MODULES.length; i++) {

                require(
                        designs.get(i).design().getModuleName()
                                .equals(MODULES[i]),
                        "Module name mismatch"
                );
            }
        });

        // =====================================
        // TEST 2: LOGICAL DESIGN VALIDITY
        // =====================================

        runTest("Logical design validation", () -> {

            for (TestDesign test : designs) {

                require(
                        test.design().isConnectivityBuilt(),
                        "Connectivity not built"
                );

                require(
                        test.design().validateDesign().isValid(),
                        "Invalid logical design"
                );

                require(
                        test.design().validateDesign()
                                .getWarningCount() == 0,
                        "Unexpected logical warnings"
                );
            }
        });

        // =====================================
        // TEST 3: SYNTHESIZED GATE COUNTS
        // =====================================

        runTest("Synthesized gate counts", () -> {

            for (int i = 0; i < designs.size(); i++) {

                require(
                        designs.get(i).design().getCellCount()
                                == EXPECTED_GATES[i],
                        "Gate count mismatch: " + MODULES[i]
                );
            }
        });

        // =====================================
        // TEST 4: PHYSICAL GATE MAPPING
        // =====================================

        runTest("Physical gate library mapping", () -> {

            for (TestDesign test : designs) {

                require(
                        test.physical().isFullyMapped(),
                        "Incomplete physical mapping"
                );

                require(
                        test.physical().getEstimatedCellCount() == 0,
                        "Unexpected estimated cells"
                );

                requireClose(
                        test.physical().getMappingCoverage(),
                        100.0,
                        0.000001,
                        "Mapping coverage mismatch"
                );
            }
        });

        // =====================================
        // TEST 5: CELL AREA INTEGRITY
        // =====================================

        runTest("Physical cell area integrity", () -> {

            for (int i = 0; i < designs.size(); i++) {

                require(
                        designs.get(i).physical().getTotalCellArea()
                                == EXPECTED_AREAS[i],
                        "Physical area mismatch: " + MODULES[i]
                );
            }
        });

        // =====================================
        // TEST 6: SIGNAL CONNECTIVITY
        // =====================================

        runTest("Electrical signal counts", () -> {

            for (int i = 0; i < designs.size(); i++) {

                require(
                        designs.get(i).design().getConnectedSignalCount()
                                == EXPECTED_SIGNALS[i],
                        "Signal count mismatch"
                );
            }
        });

        // =====================================
        // TEST 7: ENDPOINT CONNECTIVITY
        // =====================================

        runTest("Electrical endpoint counts", () -> {

            for (int i = 0; i < designs.size(); i++) {

                require(
                        designs.get(i).design().getTotalEndpointCount()
                                == EXPECTED_ENDPOINTS[i],
                        "Endpoint count mismatch"
                );
            }
        });

        // =====================================
        // TEST 8: DYNAMIC FLOORPLANNING
        // =====================================

        runTest("Dynamic floorplan optimization", () -> {

            for (TestDesign test : designs) {

                require(
                        test.optimization().hasSolution(),
                        "No optimization solution"
                );

                require(
                        test.optimization().isSearchComplete(),
                        "Optimization search incomplete"
                );

                require(
                        test.optimization().isOptimalWithinSearchSpace(),
                        "Bounded search optimality not established"
                );
            }
        });

        // =====================================
        // TEST 9: OPTIMIZED DIMENSIONS
        // =====================================

        runTest("Optimized die dimension regression", () -> {

            for (int i = 0; i < designs.size(); i++) {

                FloorplanConfig config =
                        designs.get(i).config();

                require(
                        config.getDieWidth() == EXPECTED_WIDTHS[i]
                                && config.getDieHeight()
                                        == EXPECTED_HEIGHTS[i],
                        "Optimized dimensions changed: " + MODULES[i]
                );
            }
        });

        // =====================================
        // TEST 10: FLOORPLAN FEASIBILITY
        // =====================================

        runTest("Floorplan feasibility", () -> {

            for (TestDesign test : designs) {

                require(
                        test.feasibility().isFeasible(),
                        "Infeasible floorplan"
                );

                require(
                        test.feasibility().getErrorCount() == 0,
                        "Floorplan feasibility errors"
                );

                require(
                        test.feasibility().getWarningCount() == 0,
                        "Floorplan feasibility warnings"
                );
            }
        });

        // =====================================
        // TEST 11: TARGET UTILIZATION
        // =====================================

        runTest("Target core utilization", () -> {

            for (TestDesign test : designs) {

                require(
                        test.feasibility().meetsTargetUtilization(),
                        "Target utilization exceeded"
                );

                require(
                        test.feasibility().getCoreUtilization()
                                <= test.config().getTargetUtilization()
                                        + 0.000001,
                        "Utilization calculation mismatch"
                );
            }
        });

        // =====================================
        // TEST 12: ROW CAPACITY
        // =====================================

        runTest("Placement row capacity", () -> {

            for (TestDesign test : designs) {

                require(
                        test.feasibility().hasSufficientRowCapacity(),
                        "Insufficient row capacity"
                );

                require(
                        test.feasibility().areAllCellsRowCompatible(),
                        "Incompatible gate dimensions"
                );

                require(
                        test.feasibility().getAdjustedRowDemand()
                                <= test.feasibility()
                                        .getTotalAdjustedRowCapacity(),
                        "Row demand exceeds capacity"
                );
            }
        });

        // =====================================
        // TEST 13: FIRST-FIT PLACEMENT
        // =====================================

        runTest("First-Fit Decreasing placement", () -> {

            for (TestDesign test : designs) {

                require(
                        test.firstFit().isSuccessful(),
                        "First-fit placement failed"
                );

                require(
                        test.firstFit().getUnplacedGateCount() == 0,
                        "Unplaced first-fit gates"
                );

                require(
                        test.firstFit().getPlacedGateCount()
                                == test.design().getCellCount(),
                        "First-fit gate count mismatch"
                );
            }
        });

        // =====================================
        // TEST 14: BEST-FIT PLACEMENT
        // =====================================

        runTest("Best-Fit Decreasing placement", () -> {

            for (TestDesign test : designs) {

                require(
                        test.bestFit().isSuccessful(),
                        "Best-fit placement failed"
                );

                require(
                        test.bestFit().getUnplacedGateCount() == 0,
                        "Unplaced best-fit gates"
                );

                require(
                        test.bestFit().getPlacedGateCount()
                                == test.design().getCellCount(),
                        "Best-fit gate count mismatch"
                );
            }
        });

        // =====================================
        // TEST 15: FIRST-FIT GEOMETRY
        // =====================================

        runTest("Independent first-fit geometry audit", () -> {

            for (TestDesign test : designs) {

                verifyGateGeometry(
                        test.config(),
                        test.firstFit().getPlacedGates()
                );
            }
        });

        // =====================================
        // TEST 16: BEST-FIT GEOMETRY
        // =====================================

        runTest("Independent best-fit geometry audit", () -> {

            for (TestDesign test : designs) {

                verifyGateGeometry(
                        test.config(),
                        test.bestFit().getPlacedGates()
                );
            }
        });

        // =====================================
        // TEST 17: EXTERNAL TERMINAL PLACEMENT
        // =====================================

        runTest("External terminal placement", () -> {

            for (TestDesign test : designs) {

                require(
                        test.terminals().isSuccessful(),
                        "Terminal placement failed"
                );

                require(
                        test.terminals().getPlacedTerminalCount()
                                == test.design().getTotalPortBits(),
                        "Terminal count mismatch"
                );
            }
        });

        // =====================================
        // TEST 18: TERMINAL GEOMETRY
        // =====================================

        runTest("Independent terminal geometry audit", () -> {

            for (TestDesign test : designs) {

                verifyTerminalGeometry(test);
            }
        });

        // =====================================
        // TEST 19: FIRST-FIT VALIDATION
        // =====================================

        runTest("First-fit physical validation", () -> {

            for (TestDesign test : designs) {

                require(
                        test.firstValidation().isValid(),
                        "First-fit validation failed"
                );

                require(
                        test.firstValidation().getWarningCount() == 0,
                        "First-fit validation warnings"
                );

                require(
                        test.firstValidation().isReadyForRouting(),
                        "First-fit floorplan not routing-ready"
                );
            }
        });

        // =====================================
        // TEST 20: BEST-FIT VALIDATION
        // =====================================

        runTest("Best-fit physical validation", () -> {

            for (TestDesign test : designs) {

                require(
                        test.bestValidation().isValid(),
                        "Best-fit validation failed"
                );

                require(
                        test.bestValidation().getWarningCount() == 0,
                        "Best-fit validation warnings"
                );

                require(
                        test.bestValidation().isReadyForRouting(),
                        "Best-fit floorplan not routing-ready"
                );
            }
        });

        // =====================================
        // TEST 21: AREA PRESERVATION
        // =====================================

        runTest("Cell area preserved by both algorithms", () -> {

            for (TestDesign test : designs) {

                long expected =
                        test.physical().getTotalCellArea();

                require(
                        test.firstFit().getPlacedCellArea() == expected,
                        "First-fit cell area changed"
                );

                require(
                        test.bestFit().getPlacedCellArea() == expected,
                        "Best-fit cell area changed"
                );
            }
        });

        // =====================================
        // TEST 22: ALU OPTIMIZATION REGRESSION
        // =====================================

        runTest("ALU optimization regression", () -> {

            require(
                    alu.config().getDieWidth() == 64,
                    "ALU width mismatch"
            );

            require(
                    alu.config().getDieHeight() == 45,
                    "ALU height mismatch"
            );

            require(
                    alu.config().getDieArea() == 2880,
                    "ALU die area mismatch"
            );

            requireClose(
                    alu.optimization().getAreaReductionPercentage(),
                    4.0,
                    0.000001,
                    "ALU area reduction mismatch"
            );

            requireClose(
                    alu.feasibility().getCoreUtilization(),
                    44.96,
                    0.01,
                    "ALU core utilization mismatch"
            );
        });

        // =====================================
        // TEST 23: ALU TERMINAL REGRESSION
        // =====================================

        runTest("ALU external terminal regression", () -> {

            require(
                    alu.design().getInputBitCount() == 11,
                    "ALU input count mismatch"
            );

            require(
                    alu.design().getOutputBitCount() == 7,
                    "ALU output count mismatch"
            );

            require(
                    alu.terminals().getPlacedTerminalCount() == 18,
                    "ALU terminal count mismatch"
            );
        });

        // =====================================
        // TEST 24: VALIDATION STATISTICS
        // =====================================

        runTest("ALU validation pair statistics", () -> {

            require(
                    alu.firstValidation().getGatePairsChecked()
                            == 7021,
                    "Gate pair count mismatch"
            );

            require(
                    alu.firstValidation().getGateTerminalPairsChecked()
                            == 2142,
                    "Gate-terminal pair count mismatch"
            );
        });

        // =====================================
        // TEST 25: INVALID PLACEMENT DETECTION
        // =====================================

        runTest("Deliberate overlap detection", () -> {

            List<PlacedGate> modified =
                    new ArrayList<>(
                            alu.firstFit().getPlacedGates()
                    );

            PlacedGate first = modified.get(0);

            PlacedGate second = modified.get(1);

            modified.set(
                    1,
                    new PlacedGate(
                            second.instanceName(),
                            second.gateType(),
                            second.width(),
                            second.height(),
                            first.x(),
                            first.y(),
                            first.rowIndex()
                    )
            );

            ValidationReport report =
                    FloorplanValidator.validate(
                            alu.design(),
                            alu.config(),
                            modified,
                            alu.terminals().getTerminals()
                    );

            require(
                    !report.isValid(),
                    "Invalid overlapping layout accepted"
            );

            require(
                    report.hasErrorsInCategory(
                            FloorplanValidator.Category.GATE_OVERLAP
                    ),
                    "Overlap not detected"
            );

            require(
                    !report.isReadyForRouting(),
                    "Invalid layout marked routing-ready"
            );
        });

        // =====================================
        // TEST 26: MISSING TERMINAL DETECTION
        // =====================================

        runTest("Missing terminal detection", () -> {

            List<Terminal> modified =
                    new ArrayList<>(
                            alu.terminals().getTerminals()
                    );

            modified.remove(0);

            ValidationReport report =
                    FloorplanValidator.validate(
                            alu.design(),
                            alu.config(),
                            alu.firstFit().getPlacedGates(),
                            modified
                    );

            require(
                    !report.isValid(),
                    "Missing terminal accepted"
            );

            require(
                    report.hasErrorsInCategory(
                            FloorplanValidator.Category.TERMINAL_PLACEMENT
                    ),
                    "Terminal error not detected"
            );
        });

        // =====================================
        // TEST 27: DETERMINISTIC PLACEMENT
        // =====================================

        runTest("Deterministic placement results", () -> {

            GatePlacementResult repeated =
                    RealGatePlacer.place(
                            alu.design(),
                            alu.config(),
                            PlacementStrategy.FIRST_FIT_DECREASING
                    );

            require(
                    repeated.getPlacedGates().equals(
                            alu.firstFit().getPlacedGates()
                    ),
                    "Repeated placement produced different results"
            );

            TerminalPlacementResult repeatedTerminals =
                    ExternalPortPlacer.place(
                            alu.design(),
                            alu.config()
                    );

            require(
                    repeatedTerminals.getTerminals().equals(
                            alu.terminals().getTerminals()
                    ),
                    "Repeated terminal placement changed"
            );
        });

        // =====================================
        // TEST 28: IMMUTABLE RESULTS
        // =====================================

        runTest("Immutable placement and validation results", () -> {

            boolean gatesImmutable = false;

            boolean terminalsImmutable = false;

            boolean issuesImmutable = false;

            try {

                alu.firstFit().getPlacedGates().clear();

            } catch (UnsupportedOperationException exception) {

                gatesImmutable = true;
            }

            try {

                alu.terminals().getTerminals().clear();

            } catch (UnsupportedOperationException exception) {

                terminalsImmutable = true;
            }

            try {

                alu.firstValidation().getIssues().clear();

            } catch (UnsupportedOperationException exception) {

                issuesImmutable = true;
            }

            require(
                    gatesImmutable,
                    "Gate placement result is mutable"
            );

            require(
                    terminalsImmutable,
                    "Terminal placement result is mutable"
            );

            require(
                    issuesImmutable,
                    "Validation report is mutable"
            );
        });

        // =====================================
        // TEST 29: VISUALIZER PIPELINE
        // =====================================

        runTest("Visualizer integration - all five designs", () -> {

            for (int i = 0; i < MODULES.length; i++) {

                FloorplanSnapshot snapshot =
                        FloorplanVisualizer.buildFloorplan(
                                MODULES[i],
                                PlacementStrategy.FIRST_FIT_DECREASING
                        );

                require(
                        snapshot.moduleName().equals(MODULES[i]),
                        "Visualizer module mismatch"
                );

                require(
                        snapshot.gateResult().getPlacedGateCount()
                                == EXPECTED_GATES[i],
                        "Visualizer gate count mismatch"
                );

                require(
                        snapshot.signalCount() == EXPECTED_SIGNALS[i],
                        "Visualizer signal count mismatch"
                );

                require(
                        snapshot.endpointCount() == EXPECTED_ENDPOINTS[i],
                        "Visualizer endpoint count mismatch"
                );

                require(
                        snapshot.validation().isValid(),
                        "Visualizer floorplan invalid"
                );
            }
        });

        // =====================================
        // TEST 30: VISUALIZER BEST-FIT PIPELINE
        // =====================================

        runTest("Visualizer best-fit integration", () -> {

            FloorplanSnapshot snapshot =
                    FloorplanVisualizer.buildFloorplan(
                            "alu_4bit",
                            PlacementStrategy.BEST_FIT_DECREASING
                    );

            require(
                    snapshot.gateResult().getPlacedGateCount() == 119,
                    "Visualizer best-fit gate count mismatch"
            );

            require(
                    snapshot.gateResult().getStrategy()
                            == PlacementStrategy.BEST_FIT_DECREASING,
                    "Visualizer strategy mismatch"
            );

            require(
                    snapshot.validation().isValid(),
                    "Visualizer best-fit validation failed"
            );
        });

        // =====================================
        // TEST 31: COMBINED DESIGN STATISTICS
        // =====================================

        runTest("Combined hardware statistics", () -> {

            int gates = 0;

            int signals = 0;

            int endpoints = 0;

            long cellArea = 0;

            long dieArea = 0;

            for (TestDesign test : designs) {

                gates += test.design().getCellCount();

                signals += test.design().getConnectedSignalCount();

                endpoints += test.design().getTotalEndpointCount();

                cellArea += test.physical().getTotalCellArea();

                dieArea += test.config().getDieArea();
            }

            require(gates == 147, "Combined gate count mismatch");

            require(signals == 174, "Combined signal count mismatch");

            require(endpoints == 485, "Combined endpoint count mismatch");

            require(cellArea == 1290, "Combined cell area mismatch");

            require(dieArea == 4160, "Combined die area mismatch");
        });

        // =====================================
        // TEST 32: ORIGINAL DESIGN PRESERVATION
        // =====================================

        runTest("Original logical design preservation", () -> {

            for (int i = 0; i < designs.size(); i++) {

                TestDesign test = designs.get(i);

                require(
                        test.design().getCellCount()
                                == EXPECTED_GATES[i],
                        "Original gate count changed"
                );

                require(
                        test.design().getConnectedSignalCount()
                                == EXPECTED_SIGNALS[i],
                        "Original connectivity changed"
                );

                require(
                        test.design().getTotalEndpointCount()
                                == EXPECTED_ENDPOINTS[i],
                        "Original endpoints changed"
                );

                require(
                        test.design().validateDesign().isValid(),
                        "Original design became invalid"
                );

                require(
                        FloorplanValidator.validate(
                                test.design(),
                                test.firstFit(),
                                test.terminals()
                        ).isValid(),
                        "Original floorplan became invalid"
                );
            }
        });

        // =====================================
        // TEST 33: ROUTING STATUS INTEGRITY
        // =====================================

        runTest("Routing and signoff status integrity", () -> {

            for (TestDesign test : designs) {

                require(
                        test.firstValidation().isReadyForRouting(),
                        "Floorplan not ready for routing"
                );

                require(
                        !test.firstValidation().isRoutingVerified(),
                        "Routing incorrectly marked verified"
                );

                require(
                        !test.firstValidation().isManufacturingVerified(),
                        "Manufacturing incorrectly marked verified"
                );

                require(
                        !test.feasibility().isRoutingPerformed(),
                        "Feasibility result claims actual routing"
                );
            }
        });

        // =====================================
        // FINAL BENCHMARK AND SUMMARY
        // =====================================

        printSection("HARDWARE FLOORPLAN BENCHMARK");

        System.out.printf(
                "%-22s %8s %7s %8s %10s%n",
                "Module",
                "Die",
                "Gates",
                "Area",
                "Core Util"
        );

        System.out.println(
                "-------------------------------------------------------------"
        );

        int totalGates = 0;

        int totalTerminals = 0;

        int totalSignals = 0;

        int totalEndpoints = 0;

        int totalErrors = 0;

        int totalWarnings = 0;

        long totalCellArea = 0;

        long totalDieArea = 0;

        long totalGatePairs = 0;

        long totalGateTerminalPairs = 0;

        double firstFitTime = 0;

        double bestFitTime = 0;

        for (TestDesign test : designs) {

            FloorplanConfig config = test.config();

            String dimensions =
                    config.getDieWidth()
                            + "x"
                            + config.getDieHeight();

            System.out.printf(
                    Locale.US,
                    "%-22s %8s %7d %8d %9.2f%%%n",
                    test.design().getModuleName(),
                    dimensions,
                    test.design().getCellCount(),
                    test.physical().getTotalCellArea(),
                    test.feasibility().getCoreUtilization()
            );

            totalGates += test.design().getCellCount();

            totalTerminals +=
                    test.terminals().getPlacedTerminalCount();

            totalSignals +=
                    test.design().getConnectedSignalCount();

            totalEndpoints +=
                    test.design().getTotalEndpointCount();

            totalCellArea +=
                    test.physical().getTotalCellArea();

            totalDieArea += config.getDieArea();

            totalErrors +=
                    test.firstValidation().getErrorCount()
                            + test.bestValidation().getErrorCount();

            totalWarnings +=
                    test.firstValidation().getWarningCount()
                            + test.bestValidation().getWarningCount();

            totalGatePairs +=
                    test.firstValidation().getGatePairsChecked()
                            + test.bestValidation().getGatePairsChecked();

            totalGateTerminalPairs +=
                    test.firstValidation().getGateTerminalPairsChecked()
                            + test.bestValidation().getGateTerminalPairsChecked();

            firstFitTime +=
                    test.firstFit().getElapsedMilliseconds();

            bestFitTime +=
                    test.bestFit().getElapsedMilliseconds();
        }

        // =====================================
        // ALGORITHM COMPARISON
        // =====================================

        printSection("PLACEMENT ALGORITHM COMPARISON");

        System.out.printf(
                "%-22s %12s %12s%n",
                "Module",
                "First-Fit",
                "Best-Fit"
        );

        for (TestDesign test : designs) {

            System.out.printf(
                    "%-22s %12d %12d%n",
                    test.design().getModuleName(),
                    test.firstFit().getUsedRows(),
                    test.bestFit().getUsedRows()
            );
        }

        System.out.println();

        System.out.println(
                "Comparison metric: Number of used placement rows"
        );

        System.out.printf(
                Locale.US,
                "Combined first-fit placement time: %.3f ms%n",
                firstFitTime
        );

        System.out.printf(
                Locale.US,
                "Combined best-fit placement time: %.3f ms%n",
                bestFitTime
        );

        // =====================================
        // COMBINED PHYSICAL DESIGN STATISTICS
        // =====================================

        printSection("COMBINED V12 STATISTICS");

        System.out.println(
                "Hardware designs: " + designs.size()
        );

        System.out.println(
                "Placement algorithms: 2"
        );

        System.out.println(
                "Primary floorplan runs: " + designs.size() * 2
        );

        System.out.println(
                "Unique design gate total: " + totalGates
        );

        System.out.println(
                "External terminals: " + totalTerminals
        );

        System.out.println(
                "Connected signals: " + totalSignals
        );

        System.out.println(
                "Electrical endpoints: " + totalEndpoints
        );

        System.out.println(
                "Total cell area: " + totalCellArea
        );

        System.out.println(
                "Combined optimized die area: " + totalDieArea
        );

        long referenceArea =
                FloorplanConfig.createDefault().getDieArea()
                        * designs.size();

        double areaReduction =
                (referenceArea - totalDieArea)
                        * 100.0 / referenceArea;

        System.out.println(
                "Combined reference die area: " + referenceArea
        );

        System.out.printf(
                Locale.US,
                "Combined area reduction: %.2f%%%n",
                areaReduction
        );

        System.out.println(
                "Gate pairs checked across both algorithms: "
                        + totalGatePairs
        );

        System.out.println(
                "Gate-terminal pairs across both algorithms: "
                        + totalGateTerminalPairs
        );

        System.out.println(
                "Combined validation errors: " + totalErrors
        );

        System.out.println(
                "Combined validation warnings: " + totalWarnings
        );

        // =====================================
        // FINAL TEST RESULT
        // =====================================

        printSection("FINAL INTEGRATION TEST REPORT");

        int totalTests = passedTests + failedTests;

        double passRate =
                totalTests == 0
                        ? 0.0
                        : passedTests * 100.0 / totalTests;

        double elapsedMilliseconds =
                (System.nanoTime() - start) / 1_000_000.0;

        System.out.println(
                "Total tests: " + totalTests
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
                passRate
        );

        System.out.printf(
                Locale.US,
                "Total integration time: %.3f ms%n",
                elapsedMilliseconds
        );

        if (failedTests == 0
                && totalErrors == 0
                && totalWarnings == 0) {

            printSection(
                    "ALL 33 FLOORPLAN INTEGRATION TESTS PASSED!"
            );

            System.out.println(
                    "ALL 5 REAL HARDWARE DESIGNS VERIFIED!"
            );

            System.out.println(
                    "BOTH PLACEMENT ALGORITHMS VERIFIED!"
            );

            System.out.println(
                    "ALL 10 PRIMARY FLOORPLAN RUNS VALIDATED!"
            );

            System.out.println(
                    "YOSYS NETLIST IMPORT: VERIFIED"
            );

            System.out.println(
                    "PHYSICAL GATE MAPPING: VERIFIED"
            );

            System.out.println(
                    "DYNAMIC FLOORPLANNING: VERIFIED"
            );

            System.out.println(
                    "EXTERNAL TERMINAL PLACEMENT: VERIFIED"
            );

            System.out.println(
                    "STANDARD-CELL PLACEMENT: VERIFIED"
            );

            System.out.println(
                    "PHYSICAL VALIDATION: VERIFIED"
            );

            System.out.println(
                    "VISUALIZER DATA PIPELINE: VERIFIED"
            );

            System.out.println(
                    "LOGICAL DESIGN INTEGRITY: VERIFIED"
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

            printSection(
                    "SILICONROUTE V12 - DAY 13 COMPLETE!"
            );

            System.out.println(
                    "NEXT: REAL NETLIST ROUTING ENGINE"
            );

            System.out.println(
                    "=================================================="
            );

        } else {

            printSection("INTEGRATION TEST FAILED");

            System.out.println(
                    "Review failed tests before continuing."
            );

            throw new AssertionError(
                    "SiliconRoute V12 integration verification failed"
            );
        }
    }
}