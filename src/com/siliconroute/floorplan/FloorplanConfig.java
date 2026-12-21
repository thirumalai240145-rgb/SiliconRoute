package com.siliconroute.floorplan;

import com.siliconroute.eda.GateLibrary;
import com.siliconroute.eda.YosysDesign;
import com.siliconroute.eda.YosysNetlistImporter;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

public final class FloorplanConfig {

    // ========================================
    // DEFAULT CONFIGURATION
    // ========================================

    public static final int DEFAULT_DIE_WIDTH = 60;
    public static final int DEFAULT_DIE_HEIGHT = 50;
    public static final int DEFAULT_MARGIN = 3;
    public static final int DEFAULT_CELL_SPACING = 1;
    public static final int DEFAULT_ROW_SPACING = 1;
    public static final int DEFAULT_ROW_HEIGHT = 3;
    public static final int DEFAULT_TERMINAL_SPACING = 2;

    public static final double
        DEFAULT_TARGET_UTILIZATION = 45.0;

    private static final Path NETLIST_DIRECTORY =
        Path.of(
            System.getProperty("user.home"),
            "Documents",
            "SiliconRoute_EDA"
        );

    // ========================================
    // IMMUTABLE CONFIGURATION FIELDS
    // ========================================

    private final int dieWidth;
    private final int dieHeight;

    private final int leftMargin;
    private final int rightMargin;
    private final int topMargin;
    private final int bottomMargin;

    private final int cellSpacing;
    private final int rowSpacing;
    private final int rowHeight;
    private final int terminalSpacing;

    private final double targetUtilization;

    // ========================================
    // COMPLETE CONSTRUCTOR
    // ========================================

    public FloorplanConfig(
        int dieWidth,
        int dieHeight,
        int leftMargin,
        int rightMargin,
        int topMargin,
        int bottomMargin,
        int cellSpacing,
        int rowSpacing,
        int rowHeight,
        int terminalSpacing,
        double targetUtilization
    ) {

        if (dieWidth <= 0 || dieHeight <= 0) {
            throw new IllegalArgumentException(
                "Die dimensions must be positive"
            );
        }

        if (leftMargin < 0
                || rightMargin < 0
                || topMargin < 0
                || bottomMargin < 0) {

            throw new IllegalArgumentException(
                "Margins cannot be negative"
            );
        }

        if ((long) leftMargin + rightMargin
                >= dieWidth) {

            throw new IllegalArgumentException(
                "Horizontal margins consume die width"
            );
        }

        if ((long) topMargin + bottomMargin
                >= dieHeight) {

            throw new IllegalArgumentException(
                "Vertical margins consume die height"
            );
        }

        if (cellSpacing < 0 || rowSpacing < 0) {
            throw new IllegalArgumentException(
                "Spacing cannot be negative"
            );
        }

        if (rowHeight <= 0) {
            throw new IllegalArgumentException(
                "Row height must be positive"
            );
        }

        int coreHeight =
            dieHeight - topMargin - bottomMargin;

        if (rowHeight > coreHeight) {
            throw new IllegalArgumentException(
                "Row height exceeds core height"
            );
        }

        if (terminalSpacing <= 0) {
            throw new IllegalArgumentException(
                "Terminal spacing must be positive"
            );
        }

        validateTargetUtilization(
            targetUtilization
        );

        // Ensure that row pitch is representable.
        Math.addExact(rowHeight, rowSpacing);

        this.dieWidth = dieWidth;
        this.dieHeight = dieHeight;

        this.leftMargin = leftMargin;
        this.rightMargin = rightMargin;
        this.topMargin = topMargin;
        this.bottomMargin = bottomMargin;

        this.cellSpacing = cellSpacing;
        this.rowSpacing = rowSpacing;
        this.rowHeight = rowHeight;
        this.terminalSpacing = terminalSpacing;

        this.targetUtilization =
            targetUtilization;
    }

    // ========================================
    // SIMPLIFIED CONSTRUCTOR
    // ========================================

    public FloorplanConfig(
        int dieWidth,
        int dieHeight,
        int uniformMargin,
        int cellSpacing,
        int rowSpacing,
        int rowHeight,
        int terminalSpacing,
        double targetUtilization
    ) {

        this(
            dieWidth,
            dieHeight,
            uniformMargin,
            uniformMargin,
            uniformMargin,
            uniformMargin,
            cellSpacing,
            rowSpacing,
            rowHeight,
            terminalSpacing,
            targetUtilization
        );
    }

    // ========================================
    // DEFAULT CONFIGURATION FACTORY
    // ========================================

    public static FloorplanConfig createDefault() {

        return new FloorplanConfig(
            DEFAULT_DIE_WIDTH,
            DEFAULT_DIE_HEIGHT,
            DEFAULT_MARGIN,
            DEFAULT_CELL_SPACING,
            DEFAULT_ROW_SPACING,
            DEFAULT_ROW_HEIGHT,
            DEFAULT_TERMINAL_SPACING,
            DEFAULT_TARGET_UTILIZATION
        );
    }

    // ========================================
    // TARGET UTILIZATION VALIDATION
    // ========================================

    private static void validateTargetUtilization(
        double utilization
    ) {

        if (!Double.isFinite(utilization)
                || utilization <= 0
                || utilization > 100) {

            throw new IllegalArgumentException(
                "Target utilization must be > 0 "
                + "and <= 100"
            );
        }
    }

    // ========================================
    // CONFIGURATION GETTERS
    // ========================================

    public int getDieWidth() {
        return dieWidth;
    }

    public int getDieHeight() {
        return dieHeight;
    }

