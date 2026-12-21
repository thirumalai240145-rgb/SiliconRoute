package com.siliconroute.floorplan;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;

import com.siliconroute.eda.GateLibrary;
import com.siliconroute.eda.GateLibrary.PhysicalCell;
import com.siliconroute.eda.GateLibrary.PhysicalDesign;
import com.siliconroute.eda.YosysDesign;
import com.siliconroute.eda.YosysNetlistImporter;
import com.siliconroute.model.ChipComponent;

public final class RealGatePlacer {

    private static final Path NETLIST_DIRECTORY =
            Path.of(
                    System.getProperty("user.home"),
                    "Documents",
                    "SiliconRoute_EDA"
            );

    private RealGatePlacer() {
    }

    // =========================================
    // PLACEMENT STRATEGIES
    // =========================================

    public enum PlacementStrategy {

        FIRST_FIT_DECREASING,

        BEST_FIT_DECREASING
    }

    public enum PlacementStatus {

        SUCCESS,

        INSUFFICIENT_CAPACITY,

        INVALID_DESIGN,

        VALIDATION_FAILED
    }

    // =========================================
    // PHYSICAL PLACED GATE
    // =========================================

    public record PlacedGate(

            String instanceName,

            String gateType,

            int width,

            int height,

            int x,

            int y,

            int rowIndex

    ) {

        public PlacedGate {

            Objects.requireNonNull(instanceName);
            Objects.requireNonNull(gateType);

            if (width <= 0 || height <= 0
                    || x < 0 || y < 0
                    || rowIndex < 0) {

                throw new IllegalArgumentException(
                        "Invalid physical gate"
                );
            }
        }

        public int getArea() {

            return Math.multiplyExact(width, height);
        }

        public int getRight() {

            return Math.addExact(x, width);
        }

        public int getBottom() {

            return Math.addExact(y, height);
        }

        public double getCenterX() {

            return x + width / 2.0;
        }

        public double getCenterY() {

            return y + height / 2.0;
        }

        public ChipComponent toChipComponent() {

            return new ChipComponent(

                    instanceName,

                    width,

                    height,

                    x,

                    y
            );
        }

        public void displayDetails() {

            System.out.printf(

                    Locale.US,

                    "%-45s | %-12s | Row=%2d | "
                            + "Position=(%3d,%3d) | "
                            + "Size=%dx%d%n",

                    instanceName,

                    gateType,

                    rowIndex,

                    x,

                    y,

                    width,

                    height
            );
        }
    }

    // =========================================
    // INTERNAL MUTABLE ROW STATE
    // =========================================

    private static final class RowState {

        private final int index;

        private final int x;

        private final int y;

        private final int width;

        private final int height;

        private int usedWidth;

        private final List<PlacedGate> gates =
                new ArrayList<>();

        private RowState(
                FloorplanConfig.PlacementRow row
        ) {

            index = row.index();

            x = row.x();

            y = row.y();

            width = row.width();

            height = row.height();

            usedWidth = 0;
        }

        private long requiredWidth(

                PhysicalCell cell,

                int spacing

        ) {

            return (long) cell.getWidth()

                    + (gates.isEmpty() ? 0 : spacing);
        }

        private boolean canFit(

                PhysicalCell cell,

                int spacing

        ) {

            return cell.getHeight() <= height

                    && requiredWidth(cell, spacing)

                    <= width - usedWidth;
        }

        private long remainingAfterPlacement(

                PhysicalCell cell,

                int spacing

        ) {

            return width - usedWidth

                    - requiredWidth(cell, spacing);
        }

        private PlacedGate place(

                PhysicalCell cell,

                int spacing

        ) {

            if (!canFit(cell, spacing)) {

                throw new IllegalStateException(
                        "Cell cannot fit in row"
                );
            }

            int gap = gates.isEmpty() ? 0 : spacing;

            int gateX = x + usedWidth + gap;

            PlacedGate gate = new PlacedGate(

                    cell.instanceName(),

                    cell.getGateType(),

                    cell.getWidth(),

                    cell.getHeight(),

                    gateX,

                    y,

                    index
            );

            usedWidth += gap + cell.getWidth();

            gates.add(gate);

            return gate;
        }
    }

    // =========================================
    // IMMUTABLE ROW STATISTICS
    // =========================================

    public record RowStatistics(

            int rowIndex,

            int x,

            int y,

            int width,

            int height,

            int gateCount,

            int occupiedWidth,

            int usedWidth,

            long occupiedArea

    ) {

        public int getRemainingWidth() {

            return width - usedWidth;
        }

        public double getWidthUtilization() {

            return usedWidth * 100.0 / width;
        }

        public double getAreaUtilization() {

            return occupiedArea * 100.0

                    / ((long) width * height);
        }

        public void displayDetails() {

            System.out.printf(

                    Locale.US,

                    "Row=%2d | Y=%3d | Gates=%3d | "
                            + "Used=%3d/%3d | Free=%3d | "
                            + "Utilization=%.2f%%%n",

                    rowIndex,

                    y,

                    gateCount,

                    usedWidth,

                    width,

                    getRemainingWidth(),

                    getWidthUtilization()
            );
        }
    }