    public int getLeftMargin() {
        return leftMargin;
    }

    public int getRightMargin() {
        return rightMargin;
    }

    public int getTopMargin() {
        return topMargin;
    }

    public int getBottomMargin() {
        return bottomMargin;
    }

    public int getCellSpacing() {
        return cellSpacing;
    }

    public int getRowSpacing() {
        return rowSpacing;
    }

    public int getRowHeight() {
        return rowHeight;
    }

    public int getTerminalSpacing() {
        return terminalSpacing;
    }

    public double getTargetUtilization() {
        return targetUtilization;
    }

    // ========================================
    // DIE GEOMETRY
    // ========================================

    public long getDieArea() {

        return (long) dieWidth * dieHeight;
    }

    public double getDieAspectRatio() {

        return (double) dieWidth / dieHeight;
    }

    // ========================================
    // CORE GEOMETRY
    // ========================================

    public int getCoreX() {

        return leftMargin;
    }

    public int getCoreY() {

        return topMargin;
    }

    public int getCoreWidth() {

        return dieWidth
            - leftMargin
            - rightMargin;
    }

    public int getCoreHeight() {

        return dieHeight
            - topMargin
            - bottomMargin;
    }

    public int getCoreRight() {

        return dieWidth - rightMargin;
    }

    public int getCoreBottom() {

        return dieHeight - bottomMargin;
    }

    public long getCoreArea() {

        return (long) getCoreWidth()
            * getCoreHeight();
    }

    public double getCoreAspectRatio() {

        return (double) getCoreWidth()
            / getCoreHeight();
    }

    public long getPeripheralArea() {

        return getDieArea() - getCoreArea();
    }

    // ========================================
    // PLACEMENT ROW CALCULATIONS
    // ========================================

    public int getRowPitch() {

        return rowHeight + rowSpacing;
    }

    public int getRowCount() {

        return (int) (
            ((long) getCoreHeight() + rowSpacing)
            / getRowPitch()
        );
    }

    public int getRowY(int rowIndex) {

        Objects.checkIndex(
            rowIndex,
            getRowCount()
        );

        return Math.toIntExact(
            (long) getCoreY()
            + (long) rowIndex * getRowPitch()
        );
    }

    public List<Integer> getRowPositions() {

        List<Integer> positions =
            new ArrayList<>();

        for (int i = 0; i < getRowCount(); i++) {

            positions.add(getRowY(i));
        }

        return List.copyOf(positions);
    }

    public long getTotalRowArea() {

        return (long) getRowCount()
            * rowHeight
            * getCoreWidth();
    }

    public long getAreaOutsideRows() {

        return getCoreArea()
            - getTotalRowArea();
    }

    // ========================================
    // IMMUTABLE PLACEMENT ROW MODEL
    // ========================================

    public record PlacementRow(
        int index,
        int x,
        int y,
        int width,
        int height
    ) {

        public PlacementRow {

            if (index < 0
                    || x < 0
                    || y < 0
                    || width <= 0
                    || height <= 0) {

                throw new IllegalArgumentException(
                    "Invalid placement row"
                );
            }
        }

        public long getArea() {

            return (long) width * height;
        }

        public long getRight() {

            return (long) x + width;
        }

        public long getBottom() {

            return (long) y + height;
        }
    }

    public List<PlacementRow> getPlacementRows() {

        List<PlacementRow> rows =
            new ArrayList<>();

        for (int i = 0; i < getRowCount(); i++) {

            rows.add(
                new PlacementRow(
                    i,
                    getCoreX(),
                    getRowY(i),
                    getCoreWidth(),
                    rowHeight
                )
            );
        }

        return List.copyOf(rows);
    }

    // ========================================
    // CELL BOUNDARY CHECKING
    // ========================================

    public boolean isInsideDie(
        int x,
        int y,
        int width,
        int height
    ) {

        if (width <= 0 || height <= 0) {
            return false;
        }

        return x >= 0
            && y >= 0
            && (long) x + width <= dieWidth
            && (long) y + height <= dieHeight;
    }

    public boolean isInsideCore(
        int x,
        int y,
        int width,
        int height
    ) {

        if (width <= 0 || height <= 0) {
            return false;
        }

        return x >= getCoreX()
            && y >= getCoreY()
            && (long) x + width <= getCoreRight()
            && (long) y + height <= getCoreBottom();
    }

    public boolean canCellFitInCore(
        int width,
        int height
    ) {

        return width > 0
            && height > 0
            && width <= getCoreWidth()
            && height <= getCoreHeight();
    }

    public boolean canCellFitInRow(
        int width,
        int height
    ) {

        return width > 0
            && height > 0
            && width <= getCoreWidth()
            && height <= rowHeight;
    }

    public boolean isInsidePlacementRow(
        int rowIndex,
        int x,
        int y,
        int width,
        int height
    ) {

        int rowY = getRowY(rowIndex);

        if (width <= 0 || height <= 0) {
            return false;
        }

        return isInsideCore(
                x,
                y,
                width,
                height
            )
            && y >= rowY
            && (long) y + height
                <= (long) rowY + rowHeight;
    }

    // ========================================
    // UNIFORM CELL CAPACITY ESTIMATION
    // ========================================

    public int estimateCellsPerRow(
        int cellWidth
    ) {

        if (cellWidth <= 0) {
            throw new IllegalArgumentException(
                "Cell width must be positive"
            );
        }

        if (cellWidth > getCoreWidth()) {
            return 0;
        }

        return (int) (
            ((long) getCoreWidth() + cellSpacing)
            / ((long) cellWidth + cellSpacing)
        );
    }

    public long estimateUniformCellCapacity(
        int cellWidth,
        int cellHeight
    ) {

        if (cellWidth <= 0 || cellHeight <= 0) {
            throw new IllegalArgumentException(
                "Cell dimensions must be positive"
            );
        }

        if (!canCellFitInRow(
                cellWidth,
                cellHeight
            )) {

            return 0;
        }

        return (long) estimateCellsPerRow(
            cellWidth
        ) * getRowCount();
    }

    // ========================================
    // UTILIZATION CALCULATIONS
    // ========================================

    private static void validateCellArea(
        long cellArea
    ) {

        if (cellArea < 0) {
            throw new IllegalArgumentException(
                "Cell area cannot be negative"
            );
        }
    }

    public double calculateDieUtilization(
        long cellArea
    ) {

        validateCellArea(cellArea);

        return 100.0 * cellArea / getDieArea();
    }

    public double calculateCoreUtilization(
        long cellArea
    ) {

        validateCellArea(cellArea);

        return 100.0 * cellArea / getCoreArea();
    }

    public double calculateRowAreaUtilization(
        long cellArea
    ) {

        validateCellArea(cellArea);

        return 100.0 * cellArea
            / getTotalRowArea();
    }

    public long getFreeDieArea(
        long cellArea
    ) {

        validateCellArea(cellArea);

        return getDieArea() - cellArea;
    }

    public long getFreeCoreArea(
        long cellArea
    ) {

        validateCellArea(cellArea);

        return getCoreArea() - cellArea;
    }

    public boolean hasSufficientCoreArea(
        long cellArea
    ) {

        validateCellArea(cellArea);

        return cellArea <= getCoreArea();
    }

    public boolean meetsTargetUtilization(
        long cellArea
    ) {

        return calculateCoreUtilization(cellArea)
            <= targetUtilization;
    }

    // ========================================
    // EXTERNAL TERMINAL CAPACITY
    // ========================================

    // Reserve both corners of each die edge.
    // Terminals begin at terminalSpacing.

    private int estimateEdgeCapacity(
        int edgeLength
    ) {

        return Math.max(
            0,
            edgeLength / terminalSpacing - 1
        );
    }

    public int getLeftTerminalCapacity() {

        return estimateEdgeCapacity(dieHeight);
    }

    public int getRightTerminalCapacity() {

        return estimateEdgeCapacity(dieHeight);
    }

    public int getTopTerminalCapacity() {

        return estimateEdgeCapacity(dieWidth);
    }

    public int getBottomTerminalCapacity() {

        return estimateEdgeCapacity(dieWidth);
    }

    public long getTotalTerminalCapacity() {

        return (long) getLeftTerminalCapacity()
            + getRightTerminalCapacity()
            + getTopTerminalCapacity()
            + getBottomTerminalCapacity();
    }

    public boolean canFitInputOutputTerminals(
        int inputBits,
        int outputBits
    ) {

        if (inputBits < 0 || outputBits < 0) {
            throw new IllegalArgumentException(
                "Terminal counts cannot be negative"
            );
        }

        // Initial policy:
        // Inputs on left, outputs on right.

        return inputBits
                <= getLeftTerminalCapacity()
            && outputBits
                <= getRightTerminalCapacity();
    }

    // ========================================
    // IMMUTABLE CONFIGURATION UPDATES
    // ========================================

    public FloorplanConfig withDieDimensions(
        int newWidth,
        int newHeight
    ) {

        return new FloorplanConfig(
            newWidth,
            newHeight,
            leftMargin,
            rightMargin,
            topMargin,
            bottomMargin,
            cellSpacing,
            rowSpacing,
            rowHeight,
            terminalSpacing,
            targetUtilization
        );
    }

    public FloorplanConfig withTargetUtilization(
        double newTarget
    ) {

        return new FloorplanConfig(
            dieWidth,
            dieHeight,
            leftMargin,
            rightMargin,
            topMargin,
            bottomMargin,
            cellSpacing,
            rowSpacing,
            rowHeight,
            terminalSpacing,
            newTarget
        );
    }

    // ========================================
    // REQUIRED CORE AREA
    // ========================================

    public static long estimateRequiredCoreArea(
        long cellArea,
        double targetUtilization
    ) {

        validateCellArea(cellArea);

        validateTargetUtilization(
            targetUtilization
        );

        // Reuse the verified Day 12 area formula.

        return GateLibrary.estimateRequiredChipArea(
            cellArea,
            targetUtilization
        );
    }

    // ========================================
    // PRELIMINARY AUTOMATIC SQUARE SIZING
    // ========================================

    public static FloorplanConfig
        createAreaBasedSquareConfig(

            GateLibrary.PhysicalDesign design,

            int margin,

            int cellSpacing,

            int rowSpacing,

            int rowHeight,

            int terminalSpacing,

            double targetUtilization

        ) {

        Objects.requireNonNull(
            design,
            "Physical design cannot be null"
        );

        if (margin < 0) {
            throw new IllegalArgumentException(
                "Margin cannot be negative"
            );
        }

        if (rowHeight <= 0) {
            throw new IllegalArgumentException(
                "Row height must be positive"
            );
        }

        if (design.getMaximumCellHeight()
                > rowHeight) {

            throw new IllegalArgumentException(
                "Row height is smaller than "
                + "the tallest physical cell"
            );
        }

        long requiredArea =
            estimateRequiredCoreArea(
                design.getTotalCellArea(),
                targetUtilization
            );

        long coreSide = (long) Math.ceil(
            Math.sqrt(requiredArea)
        );

        coreSide = Math.max(
            coreSide,
            design.getMaximumCellWidth()
        );

        coreSide = Math.max(
            coreSide,
            rowHeight
        );

        coreSide = Math.max(1, coreSide);

        long dieSide = Math.addExact(
            coreSide,
            2L * margin
        );

        int dimension = Math.toIntExact(dieSide);

        return new FloorplanConfig(
            dimension,
            dimension,
            margin,
            cellSpacing,
            rowSpacing,
            rowHeight,
            terminalSpacing,
            targetUtilization
        );
    }