    // =========================================
    // IMMUTABLE GATE PLACEMENT RESULT
    // =========================================

    public static final class GatePlacementResult {

        private final String moduleName;

        private final FloorplanConfig config;

        private final PlacementStrategy strategy;

        private final PlacementStatus status;

        private final int expectedGateCount;

        private final List<PlacedGate> placedGates;

        private final List<PhysicalCell> unplacedCells;

        private final List<RowStatistics> rowStatistics;

        private final List<String> errors;

        private final List<String> warnings;

        private final long elapsedNanoseconds;

        private GatePlacementResult(

                String moduleName,

                FloorplanConfig config,

                PlacementStrategy strategy,

                PlacementStatus status,

                int expectedGateCount,

                List<PlacedGate> placedGates,

                List<PhysicalCell> unplacedCells,

                List<RowStatistics> rowStatistics,

                List<String> errors,

                List<String> warnings,

                long elapsedNanoseconds

        ) {

            this.moduleName = moduleName;

            this.config = config;

            this.strategy = strategy;

            this.status = status;

            this.expectedGateCount = expectedGateCount;

            this.placedGates = List.copyOf(placedGates);

            this.unplacedCells = List.copyOf(unplacedCells);

            this.rowStatistics = List.copyOf(rowStatistics);

            this.errors = List.copyOf(errors);

            this.warnings = List.copyOf(warnings);

            this.elapsedNanoseconds = elapsedNanoseconds;
        }

        public String getModuleName() {

            return moduleName;
        }

        public FloorplanConfig getConfig() {

            return config;
        }

        public PlacementStrategy getStrategy() {

            return strategy;
        }

        public PlacementStatus getStatus() {

            return status;
        }

        public int getExpectedGateCount() {

            return expectedGateCount;
        }

        public List<PlacedGate> getPlacedGates() {

            return placedGates;
        }

        public List<PhysicalCell> getUnplacedCells() {

            return unplacedCells;
        }