    // ========================================
    // DISPLAY CONFIGURATION
    // ========================================

    public void displaySummary() {

        header("FLOORPLAN CONFIGURATION");

        System.out.println(
            "Die width: " + dieWidth
        );

        System.out.println(
            "Die height: " + dieHeight
        );

        System.out.println(
            "Die area: " + getDieArea()
        );

        System.out.println(
            "Left margin: " + leftMargin
        );

        System.out.println(
            "Right margin: " + rightMargin
        );

        System.out.println(
            "Top margin: " + topMargin
        );

        System.out.println(
            "Bottom margin: " + bottomMargin
        );

        System.out.println(
            "Core origin: ("
            + getCoreX() + ", "
            + getCoreY() + ")"
        );

        System.out.println(
            "Core dimensions: "
            + getCoreWidth() + " x "
            + getCoreHeight()
        );

        System.out.println(
            "Core area: " + getCoreArea()
        );

        System.out.println(
            "Peripheral area: "
            + getPeripheralArea()
        );

        System.out.printf(
            Locale.US,
            "Die aspect ratio: %.4f%n",
            getDieAspectRatio()
        );

        System.out.printf(
            Locale.US,
            "Core aspect ratio: %.4f%n",
            getCoreAspectRatio()
        );

        System.out.println(
            "Horizontal cell spacing: "
            + cellSpacing
        );

        System.out.println(
            "Vertical row spacing: "
            + rowSpacing
        );

        System.out.println(
            "Placement row height: "
            + rowHeight
        );

        System.out.println(
            "Row pitch: " + getRowPitch()
        );

        System.out.println(
            "Placement rows: " + getRowCount()
        );

        System.out.println(
            "Row positions: "
            + getRowPositions()
        );

        System.out.println(
            "Total placement row area: "
            + getTotalRowArea()
        );

        System.out.println(
            "Core area outside rows: "
            + getAreaOutsideRows()
        );

        System.out.printf(
            Locale.US,
            "Target core utilization: %.2f%%%n",
            targetUtilization
        );

        System.out.println(
            "Terminal spacing: "
            + terminalSpacing
        );

        System.out.println(
            "Left terminal capacity: "
            + getLeftTerminalCapacity()
        );

        System.out.println(
            "Right terminal capacity: "
            + getRightTerminalCapacity()
        );

        System.out.println(
            "Top terminal capacity: "
            + getTopTerminalCapacity()
        );

        System.out.println(
            "Bottom terminal capacity: "
            + getBottomTerminalCapacity()
        );

        System.out.println(
            "Total terminal capacity: "
            + getTotalTerminalCapacity()
        );

        System.out.println(
            "Units: Abstract layout units"
        );

        System.out.println(
            "Placement status: NOT PERFORMED"
        );
    }

    // ========================================
    // DISPLAY HARDWARE AREA ANALYSIS
    // ========================================

    public void displayAreaAnalysis(
        long cellArea
    ) {

        validateCellArea(cellArea);

        header("FLOORPLAN AREA ANALYSIS");

        System.out.println(
            "Total cell area: " + cellArea
        );

        System.out.println(
            "Die area: " + getDieArea()
        );

        System.out.println(
            "Core area: " + getCoreArea()
        );

        System.out.println(
            "Free die area: "
            + getFreeDieArea(cellArea)
        );

        System.out.println(
            "Free core area: "
            + getFreeCoreArea(cellArea)
        );

        System.out.printf(
            Locale.US,
            "Die utilization: %.2f%%%n",
            calculateDieUtilization(cellArea)
        );

        System.out.printf(
            Locale.US,
            "Core utilization: %.2f%%%n",
            calculateCoreUtilization(cellArea)
        );

        System.out.printf(
            Locale.US,
            "Row area utilization: %.2f%%%n",
            calculateRowAreaUtilization(cellArea)
        );

        System.out.println(
            "Core area capacity: "
            + (hasSufficientCoreArea(cellArea)
                ? "SUFFICIENT"
                : "INSUFFICIENT")
        );

        System.out.println(
            "Target utilization status: "
            + (meetsTargetUtilization(cellArea)
                ? "MET"
                : "EXCEEDED")
        );

        System.out.println(
            "Placement feasibility: NOT TESTED"
        );

        System.out.println(
            "Routing feasibility: NOT TESTED"
        );
    }

    // ========================================
    // TESTING UTILITIES
    // ========================================

    private static void header(String title) {

        System.out.println();

        System.out.println(
            "========================================"
        );

        System.out.println(title);

        System.out.println(
            "========================================"
        );
    }

    private static void require(
        boolean condition,
        String message
    ) {

        if (!condition) {

            throw new IllegalStateException(
                "TEST FAILED: " + message
            );
        }
    }

    private static void requireClose(
        double actual,
        double expected,
        String message
    ) {

        require(
            Math.abs(actual - expected) < 0.000001,
            message
        );
    }

    private static void expectIllegalArgument(
        Runnable operation,
        String label
    ) {

        try {

            operation.run();

        } catch (IllegalArgumentException e) {

            System.out.println(
                label + ": REJECTED CORRECTLY"
            );

            return;
        }

        throw new IllegalStateException(
            "TEST FAILED: Expected rejection: "
            + label
        );
    }

    private static void passed(int number) {

        System.out.println();

        System.out.println(
            "TEST " + number + " PASSED"
        );
    }

    // ========================================
    // TEST 1: DEFAULT CONFIGURATION
    // ========================================

    private static void testDefaultConfig() {

        header("TEST 1: DEFAULT CONFIGURATION");

        FloorplanConfig config =
            createDefault();

        require(
            config.getDieWidth() == 60,
            "Incorrect default die width"
        );

        require(
            config.getDieHeight() == 50,
            "Incorrect default die height"
        );

        require(
            config.getDieArea() == 3000,
            "Incorrect die area"
        );

        require(
            config.getTargetUtilization() == 45.0,
            "Incorrect utilization target"
        );

        config.displaySummary();

        passed(1);
    }

    // ========================================
    // TEST 2: CORE GEOMETRY
    // ========================================

    private static void testCoreGeometry() {

        header("TEST 2: CORE GEOMETRY");

        FloorplanConfig config =
            createDefault();

        require(
            config.getCoreX() == 3,
            "Incorrect core X"
        );

        require(
            config.getCoreY() == 3,
            "Incorrect core Y"
        );

        require(
            config.getCoreWidth() == 54,
            "Incorrect core width"
        );

        require(
            config.getCoreHeight() == 44,
            "Incorrect core height"
        );

        require(
            config.getCoreArea() == 2376,
            "Incorrect core area"
        );

        require(
            config.getPeripheralArea() == 624,
            "Incorrect peripheral area"
        );

        require(
            config.getCoreRight() == 57,
            "Incorrect right boundary"
        );

        require(
            config.getCoreBottom() == 47,
            "Incorrect bottom boundary"
        );

        System.out.println(
            "Core origin: (3, 3)"
        );

        System.out.println(
            "Core dimensions: 54 x 44"
        );

        System.out.println(
            "Core area: 2376"
        );

        passed(2);
    }

    // ========================================
    // TEST 3: ASYMMETRIC MARGINS
    // ========================================

    private static void testAsymmetricMargins() {

        header("TEST 3: ASYMMETRIC MARGINS");

        FloorplanConfig config =
            new FloorplanConfig(
                80,
                60,
                2,
                4,
                3,
                5,
                1,
                1,
                3,
                2,
                45.0
            );

        require(
            config.getCoreWidth() == 74,
            "Incorrect asymmetric core width"
        );

        require(
            config.getCoreHeight() == 52,
            "Incorrect asymmetric core height"
        );

        require(
            config.getCoreArea() == 3848,
            "Incorrect asymmetric core area"
        );

        require(
            config.getCoreX() == 2
                && config.getCoreY() == 3,
            "Incorrect asymmetric core origin"
        );

        System.out.println(
            "Independent margins: VERIFIED"
        );

        System.out.println(
            "Core dimensions: 74 x 52"
        );

        passed(3);
    }

    // ========================================
    // TEST 4: PLACEMENT ROWS
    // ========================================

    private static void testPlacementRows() {

        header("TEST 4: PLACEMENT ROWS");

        FloorplanConfig config =
            createDefault();

        require(
            config.getRowPitch() == 4,
            "Incorrect row pitch"
        );

        require(
            config.getRowCount() == 11,
            "Incorrect placement row count"
        );

        require(
            config.getRowY(0) == 3,
            "Incorrect first row position"
        );

        require(
            config.getRowY(10) == 43,
            "Incorrect last row position"
        );

        require(
            config.getTotalRowArea() == 1782,
            "Incorrect total row area"
        );

        require(
            config.getAreaOutsideRows() == 594,
            "Incorrect area outside rows"
        );

        List<PlacementRow> rows =
            config.getPlacementRows();

        for (PlacementRow row : rows) {

            require(
                config.isInsideCore(
                    row.x(),
                    row.y(),
                    row.width(),
                    row.height()
                ),
                "Placement row outside core"
            );

            System.out.println(
                "Row " + row.index()
                + " : X=" + row.x()
                + ", Y=" + row.y()
                + ", Width=" + row.width()
                + ", Height=" + row.height()
            );
        }

        passed(4);
    }

    // ========================================
    // TEST 5: CELL CAPACITY AND SPACING
    // ========================================

    private static void testCellCapacity() {

        header("TEST 5: CELL CAPACITY AND SPACING");

        FloorplanConfig config =
            createDefault();

        require(
            config.estimateCellsPerRow(3) == 13,
            "Incorrect NAND row capacity"
        );

        require(
            config.estimateCellsPerRow(5) == 9,
            "Incorrect XOR row capacity"
        );

        require(
            config.estimateUniformCellCapacity(
                3,
                2
            ) == 143,
            "Incorrect uniform NAND capacity"
        );

        require(
            config.estimateUniformCellCapacity(
                5,
                3
            ) == 99,
            "Incorrect uniform XOR capacity"
        );

        require(
            config.estimateUniformCellCapacity(
                3,
                4
            ) == 0,
            "Tall cell should not fit in row"
        );

        System.out.println(
            "NAND cells per row: 13"
        );

        System.out.println(
            "Uniform NAND capacity: 143"
        );

        System.out.println(
            "XOR cells per row: 9"
        );

        System.out.println(
            "Uniform XOR capacity: 99"
        );

        passed(5);
    }

    // ========================================
    // TEST 6: UTILIZATION CALCULATIONS
    // ========================================