        public List<RowStatistics> getRowStatistics() {

            return rowStatistics;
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

        public int getPlacedGateCount() {

            return placedGates.size();
        }

        public int getUnplacedGateCount() {

            return expectedGateCount - placedGates.size();
        }

        public boolean isSuccessful() {

            return status == PlacementStatus.SUCCESS

                    && errors.isEmpty()

                    && getUnplacedGateCount() == 0;
        }

        public double getPlacementCoverage() {

            if (expectedGateCount == 0) {

                return isSuccessful() ? 100.0 : 0.0;
            }

            return getPlacedGateCount()

                    * 100.0 / expectedGateCount;
        }

        public long getPlacedCellArea() {

            return placedGates.stream()

                    .mapToLong(PlacedGate::getArea)

                    .sum();
        }

        public long getUnplacedCellArea() {

            return unplacedCells.stream()

                    .mapToLong(PhysicalCell::getArea)

                    .sum();
        }

        public double getCoreUtilization() {

            return config.calculateCoreUtilization(

                    getPlacedCellArea()
            );
        }

        public double getDieUtilization() {

            return config.calculateDieUtilization(

                    getPlacedCellArea()
            );
        }

        public int getAvailableRows() {

            return config.getRowCount();
        }

        public int getUsedRows() {

            return (int) rowStatistics.stream()

                    .filter(row -> row.gateCount() > 0)

                    .count();
        }

        public int getEmptyRows() {

            return getAvailableRows() - getUsedRows();
        }

        public long getTotalUsedRowWidth() {

            return rowStatistics.stream()

                    .mapToLong(RowStatistics::usedWidth)

                    .sum();
        }

        public long getTotalAvailableRowWidth() {

            return (long) config.getCoreWidth()

                    * config.getRowCount();
        }

        public double getRowWidthUtilization() {

            long available = getTotalAvailableRowWidth();

            if (available == 0) {

                return 0.0;
            }

            return getTotalUsedRowWidth()

                    * 100.0 / available;
        }

        public double getElapsedMilliseconds() {

            return elapsedNanoseconds / 1_000_000.0;
        }

        public ArrayList<ChipComponent> createComponents() {

            ArrayList<ChipComponent> components =
                    new ArrayList<>();

            for (PlacedGate gate : placedGates) {

                components.add(gate.toChipComponent());
            }

            return components;
        }

        public void displayAllGates() {

            printSection("PHYSICAL GATE COORDINATES");

            for (PlacedGate gate : placedGates) {

                gate.displayDetails();
            }
        }

        public void displayRows() {

            printSection("PLACEMENT ROW STATISTICS");

            for (RowStatistics row : rowStatistics) {

                row.displayDetails();
            }
        }

        public void displaySummary() {

            printSection("REAL GATE PLACEMENT RESULT");

            System.out.println(
                    "Module: " + moduleName
            );

            System.out.println(
                    "Status: " + status
            );

            System.out.println(
                    "Strategy: " + strategy
            );

            System.out.println(

                    "Die dimensions: "

                            + config.getDieWidth()

                            + " x "

                            + config.getDieHeight()
            );

            System.out.println(
                    "Expected gates: " + expectedGateCount
            );

            System.out.println(
                    "Placed gates: " + getPlacedGateCount()
            );

            System.out.println(
                    "Unplaced gates: " + getUnplacedGateCount()
            );

            System.out.println(
                    "Placed cell area: " + getPlacedCellArea()
            );

            System.out.println(
                    "Available rows: " + getAvailableRows()
            );

            System.out.println(
                    "Used rows: " + getUsedRows()
            );

            System.out.println(
                    "Empty rows: " + getEmptyRows()
            );

            System.out.printf(

                    Locale.US,

                    "Placement coverage: %.2f%%%n",

                    getPlacementCoverage()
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

            System.out.printf(

                    Locale.US,

                    "Row width utilization: %.2f%%%n",

                    getRowWidthUtilization()
            );

            System.out.println(
                    "Errors: " + getErrorCount()
            );

            System.out.println(
                    "Warnings: " + getWarningCount()
            );

            for (String error : errors) {

                System.out.println("ERROR: " + error);
            }

            for (String warning : warnings) {

                System.out.println("WARNING: " + warning);
            }

            System.out.printf(

                    Locale.US,

                    "Execution time: %.3f ms%n",

                    getElapsedMilliseconds()
            );

            System.out.println(

                    "Internal gate placement: "

                            + (isSuccessful()

                            ? "COMPLETED"

                            : "INCOMPLETE")
            );

            System.out.println(
                    "Routing: NOT PERFORMED"
            );

            System.out.println(
                    "Units: Abstract layout units"
            );
        }
    }

    // =========================================
    // DEFAULT PLACEMENT
    // =========================================

    public static GatePlacementResult place(

            YosysDesign design,

            FloorplanConfig config

    ) {

        return place(

                design,

                config,

                PlacementStrategy.FIRST_FIT_DECREASING
        );
    }

    // =========================================
    // DYNAMIC FLOORPLANNER INTEGRATION
    // =========================================

    public static GatePlacementResult place(

            YosysDesign design,

            DynamicFloorplanner.OptimizationResult optimization

    ) {

        Objects.requireNonNull(design);

        Objects.requireNonNull(optimization);

        if (!design.getModuleName().equals(

                optimization.getModuleName())) {

            throw new IllegalArgumentException(
                    "Module mismatch"
            );
        }

        FloorplanConfig config =

                optimization.getSelectedConfig()

                        .orElseThrow(

                                () -> new IllegalArgumentException(
                                        "No selected floorplan"
                                )
                        );

        return place(design, config);
    }

    // =========================================
    // MAIN PLACEMENT ENGINE
    // =========================================

    public static GatePlacementResult place(

            YosysDesign design,

            FloorplanConfig config,

            PlacementStrategy strategy

    ) {

        Objects.requireNonNull(design);

        Objects.requireNonNull(config);

        Objects.requireNonNull(strategy);

        long start = System.nanoTime();

        List<String> errors = new ArrayList<>();

        List<String> warnings = new ArrayList<>();

        List<PlacedGate> placed = new ArrayList<>();

        List<PhysicalCell> unplaced = new ArrayList<>();

        List<RowState> rows = new ArrayList<>();

        for (FloorplanConfig.PlacementRow row :

                config.getPlacementRows()) {

            rows.add(new RowState(row));
        }

        if (!design.isConnectivityBuilt()) {

            errors.add("Logical connectivity not built");

        } else {

            YosysDesign.ValidationReport report =

                    design.validateDesign();

            errors.addAll(report.errors());

            warnings.addAll(report.warnings());
        }

        PhysicalDesign physicalDesign = null;

        if (errors.isEmpty()) {

            try {

                physicalDesign =

                        GateLibrary.convertDesign(design);

            } catch (IllegalArgumentException exception) {

                errors.add(exception.getMessage());
            }
        }

        if (!errors.isEmpty()) {

            return createResult(

                    design,

                    config,

                    strategy,

                    PlacementStatus.INVALID_DESIGN,

                    placed,

                    unplaced,

                    rows,

                    errors,

                    warnings,

                    start
            );
        }

        // Sort wider gates first.

        List<PhysicalCell> cells = new ArrayList<>(

                physicalDesign.getPhysicalCells()
        );

        cells.sort(

                Comparator.comparingInt(
                        PhysicalCell::getWidth
                ).reversed()

                .thenComparing(

                        Comparator.comparingInt(
                                PhysicalCell::getHeight
                        ).reversed()
                )

                .thenComparing(PhysicalCell::instanceName)
        );

        // Place every physical cell.

        for (PhysicalCell cell : cells) {

            RowState selected = selectRow(

                    rows,

                    cell,

                    config.getCellSpacing(),

                    strategy
            );

            if (selected == null) {

                unplaced.add(cell);

                continue;
            }

            placed.add(

                    selected.place(

                            cell,

                            config.getCellSpacing()
                    )
            );
        }

        // Validate generated geometry.

        errors.addAll(

                validateGeometry(config, placed)
        );

        PlacementStatus status;

        if (!errors.isEmpty()) {

            status = PlacementStatus.VALIDATION_FAILED;

        } else if (!unplaced.isEmpty()) {

            status = PlacementStatus.INSUFFICIENT_CAPACITY;

            errors.add(

                    "Unable to place "

                            + unplaced.size()

                            + " physical cells"
            );

        } else {

            errors.addAll(

                    validatePlacement(

                            design,

                            config,

                            placed
                    )
            );

            status = errors.isEmpty()

                    ? PlacementStatus.SUCCESS

                    : PlacementStatus.VALIDATION_FAILED;
        }

        if (config.calculateCoreUtilization(

                physicalDesign.getTotalCellArea()

        ) > config.getTargetUtilization()) {

            warnings.add("Target core utilization exceeded");
        }

        return createResult(

                design,

                config,

                strategy,

                status,

                placed,

                unplaced,

                rows,

                errors,

                warnings,

                start
        );
    }

    // =========================================
    // ROW SELECTION ALGORITHM
    // =========================================

    private static RowState selectRow(

            List<RowState> rows,

            PhysicalCell cell,

            int spacing,

            PlacementStrategy strategy

    ) {

        RowState selected = null;

        long bestRemaining = Long.MAX_VALUE;

        for (RowState row : rows) {

            if (!row.canFit(cell, spacing)) {

                continue;
            }

            if (strategy

                    == PlacementStrategy.FIRST_FIT_DECREASING) {

                return row;
            }

            long remaining =

                    row.remainingAfterPlacement(cell, spacing);

            if (remaining < bestRemaining) {

                bestRemaining = remaining;

                selected = row;
            }
        }

        return selected;
    }

    // =========================================
    // RECTANGLE OVERLAP CHECK
    // =========================================

    public static boolean isOverlapping(

            PlacedGate first,

            PlacedGate second

    ) {

        return (long) first.x() < second.getRight()

                && (long) first.getRight() > second.x()

                && (long) first.y() < second.getBottom()

                && (long) first.getBottom() > second.y();
    }

    // =========================================
    // INDEPENDENT GEOMETRY VALIDATION
    // =========================================

    public static List<String> validateGeometry(

            FloorplanConfig config,

            List<PlacedGate> gates

    ) {

        List<String> errors = new ArrayList<>();

        Set<String> names = new HashSet<>();

        for (PlacedGate gate : gates) {

            if (!names.add(gate.instanceName())) {

                errors.add(

                        "Duplicate gate: "

                                + gate.instanceName()
                );
            }

            if (!config.isInsideCore(

                    gate.x(),

                    gate.y(),

                    gate.width(),

                    gate.height())) {

                errors.add(

                        "Gate outside core: "

                                + gate.instanceName()
                );
            }

            if (gate.rowIndex() >= config.getRowCount()) {

                errors.add(

                        "Invalid row: "

                                + gate.instanceName()
                );

            } else if (!config.isInsidePlacementRow(

                    gate.rowIndex(),

                    gate.x(),

                    gate.y(),

                    gate.width(),

                    gate.height())) {

                errors.add(

                        "Gate outside assigned row: "

                                + gate.instanceName()
                );
            }
        }

        for (int i = 0; i < gates.size(); i++) {

            PlacedGate first = gates.get(i);

            for (int j = i + 1; j < gates.size(); j++) {

                PlacedGate second = gates.get(j);

                if (isOverlapping(first, second)) {

                    errors.add(

                            "Gate overlap: "

                                    + first.instanceName()

                                    + " and "

                                    + second.instanceName()
                    );
                }

                if (first.rowIndex() == second.rowIndex()) {

                    long gap;

                    if (first.x() <= second.x()) {

                        gap = (long) second.x()

                                - first.getRight();

                    } else {

                        gap = (long) first.x()

                                - second.getRight();
                    }

                    if (gap < config.getCellSpacing()) {

                        errors.add(

                                "Horizontal spacing violation: "

                                        + first.instanceName()

                                        + " and "

                                        + second.instanceName()
                        );
                    }
                }
            }
        }

        return List.copyOf(errors);
    }

    // =========================================
    // LOGICAL AND PHYSICAL VALIDATION
    // =========================================

    public static List<String> validatePlacement(

            YosysDesign design,

            FloorplanConfig config,

            List<PlacedGate> gates

    ) {

        List<String> errors = new ArrayList<>(

                validateGeometry(config, gates)
        );

        PhysicalDesign physicalDesign =

                GateLibrary.convertDesign(design);

        java.util.Map<String, PhysicalCell> expected =

                new java.util.HashMap<>();

        for (PhysicalCell cell :

                physicalDesign.getPhysicalCells()) {

            expected.put(cell.instanceName(), cell);
        }

        Set<String> seen = new HashSet<>();

        for (PlacedGate gate : gates) {

            PhysicalCell original =

                    expected.get(gate.instanceName());

            seen.add(gate.instanceName());

            if (original == null) {

                errors.add(

                        "Unexpected physical gate: "

                                + gate.instanceName()
                );

                continue;
            }

            if (!gate.gateType().equals(

                    original.getGateType())

                    || gate.width() != original.getWidth()

                    || gate.height() != original.getHeight()) {

                errors.add(

                        "Gate specification mismatch: "

                                + gate.instanceName()
                );
            }
        }

        for (String name : expected.keySet()) {

            if (!seen.contains(name)) {

                errors.add("Missing gate: " + name);
            }
        }

        if (gates.size() != expected.size()) {

            errors.add("Physical gate count mismatch");
        }

        return List.copyOf(errors);
    }

    // =========================================
    // EXTERNAL TERMINAL INTEGRATION
    // =========================================

    public static List<String> validateTerminalIntegration(

            GatePlacementResult gates,

            ExternalPortPlacer.TerminalPlacementResult terminals

    ) {

        List<String> errors = new ArrayList<>();

        if (!gates.isSuccessful()) {

            errors.add("Internal gate placement incomplete");
        }

        if (!terminals.isSuccessful()) {

            errors.add("External terminal placement incomplete");
        }

        if (!gates.getModuleName().equals(

                terminals.getModuleName())) {

            errors.add("Module mismatch");
        }

        FloorplanConfig first = gates.getConfig();

        FloorplanConfig second = terminals.getConfig();

        if (first.getDieWidth() != second.getDieWidth()

                || first.getDieHeight() != second.getDieHeight()

                || first.getLeftMargin() != second.getLeftMargin()

                || first.getRightMargin() != second.getRightMargin()

                || first.getTopMargin() != second.getTopMargin()

                || first.getBottomMargin() != second.getBottomMargin()

                || first.getTerminalSpacing()

                        != second.getTerminalSpacing()

                || first.getCellSpacing()

                        != second.getCellSpacing()

                || first.getRowHeight() != second.getRowHeight()

                || first.getRowSpacing() != second.getRowSpacing()) {

            errors.add("Floorplan configuration mismatch");
        }

        for (ExternalPortPlacer.Terminal terminal :

                terminals.getTerminals()) {

            for (PlacedGate gate : gates.getPlacedGates()) {

                if (terminal.x() >= gate.x()

                        && terminal.x() < gate.getRight()

                        && terminal.y() >= gate.y()

                        && terminal.y() < gate.getBottom()) {

                    errors.add(

                            "Terminal intersects gate: "

                                    + terminal.getName()

                                    + " and "

                                    + gate.instanceName()
                    );
                }
            }
        }

        return List.copyOf(errors);
    }

    // =========================================
    // CREATE IMMUTABLE RESULT
    // =========================================

    private static GatePlacementResult createResult(

            YosysDesign design,

            FloorplanConfig config,

            PlacementStrategy strategy,

            PlacementStatus status,

            List<PlacedGate> placed,

            List<PhysicalCell> unplaced,

            List<RowState> rows,

            List<String> errors,

            List<String> warnings,

            long start

    ) {

        List<RowStatistics> statistics = new ArrayList<>();

        for (RowState row : rows) {

            int occupiedWidth = row.gates.stream()

                    .mapToInt(PlacedGate::width)

                    .sum();

            long occupiedArea = row.gates.stream()

                    .mapToLong(PlacedGate::getArea)

                    .sum();

            statistics.add(

                    new RowStatistics(

                            row.index,

                            row.x,

                            row.y,

                            row.width,

                            row.height,

                            row.gates.size(),

                            occupiedWidth,

                            row.usedWidth,

                            occupiedArea
                    )
            );
        }

        return new GatePlacementResult(

                design.getModuleName(),

                config,

                strategy,

                status,

                design.getCellCount(),

                placed,

                unplaced,

                statistics,

                errors,

                warnings,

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

    // =========================================
    // MAIN TEST PROGRAM
    // =========================================

    public static void main(String[] args)

            throws IOException {

        printSection(

                "SILICONROUTE V12 - REAL GATE PLACER"
        );

        System.out.println(
                "Development: Day 13 - Step 5"
        );

        System.out.println(
                "Netlist directory: " + NETLIST_DIRECTORY
        );

        FloorplanConfig reference =

                FloorplanConfig.createDefault();

        YosysDesign alu = loadDesign("alu_4bit");

        DynamicFloorplanner.OptimizationResult aluPlan =

                DynamicFloorplanner.optimize(alu);

        FloorplanConfig aluConfig =

                aluPlan.getSelectedConfig().orElseThrow();

        // =====================================
        // TEST 1: SIMPLE AND PLACEMENT
        // =====================================

        printSection("TEST 1: SIMPLE AND PLACEMENT");

        YosysDesign and = loadDesign("simple_and");

        GatePlacementResult andResult = place(

                and,

                DynamicFloorplanner.optimize(and)
        );

        require(

                andResult.isSuccessful(),

                andResult.getErrors().toString()
        );

        require(

                andResult.getPlacedGateCount() == 1,

                "Incorrect AND gate count"
        );

        require(

                andResult.getPlacedCellArea() == 9,

                "Incorrect AND gate area"
        );

        andResult.displayAllGates();

        passed(1);

        // =====================================
        // TEST 2: REAL ALU PLACEMENT
        // =====================================

        printSection("TEST 2: REAL ALU PLACEMENT");

        GatePlacementResult aluResult = place(alu, aluPlan);

        require(

                aluResult.isSuccessful(),

                aluResult.getErrors().toString()
        );

        require(

                aluResult.getPlacedGateCount() == 119,

                "Expected 119 ALU gates"
        );

        require(

                aluResult.getUnplacedGateCount() == 0,

                "ALU contains unplaced gates"
        );

        aluResult.displaySummary();

        aluResult.displayRows();

        aluResult.displayAllGates();

        passed(2);

        // =====================================
        // TEST 3: AREA PRESERVATION
        // =====================================

        printSection("TEST 3: AREA PRESERVATION");

        require(

                aluResult.getPlacedCellArea() == 1017,

                "ALU cell area changed"
        );

        System.out.println(

                "Placed cell area: "

                        + aluResult.getPlacedCellArea()
        );

        passed(3);

        // =====================================
        // TEST 4: CORE BOUNDARY
        // =====================================

        printSection("TEST 4: CORE BOUNDARY");

        for (PlacedGate gate : aluResult.getPlacedGates()) {

            require(

                    aluConfig.isInsideCore(

                            gate.x(),

                            gate.y(),

                            gate.width(),

                            gate.height()
                    ),

                    "Gate outside core"
            );
        }

        passed(4);

        // =====================================
        // TEST 5: ROW LEGALIZATION
        // =====================================

        printSection("TEST 5: ROW LEGALIZATION");

        for (PlacedGate gate : aluResult.getPlacedGates()) {

            require(

                    aluConfig.isInsidePlacementRow(

                            gate.rowIndex(),

                            gate.x(),

                            gate.y(),

                            gate.width(),

                            gate.height()
                    ),

                    "Invalid row placement"
            );
        }

        passed(5);

        // =====================================
        // TEST 6: OVERLAP PREVENTION
        // =====================================

        printSection("TEST 6: OVERLAP PREVENTION");

        List<PlacedGate> gates = aluResult.getPlacedGates();

        int checkedPairs = 0;

        for (int i = 0; i < gates.size(); i++) {

            for (int j = i + 1; j < gates.size(); j++) {

                require(

                        !isOverlapping(

                                gates.get(i),

                                gates.get(j)
                        ),

                        "Gate overlap detected"
                );

                checkedPairs++;
            }
        }

        System.out.println(
                "Gate pairs checked: " + checkedPairs
        );

        System.out.println("Overlaps: 0");

        passed(6);

        // =====================================
        // TEST 7: SPACING VALIDATION
        // =====================================

        printSection("TEST 7: SPACING VALIDATION");

        require(

                validateGeometry(aluConfig, gates).isEmpty(),

                "Geometry validation failed"
        );

        System.out.println("Spacing violations: 0");

        passed(7);

        // =====================================
        // TEST 8: UNIQUE INSTANCE NAMES
        // =====================================

        printSection("TEST 8: UNIQUE INSTANCE NAMES");

        Set<String> names = new HashSet<>();

        for (PlacedGate gate : gates) {

            require(

                    names.add(gate.instanceName()),

                    "Duplicate gate instance"
            );
        }

        require(names.size() == 119, "Incorrect gate count");

        passed(8);

        // =====================================
        // TEST 9: BEST-FIT DECREASING
        // =====================================

        printSection("TEST 9: BEST-FIT DECREASING");

        GatePlacementResult bestFit = place(

                alu,

                aluConfig,

                PlacementStrategy.BEST_FIT_DECREASING
        );

        require(

                bestFit.isSuccessful(),

                bestFit.getErrors().toString()
        );

        require(

                bestFit.getPlacedGateCount() == 119,

                "Best-fit placement incomplete"
        );

        bestFit.displaySummary();

        passed(9);

        // =====================================
        // TEST 10: INSUFFICIENT CAPACITY
        // =====================================

        printSection("TEST 10: INSUFFICIENT CAPACITY");

        GatePlacementResult smallResult = place(

                alu,

                reference.withDieDimensions(20, 20)
        );

        require(

                smallResult.getStatus()

                        == PlacementStatus.INSUFFICIENT_CAPACITY,

                "Capacity failure not detected"
        );

        require(

                smallResult.getUnplacedGateCount() > 0,

                "Expected unplaced cells"
        );

        System.out.println(

                "Unplaced gates: "

                        + smallResult.getUnplacedGateCount()
        );

        passed(10);

        // =====================================
        // TEST 11: INVALID GATE DETECTION
        // =====================================

        printSection("TEST 11: INVALID GATE DETECTION");

        List<PlacedGate> damaged = new ArrayList<>(gates);

        PlacedGate original = damaged.get(0);

        damaged.set(

                0,

                new PlacedGate(

                        original.instanceName(),

                        original.gateType(),

                        original.width(),

                        original.height(),

                        0,

                        0,

                        original.rowIndex()
                )
        );

        require(

                !validateGeometry(aluConfig, damaged).isEmpty(),

                "Invalid coordinate not detected"
        );

        List<PlacedGate> duplicate = new ArrayList<>(gates);

        duplicate.add(gates.get(0));

        require(

                !validateGeometry(aluConfig, duplicate).isEmpty(),

                "Duplicate gate not detected"
        );

        List<PlacedGate> missing = new ArrayList<>(gates);

        missing.remove(0);

        require(

                !validatePlacement(

                        alu,

                        aluConfig,

                        missing

                ).isEmpty(),

                "Missing gate not detected"
        );

        passed(11);

        // =====================================
        // TEST 12: DETERMINISTIC PLACEMENT
        // =====================================

        printSection("TEST 12: DETERMINISTIC PLACEMENT");

        GatePlacementResult repeated = place(alu, aluConfig);

        require(

                repeated.getPlacedGates().equals(gates),

                "Placement is not deterministic"
        );

        passed(12);

        // =====================================
        // TEST 13: IMMUTABLE RESULTS
        // =====================================

        printSection("TEST 13: IMMUTABLE RESULTS");

        boolean immutable = false;

        try {

            gates.clear();

        } catch (UnsupportedOperationException exception) {

            immutable = true;
        }

        require(immutable, "Gate collection is mutable");

        passed(13);

        // =====================================
        // TEST 14: CHIP COMPONENT COMPATIBILITY
        // =====================================

        printSection("TEST 14: CHIP COMPONENT COMPATIBILITY");

        ArrayList<ChipComponent> components =

                aluResult.createComponents();

        require(

                components.size() == 119,

                "Incorrect component conversion"
        );

        long componentArea = components.stream()

                .mapToLong(ChipComponent::calculateArea)

                .sum();

        require(

                componentArea == 1017,

                "Component area mismatch"
        );

        passed(14);

        // =====================================
        // TEST 15: EXTERNAL TERMINAL INTEGRATION
        // =====================================

        printSection("TEST 15: EXTERNAL TERMINAL INTEGRATION");

        ExternalPortPlacer.TerminalPlacementResult terminals =

                ExternalPortPlacer.place(alu, aluConfig);

        require(

                terminals.isSuccessful(),

                terminals.getErrors().toString()
        );

        require(

                terminals.getPlacedTerminalCount() == 18,

                "Incorrect external terminal count"
        );

        List<String> integrationErrors =

                validateTerminalIntegration(

                        aluResult,

                        terminals
                );

        require(

                integrationErrors.isEmpty(),

                integrationErrors.toString()
        );

        System.out.println("Internal gates: 119");

        System.out.println("External terminals: 18");

        System.out.println("Gate-terminal intersections: 0");

        passed(15);

        // =====================================
        // TEST 16: ALL FIVE HARDWARE DESIGNS
        // =====================================

        printSection("TEST 16: ALL FIVE HARDWARE DESIGNS");

        String[] modules = {

                "simple_and",

                "half_adder",

                "full_adder",

                "ripple_carry_adder",

                "alu_4bit"
        };

        int totalGates = 0;

        long totalArea = 0;

        int totalTerminals = 0;

        for (String module : modules) {

            YosysDesign design = loadDesign(module);

            DynamicFloorplanner.OptimizationResult plan =

                    DynamicFloorplanner.optimize(design);

            GatePlacementResult result = place(design, plan);

            require(

                    result.isSuccessful(),

                    module + ": " + result.getErrors()
            );

            require(

                    validatePlacement(

                            design,

                            result.getConfig(),

                            result.getPlacedGates()

                    ).isEmpty(),

                    "Independent placement validation failed"
            );

            ExternalPortPlacer.TerminalPlacementResult ports =

                    ExternalPortPlacer.place(

                            design,

                            result.getConfig()
                    );

            require(

                    validateTerminalIntegration(

                            result,

                            ports

                    ).isEmpty(),

                    "Terminal integration failed"
            );

            totalGates += result.getPlacedGateCount();

            totalArea += result.getPlacedCellArea();

            totalTerminals += ports.getPlacedTerminalCount();

            System.out.printf(

                    Locale.US,

                    "%s | Die=%dx%d | Gates=%d | "
                            + "Area=%d | Rows=%d/%d | "
                            + "Coverage=%.2f%% | Time=%.3f ms%n",

                    module,

                    result.getConfig().getDieWidth(),

                    result.getConfig().getDieHeight(),

                    result.getPlacedGateCount(),

                    result.getPlacedCellArea(),

                    result.getUsedRows(),

                    result.getAvailableRows(),

                    result.getPlacementCoverage(),

                    result.getElapsedMilliseconds()
            );
        }

        require(totalGates == 147, "Combined gate count mismatch");

        require(totalArea == 1290, "Combined cell area mismatch");

        System.out.println(
                "Combined placed gates: " + totalGates
        );

        System.out.println(
                "Combined placed cell area: " + totalArea
        );

        System.out.println(
                "Combined external terminals: " + totalTerminals
        );

        passed(16);

        // =====================================
        // TEST 17: EXISTING DESIGN INTEGRITY
        // =====================================

        printSection("TEST 17: EXISTING DESIGN INTEGRITY");

        require(

                alu.getCellCount() == 119,

                "Original cell count changed"
        );

        require(

                alu.getConnectedSignalCount() == 130,

                "Original connectivity changed"
        );

        require(

                alu.getTotalEndpointCount() == 375,

                "Original endpoint count changed"
        );

        require(

                reference.getDieWidth() == 60

                        && reference.getDieHeight() == 50,

                "Reference configuration changed"
        );

        passed(17);

        // =====================================
        // TEST 18: ROW STATISTICS
        // =====================================

        printSection("TEST 18: ROW STATISTICS");

        int rowGateCount = aluResult.getRowStatistics()

                .stream()

                .mapToInt(RowStatistics::gateCount)

                .sum();

        long rowArea = aluResult.getRowStatistics()

                .stream()

                .mapToLong(RowStatistics::occupiedArea)

                .sum();

        require(

                rowGateCount == 119,

                "Row gate count mismatch"
        );

        require(

                rowArea == 1017,

                "Row area mismatch"
        );

        for (RowStatistics row :

                aluResult.getRowStatistics()) {

            require(

                    row.getRemainingWidth() >= 0,

                    "Row capacity exceeded"
            );
        }

        passed(18);

        // =====================================
        // FINAL REPORT
        // =====================================

        printSection("FINAL VERIFICATION REPORT");

        System.out.println("Simple AND placement: PASSED");

        System.out.println("Real ALU placement: PASSED");

        System.out.println("Area preservation: PASSED");

        System.out.println("Core boundary: PASSED");

        System.out.println("Row legalization: PASSED");

        System.out.println("Overlap prevention: PASSED");

        System.out.println("Spacing validation: PASSED");

        System.out.println("Unique instances: PASSED");

        System.out.println("Best-fit placement: PASSED");

        System.out.println("Capacity failure detection: PASSED");

        System.out.println("Invalid gate detection: PASSED");

        System.out.println("Deterministic placement: PASSED");

        System.out.println("Immutable results: PASSED");

        System.out.println("ChipComponent compatibility: PASSED");

        System.out.println("External terminal integration: PASSED");

        System.out.println("All five hardware designs: PASSED");

        System.out.println("Existing design integrity: PASSED");

        System.out.println("Row statistics: PASSED");

        printSection(

                "ALL 18 REAL GATE PLACER TESTS PASSED!"
        );

        System.out.println(
                "ALL 5 REAL HARDWARE DESIGNS PLACED!"
        );

        System.out.println(
                "147 PHYSICAL GATES PLACED!"
        );

        System.out.println(
                "1290 TOTAL PHYSICAL CELL AREA!"
        );

        System.out.println(
                "ALU PLACED GATES: 119"
        );

        System.out.println(
                "ALU UNPLACED GATES: 0"
        );

        System.out.println(
                "ALU OVERLAPS: 0"
        );

        System.out.println(
                "ALU SPACING VIOLATIONS: 0"
        );

        System.out.println(
                "ALU EXTERNAL TERMINALS: 18"
        );

        System.out.println(
                "REAL GATE PLACEMENT ENGINE READY"
        );

        System.out.println(
                "ROUTING: NOT PERFORMED"
        );

        System.out.println(
                "DAY 13 - STEP 5 COMPLETE"
        );

        System.out.println(
                "========================================"
        );
    }
}