    private static void testUtilization() {

        header("TEST 6: UTILIZATION CALCULATIONS");

        FloorplanConfig config =
            createDefault();

        long aluArea = 1017;

        requireClose(
            config.calculateDieUtilization(aluArea),
            33.9,
            "Incorrect die utilization"
        );

        requireClose(
            config.calculateCoreUtilization(aluArea),
            100.0 * 1017 / 2376,
            "Incorrect core utilization"
        );

        require(
            config.getFreeCoreArea(aluArea) == 1359,
            "Incorrect free core area"
        );

        require(
            config.getFreeDieArea(aluArea) == 1983,
            "Incorrect free die area"
        );

        require(
            config.meetsTargetUtilization(aluArea),
            "ALU should meet 45 percent target"
        );

        require(
            !config.hasSufficientCoreArea(3000),
            "Oversized design should fail"
        );

        require(
            !config.meetsTargetUtilization(2000),
            "Dense design should exceed target"
        );

        config.displayAreaAnalysis(aluArea);

        passed(6);
    }

    // ========================================
    // TEST 7: BOUNDARY CHECKING
    // ========================================

    private static void testBoundaries() {

        header("TEST 7: BOUNDARY CHECKING");

        FloorplanConfig config =
            createDefault();

        require(
            config.isInsideCore(3, 3, 3, 2),
            "Valid NAND rejected"
        );

        require(
            config.isInsideCore(54, 44, 3, 3),
            "Exact core boundary rejected"
        );

        require(
            !config.isInsideCore(55, 44, 3, 3),
            "Core overflow not detected"
        );

        require(
            !config.isInsideCore(0, 0, 3, 3),
            "Margin placement not rejected"
        );

        require(
            config.isInsideDie(0, 0, 3, 3),
            "Valid die rectangle rejected"
        );

        require(
            !config.isInsideDie(-1, 0, 3, 3),
            "Negative coordinate not detected"
        );

        require(
            !config.isInsideCore(3, 3, 0, 3),
            "Zero width not detected"
        );

        require(
            config.isInsidePlacementRow(
                0, 3, 3, 3, 3
            ),
            "Valid row placement rejected"
        );

        require(
            !config.isInsidePlacementRow(
                0, 3, 5, 3, 3
            ),
            "Row overflow not detected"
        );

        require(
            config.canCellFitInRow(5, 3),
            "XOR should fit in row"
        );

        require(
            !config.canCellFitInRow(5, 4),
            "Tall cell should not fit in row"
        );

        System.out.println(
            "Die boundaries: VERIFIED"
        );

        System.out.println(
            "Core boundaries: VERIFIED"
        );

        System.out.println(
            "Placement row boundaries: VERIFIED"
        );

        passed(7);
    }

    // ========================================
    // TEST 8: EXTERNAL TERMINAL CAPACITY
    // ========================================

    private static void testTerminalCapacity() {

        header("TEST 8: TERMINAL CAPACITY");

        FloorplanConfig config =
            createDefault();

        require(
            config.getLeftTerminalCapacity() == 24,
            "Incorrect left terminal capacity"
        );

        require(
            config.getRightTerminalCapacity() == 24,
            "Incorrect right terminal capacity"
        );

        require(
            config.getTopTerminalCapacity() == 29,
            "Incorrect top terminal capacity"
        );

        require(
            config.getBottomTerminalCapacity() == 29,
            "Incorrect bottom terminal capacity"
        );

        require(
            config.getTotalTerminalCapacity() == 106,
            "Incorrect total terminal capacity"
        );

        require(
            config.canFitInputOutputTerminals(11, 7),
            "ALU terminals should fit"
        );

        require(
            !config.canFitInputOutputTerminals(25, 7),
            "Excess input terminals not detected"
        );

        System.out.println(
            "Input terminals required: 11"
        );

        System.out.println(
            "Output terminals required: 7"
        );

        System.out.println(
            "Left edge capacity: 24"
        );

        System.out.println(
            "Right edge capacity: 24"
        );

        System.out.println(
            "ALU terminal capacity: SUFFICIENT"
        );

        passed(8);
    }

    // ========================================
    // TEST 9: IMMUTABILITY
    // ========================================

    private static void testImmutability() {

        header("TEST 9: IMMUTABILITY");

        FloorplanConfig original =
            createDefault();

        FloorplanConfig resized =
            original.withDieDimensions(80, 70);

        FloorplanConfig changedTarget =
            original.withTargetUtilization(50.0);

        require(
            original.getDieWidth() == 60,
            "Original configuration changed"
        );

        require(
            resized.getDieWidth() == 80,
            "New configuration incorrect"
        );

        require(
            original.getTargetUtilization() == 45.0,
            "Original utilization target changed"
        );

        require(
            changedTarget.getTargetUtilization()
                == 50.0,
            "New utilization target incorrect"
        );

        boolean protectedRows = false;

        try {

            original.getPlacementRows().clear();

        } catch (UnsupportedOperationException e) {

            protectedRows = true;
        }

        require(
            protectedRows,
            "Placement row list is mutable"
        );

        System.out.println(
            "Original configuration preserved"
        );

        System.out.println(
            "Independent configuration verified"
        );

        System.out.println(
            "Placement row list protected"
        );

        passed(9);
    }

    // ========================================
    // TEST 10: INPUT VALIDATION
    // ========================================

    private static void testInputValidation() {

        header("TEST 10: INPUT VALIDATION");

        expectIllegalArgument(
            () -> new FloorplanConfig(
                0, 50, 3, 1, 1, 3, 2, 45
            ),
            "Zero die width"
        );

        expectIllegalArgument(
            () -> new FloorplanConfig(
                60, 50, -1, 1, 1, 3, 2, 45
            ),
            "Negative margin"
        );

        expectIllegalArgument(
            () -> new FloorplanConfig(
                10, 10, 5, 1, 1, 3, 2, 45
            ),
            "Excessive margins"
        );

        expectIllegalArgument(
            () -> new FloorplanConfig(
                60, 50, 3, -1, 1, 3, 2, 45
            ),
            "Negative cell spacing"
        );

        expectIllegalArgument(
            () -> new FloorplanConfig(
                60, 50, 3, 1, -1, 3, 2, 45
            ),
            "Negative row spacing"
        );

        expectIllegalArgument(
            () -> new FloorplanConfig(
                60, 50, 3, 1, 1, 0, 2, 45
            ),
            "Zero row height"
        );

        expectIllegalArgument(
            () -> new FloorplanConfig(
                60, 50, 3, 1, 1, 45, 2, 45
            ),
            "Excessive row height"
        );

        expectIllegalArgument(
            () -> new FloorplanConfig(
                60, 50, 3, 1, 1, 3, 0, 45
            ),
            "Zero terminal spacing"
        );

        expectIllegalArgument(
            () -> createDefault()
                .withTargetUtilization(0),
            "Zero utilization target"
        );

        expectIllegalArgument(
            () -> createDefault()
                .withTargetUtilization(110),
            "Utilization above 100 percent"
        );

        expectIllegalArgument(
            () -> createDefault()
                .withTargetUtilization(Double.NaN),
            "Invalid numeric utilization"
        );

        expectIllegalArgument(
            () -> createDefault()
                .calculateCoreUtilization(-1),
            "Negative cell area"
        );

        passed(10);
    }

    // ========================================
    // TEST 11: REAL ALU INTEGRATION
    // ========================================

    private static void testRealAlu()
        throws IOException {

        header("TEST 11: REAL ALU INTEGRATION");

        YosysNetlistImporter importer =
            new YosysNetlistImporter();

        YosysDesign logicalDesign =
            importer.importNetlist(
                NETLIST_DIRECTORY.resolve(
                    "alu_4bit.json"
                ),
                "alu_4bit"
            );

        GateLibrary.PhysicalDesign physicalDesign =
            GateLibrary.convertDesign(
                logicalDesign
            );

        require(
            physicalDesign.getComponentCount()
                == 119,
            "Incorrect ALU physical cell count"
        );

        require(
            physicalDesign.getTotalCellArea()
                == 1017,
            "Incorrect ALU physical area"
        );

        require(
            physicalDesign.isFullyMapped(),
            "ALU contains unsupported gate types"
        );

        FloorplanConfig config =
            createDefault();

        int compatibleCells = 0;

        for (GateLibrary.PhysicalCell cell
                : physicalDesign.getPhysicalCells()) {

            require(
                config.canCellFitInRow(
                    cell.getWidth(),
                    cell.getHeight()
                ),
                "Cell incompatible with row: "
                + cell.instanceName()
            );

            compatibleCells++;
        }

        require(
            compatibleCells == 119,
            "Incorrect compatible cell count"
        );

        require(
            config.canFitInputOutputTerminals(
                logicalDesign.getInputBitCount(),
                logicalDesign.getOutputBitCount()
            ),
            "ALU external terminals cannot fit"
        );

        require(
            logicalDesign.getConnectedSignalCount()
                == 130,
            "Incorrect electrical net count"
        );

        require(
            logicalDesign.getTotalEndpointCount()
                == 375,
            "Incorrect endpoint count"
        );

        require(
            logicalDesign.validateDesign().isValid(),
            "Logical design validation failed"
        );

        System.out.println(
            "Module: "
            + logicalDesign.getModuleName()
        );

        System.out.println(
            "Physical components: "
            + physicalDesign.getComponentCount()
        );

        System.out.println(
            "Electrical nets: "
            + logicalDesign.getConnectedSignalCount()
        );

        System.out.println(
            "Total endpoints: "
            + logicalDesign.getTotalEndpointCount()
        );

        System.out.println(
            "Individually row-compatible cells: "
            + compatibleCells
        );

        System.out.println(
            "Input terminals: "
            + logicalDesign.getInputBitCount()
        );

        System.out.println(
            "Output terminals: "
            + logicalDesign.getOutputBitCount()
        );

        config.displayAreaAnalysis(
            physicalDesign.getTotalCellArea()
        );

        passed(11);
    }

    // ========================================
    // TEST 12: AUTOMATIC AREA-BASED SIZING
    // ========================================

    private static void testAutomaticSizing()
        throws IOException {

        header("TEST 12: AUTOMATIC CHIP SIZING");

        YosysNetlistImporter importer =
            new YosysNetlistImporter();

        YosysDesign logicalDesign =
            importer.importNetlist(
                NETLIST_DIRECTORY.resolve(
                    "alu_4bit.json"
                )
            );

        GateLibrary.PhysicalDesign physicalDesign =
            GateLibrary.convertDesign(
                logicalDesign
            );

        long requiredArea =
            estimateRequiredCoreArea(
                physicalDesign.getTotalCellArea(),
                45.0
            );

        require(
            requiredArea == 2260,
            "Incorrect required core area"
        );

        FloorplanConfig automatic =
            createAreaBasedSquareConfig(
                physicalDesign,
                3,
                1,
                1,
                3,
                2,
                45.0
            );

        require(
            automatic.getDieWidth() == 54,
            "Incorrect automatic die width"
        );

        require(
            automatic.getDieHeight() == 54,
            "Incorrect automatic die height"
        );

        require(
            automatic.getCoreArea() == 2304,
            "Incorrect automatic core area"
        );

        require(
            automatic.meetsTargetUtilization(
                physicalDesign.getTotalCellArea()
            ),
            "Automatic size exceeds target"
        );

        automatic.displaySummary();

        automatic.displayAreaAnalysis(
            physicalDesign.getTotalCellArea()
        );

        System.out.println(
            "Required core area: " + requiredArea
        );

        System.out.println(
            "Automatic square die: 54 x 54"
        );

        System.out.println(
            "Area-based sizing: VERIFIED"
        );

        System.out.println(
            "Packing feasibility: NOT TESTED"
        );

        passed(12);
    }

    // ========================================
    // TEST 13: ALL FIVE REAL DESIGNS
    // ========================================

    private static void testAllRealDesigns()
        throws IOException {

        header("TEST 13: ALL FIVE REAL DESIGNS");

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

        YosysNetlistImporter importer =
            new YosysNetlistImporter();

        int totalCells = 0;
        long totalArea = 0;

        System.out.printf(
            "%-23s %6s %8s %10s %10s%n",
            "Module",
            "Cells",
            "Area",
            "Die",
            "Core util."
        );

        for (int i = 0; i < modules.length; i++) {

            YosysDesign logicalDesign =
                importer.importNetlist(
                    NETLIST_DIRECTORY.resolve(
                        modules[i] + ".json"
                    ),
                    modules[i]
                );

            GateLibrary.PhysicalDesign physical =
                GateLibrary.convertDesign(
                    logicalDesign
                );

            require(
                physical.getComponentCount()
                    == expectedCells[i],
                "Incorrect component count: "
                + modules[i]
            );

            require(
                physical.getTotalCellArea()
                    == expectedAreas[i],
                "Incorrect area: " + modules[i]
            );

            FloorplanConfig config =
                createAreaBasedSquareConfig(
                    physical,
                    3,
                    1,
                    1,
                    3,
                    2,
                    45.0
                );

            require(
                config.meetsTargetUtilization(
                    physical.getTotalCellArea()
                ),
                "Utilization target exceeded"
            );

            for (GateLibrary.PhysicalCell cell
                    : physical.getPhysicalCells()) {

                require(
                    config.canCellFitInRow(
                        cell.getWidth(),
                        cell.getHeight()
                    ),
                    "Incompatible cell dimensions"
                );
            }

            totalCells +=
                physical.getComponentCount();

            totalArea +=
                physical.getTotalCellArea();

            System.out.printf(
                Locale.US,
                "%-23s %6d %8d %10s %9.2f%%%n",
                modules[i],
                physical.getComponentCount(),
                physical.getTotalCellArea(),
                config.getDieWidth()
                    + "x"
                    + config.getDieHeight(),
                config.calculateCoreUtilization(
                    physical.getTotalCellArea()
                )
            );
        }

        require(
            totalCells == 147,
            "Incorrect combined cell count"
        );

        require(
            totalArea == 1290,
            "Incorrect combined reference area"
        );

        System.out.println();

        System.out.println(
            "Real designs verified: 5"
        );

        System.out.println(
            "Physical cells verified: "
            + totalCells
        );

        System.out.println(
            "Combined reference area: "
            + totalArea
        );

        passed(13);
    }

    // ========================================
    // MAIN PROGRAM
    // ========================================

    public static void main(String[] args) {

        header(
            "SILICONROUTE V12 - FLOORPLAN CONFIG"
        );

        System.out.println(
            "Day 13 - Step 1"
        );

        System.out.println(
            "Educational VLSI floorplanning"
        );

        System.out.println(
            "Netlist directory: "
            + NETLIST_DIRECTORY
        );

        try {

            testDefaultConfig();
            testCoreGeometry();
            testAsymmetricMargins();
            testPlacementRows();
            testCellCapacity();
            testUtilization();
            testBoundaries();
            testTerminalCapacity();
            testImmutability();
            testInputValidation();
            testRealAlu();
            testAutomaticSizing();
            testAllRealDesigns();

            header("FINAL VERIFICATION REPORT");

            System.out.println(
                "Default configuration: PASSED"
            );

            System.out.println(
                "Die and core geometry: PASSED"
            );

            System.out.println(
                "Independent margins: PASSED"
            );

            System.out.println(
                "Placement row calculations: PASSED"
            );

            System.out.println(
                "Cell spacing and capacity: PASSED"
            );

            System.out.println(
                "Utilization calculations: PASSED"
            );

            System.out.println(
                "Boundary checking: PASSED"
            );

            System.out.println(
                "Terminal capacity: PASSED"
            );

            System.out.println(
                "Immutability: PASSED"
            );

            System.out.println(
                "Input validation: PASSED"
            );

            System.out.println(
                "Real ALU integration: PASSED"
            );

            System.out.println(
                "Automatic area-based sizing: PASSED"
            );

            System.out.println(
                "All five real designs: PASSED"
            );

            header(
                "ALL 13 FLOORPLAN CONFIG TESTS PASSED!"
            );

            System.out.println(
                "ALL 5 REAL DESIGNS CONFIGURED!"
            );

            System.out.println(
                "119 ALU CELLS ROW-COMPATIBLE!"
            );

            System.out.println(
                "DAY 13 - STEP 1 COMPLETE"
            );

            System.out.println(
                "FLOORPLAN CONFIGURATION ENGINE READY"
            );

            System.out.println(
                "========================================"
            );

        } catch (IOException | RuntimeException e) {

            header("FLOORPLAN CONFIG TEST FAILED");

            System.err.println(
                "Reason: " + e.getMessage()
            );

            e.printStackTrace();

            System.exit(1);
        }
    }
}