package com.siliconroute.eda;

import com.siliconroute.model.ChipComponent;

import java.io.IOException;
import java.nio.file.Path;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;

public final class GateLibrary {

    // ========================================
    // LIBRARY CONFIGURATION
    // ========================================

    public static final String LIBRARY_NAME =
        "SiliconRoute Educational Gate Library";

    public static final String LIBRARY_VERSION =
        "1.0";

    public static final String AREA_UNIT =
        "Abstract square layout units";

    private static final Path NETLIST_DIRECTORY =
        Path.of(
            System.getProperty("user.home"),
            "Documents",
            "SiliconRoute_EDA"
        );

    // Prevent unnecessary object creation.
    private GateLibrary() {
    }

    // ========================================
    // UNKNOWN GATE HANDLING POLICY
    // ========================================

    public enum UnknownGatePolicy {

        STRICT,

        ESTIMATE

    }

    // ========================================
    // PHYSICAL GATE SPECIFICATION
    // ========================================

    public record GateSpec(

        String type,

        String displayName,

        int width,

        int height,

        boolean estimated

    ) {

        public GateSpec {

            if (type == null || type.isBlank()) {

                throw new IllegalArgumentException(
                    "Gate type cannot be empty"
                );

            }

            if (displayName == null
                    || displayName.isBlank()) {

                throw new IllegalArgumentException(
                    "Display name cannot be empty"
                );

            }

            if (width <= 0 || height <= 0) {

                throw new IllegalArgumentException(
                    "Gate dimensions must be positive"
                );

            }

            // Prevent integer area overflow.
            Math.multiplyExact(width, height);

        }

        public int getArea() {

            return Math.multiplyExact(
                width,
                height
            );

        }

        public double getAspectRatio() {

            return (double) width / height;

        }

        public boolean isSquare() {

            return width == height;

        }

        public void displayDetails() {

            System.out.println(
                "Gate type: " + type
            );

            System.out.println(
                "Display name: " + displayName
            );

            System.out.println(
                "Width: " + width
            );

            System.out.println(
                "Height: " + height
            );

            System.out.println(
                "Area: " + getArea()
            );

            System.out.printf(
                Locale.US,
                "Aspect ratio: %.4f%n",
                getAspectRatio()
            );

            System.out.println(
                "Estimated placeholder: " + estimated
            );

        }

    }

    // ========================================
    // INITIAL GATE LIBRARY
    // ========================================

    private static final Map<String, GateSpec>
        LIBRARY = createLibrary();

    private static Map<String, GateSpec>
        createLibrary() {

        Map<String, GateSpec> library =
            new LinkedHashMap<>();

        register(
            library,
            "$_ANDNOT_",
            "ANDNOT",
            4,
            3
        );

        register(
            library,
            "$_AND_",
            "AND",
            3,
            3
        );

        register(
            library,
            "$_NAND_",
            "NAND",
            3,
            2
        );

        register(
            library,
            "$_NOR_",
            "NOR",
            3,
            2
        );

        register(
            library,
            "$_ORNOT_",
            "ORNOT",
            4,
            3
        );

        register(
            library,
            "$_OR_",
            "OR",
            3,
            3
        );

        register(
            library,
            "$_XNOR_",
            "XNOR",
            5,
            3
        );

        register(
            library,
            "$_XOR_",
            "XOR",
            5,
            3
        );

        return Collections.unmodifiableMap(
            library
        );

    }

    // ========================================
    // REGISTER A SUPPORTED GATE
    // ========================================

    private static void register(

        Map<String, GateSpec> library,

        String type,

        String displayName,

        int width,

        int height

    ) {

        GateSpec specification =
            new GateSpec(

                type,

                displayName,

                width,

                height,

                false

            );

        if (library.putIfAbsent(
                type,
                specification
            ) != null) {

            throw new IllegalStateException(
                "Duplicate gate type: " + type
            );

        }

    }

    // ========================================
    // LIBRARY ACCESS METHODS
    // ========================================

    public static Map<String, GateSpec>
        getLibrary() {

        return LIBRARY;

    }

    public static int getSupportedGateCount() {

        return LIBRARY.size();

    }

    public static boolean isSupported(

        String type

    ) {

        return type != null
            && LIBRARY.containsKey(type);

    }

    // ========================================
    // DEFAULT STRICT LOOKUP
    // ========================================

    public static GateSpec getGateSpec(

        String type

    ) {

        return getGateSpec(

            type,

            UnknownGatePolicy.STRICT

        );

    }

    // ========================================
    // LOOKUP WITH UNKNOWN GATE POLICY
    // ========================================

    public static GateSpec getGateSpec(

        String type,

        UnknownGatePolicy policy

    ) {

        Objects.requireNonNull(
            policy,
            "Unknown gate policy cannot be null"
        );

        if (type == null || type.isBlank()) {

            throw new IllegalArgumentException(
                "Gate type cannot be empty"
            );

        }

        if (type.equals("$scopeinfo")) {

            throw new IllegalArgumentException(
                "Metadata has no physical footprint"
            );

        }

        GateSpec specification =
            LIBRARY.get(type);

        if (specification != null) {

            return specification;

        }

        if (policy == UnknownGatePolicy.STRICT) {

            throw new IllegalArgumentException(

                "Unsupported gate type: "

                + type

            );

        }

        // Educational placeholder only.
        return new GateSpec(

            type,

            "UNKNOWN",

            4,

            4,

            true

        );

    }

    // ========================================
    // CONVERT ONE LOGICAL CELL
    // ========================================

    public static ChipComponent
        toPhysicalComponent(

            YosysCell cell

        ) {

        return toPhysicalComponent(

            cell,

            UnknownGatePolicy.STRICT

        );

    }

    public static ChipComponent
        toPhysicalComponent(

            YosysCell cell,

            UnknownGatePolicy policy

        ) {

        Objects.requireNonNull(
            cell,
            "YosysCell cannot be null"
        );

        if (cell.isMetadata()) {

            throw new IllegalArgumentException(

                "Cannot convert metadata cell: "

                + cell.getName()

            );

        }

        GateSpec specification =
            getGateSpec(

                cell.getType(),

                policy

            );

        return createPhysicalComponent(

            cell.getName(),

            specification

        );

    }

    // ========================================
    // CREATE EXISTING CHIP COMPONENT
    // ========================================

    private static ChipComponent
        createPhysicalComponent(

            String name,

            GateSpec specification

        ) {

        // Initial coordinates are placeholders.
        // Actual placement happens later.

        return new ChipComponent(

            name,

            specification.width(),

            specification.height(),

            0,

            0

        );

    }

    // ========================================
    // IMMUTABLE PHYSICAL CELL DESCRIPTION
    // ========================================

    public record PhysicalCell(

        String instanceName,

        GateSpec specification

    ) {

        public PhysicalCell {

            if (instanceName == null
                    || instanceName.isBlank()) {

                throw new IllegalArgumentException(
                    "Instance name cannot be empty"
                );

            }

            Objects.requireNonNull(
                specification,
                "Gate specification cannot be null"
            );

        }

        public String getGateType() {

            return specification.type();

        }

        public int getWidth() {

            return specification.width();

        }

        public int getHeight() {

            return specification.height();

        }

        public int getArea() {

            return specification.getArea();

        }

        public boolean isEstimated() {

            return specification.estimated();

        }

        public ChipComponent toChipComponent() {

            return createPhysicalComponent(

                instanceName,

                specification

            );

        }

    }

    // ========================================
    // COMPLETE PHYSICAL DESIGN RESULT
    // ========================================

    public static final class PhysicalDesign {

        private final String moduleName;

        private final List<PhysicalCell>
            physicalCells;

        private final int metadataCount;

        private final long totalCellArea;

        private final Map<String, Integer>
            gateDistribution;

        private final Map<String, Long>
            areaDistribution;

        private final Map<String, Integer>
            unsupportedGateDistribution;

        private PhysicalDesign(

            String moduleName,

            List<PhysicalCell> physicalCells,

            int metadataCount

        ) {

            this.moduleName = moduleName;

            this.physicalCells =
                List.copyOf(physicalCells);

            this.metadataCount = metadataCount;

            Map<String, Integer> gateCounts =
                new TreeMap<>();

            Map<String, Long> areaCounts =
                new TreeMap<>();

            Map<String, Integer> unknownCounts =
                new TreeMap<>();

            long area = 0;

            for (PhysicalCell cell
                    : this.physicalCells) {

                String type =
                    cell.getGateType();

                int cellArea =
                    cell.getArea();

                area = Math.addExact(
                    area,
                    cellArea
                );

                gateCounts.merge(

                    type,

                    1,

                    Integer::sum

                );

                areaCounts.merge(

                    type,

                    (long) cellArea,

                    Math::addExact

                );

                if (cell.isEstimated()) {

                    unknownCounts.merge(

                        type,

                        1,

                        Integer::sum

                    );

                }

            }

            this.totalCellArea = area;

            this.gateDistribution =
                Collections.unmodifiableMap(
                    gateCounts
                );

            this.areaDistribution =
                Collections.unmodifiableMap(
                    areaCounts
                );

            this.unsupportedGateDistribution =
                Collections.unmodifiableMap(
                    unknownCounts
                );

        }

        public String getModuleName() {

            return moduleName;

        }

        public List<PhysicalCell>
            getPhysicalCells() {

            return physicalCells;

        }

        public int getComponentCount() {

            return physicalCells.size();

        }

        public int getMetadataCount() {

            return metadataCount;

        }

        public long getTotalCellArea() {

            return totalCellArea;

        }

        public Map<String, Integer>
            getGateDistribution() {

            return gateDistribution;

        }

        public Map<String, Long>
            getAreaDistribution() {

            return areaDistribution;

        }

        public Map<String, Integer>
            getUnsupportedGateDistribution() {

            return unsupportedGateDistribution;

        }

        public int getEstimatedCellCount() {

            int total = 0;

            for (int count
                    : unsupportedGateDistribution
                        .values()) {

                total += count;

            }

            return total;

        }

        public int getMappedCellCount() {

            return getComponentCount()

                - getEstimatedCellCount();

        }

        public boolean isFullyMapped() {

            return unsupportedGateDistribution
                .isEmpty();

        }

        public double getMappingCoverage() {

            if (getComponentCount() == 0) {

                return 100.0;

            }

            return 100.0

                * getMappedCellCount()

                / getComponentCount();

        }

        public double getAverageCellArea() {

            if (physicalCells.isEmpty()) {

                return 0.0;

            }

            return (double) totalCellArea

                / physicalCells.size();

        }

        public int getMaximumCellWidth() {

            int maximum = 0;

            for (PhysicalCell cell
                    : physicalCells) {

                maximum = Math.max(

                    maximum,

                    cell.getWidth()

                );

            }

            return maximum;

        }

        public int getMaximumCellHeight() {

            int maximum = 0;

            for (PhysicalCell cell
                    : physicalCells) {

                maximum = Math.max(

                    maximum,

                    cell.getHeight()

                );

            }

            return maximum;

        }

        // Create a fresh mutable list for
        // the existing placement engine.

        public ArrayList<ChipComponent>
            createComponents() {

            ArrayList<ChipComponent> components =
                new ArrayList<>();

            for (PhysicalCell cell
                    : physicalCells) {

                components.add(

                    cell.toChipComponent()

                );

            }

            return components;

        }

        public void displaySummary() {

            header("PHYSICAL DESIGN SUMMARY");

            System.out.println(

                "Module: " + moduleName

            );

            System.out.println(

                "Physical components: "

                + getComponentCount()

            );

            System.out.println(

                "Metadata excluded: "

                + metadataCount

            );

            System.out.println(

                "Mapped cells: "

                + getMappedCellCount()

            );

            System.out.println(

                "Estimated cells: "

                + getEstimatedCellCount()

            );

            System.out.printf(

                Locale.US,

                "Mapping coverage: %.2f%%%n",

                getMappingCoverage()

            );

            System.out.println(

                "Total cell area: "

                + totalCellArea

            );

            System.out.printf(

                Locale.US,

                "Average cell area: %.4f%n",

                getAverageCellArea()

            );

            System.out.println(

                "Maximum cell width: "

                + getMaximumCellWidth()

            );

            System.out.println(

                "Maximum cell height: "

                + getMaximumCellHeight()

            );

            System.out.println(

                "Area unit: " + AREA_UNIT

            );

            System.out.println();

            System.out.println(

                "GATE AREA DISTRIBUTION"

            );

            System.out.printf(

                "%-15s %8s %10s %12s%n",

                "Gate type",

                "Count",

                "Unit area",

                "Total area"

            );

            for (var entry
                    : gateDistribution.entrySet()) {

                String type = entry.getKey();

                int count = entry.getValue();

                long area =
                    areaDistribution.get(type);

                System.out.printf(

                    "%-15s %8d %10d %12d%n",

                    type,

                    count,

                    area / count,

                    area

                );

            }

            if (!isFullyMapped()) {

                System.out.println();

                System.out.println(

                    "WARNING: Placeholder footprints used"

                );

                System.out.println(

                    "Unsupported types: "

                    + unsupportedGateDistribution

                );

            }

            System.out.println();

            System.out.println(

                "Physical mapping status: "

                + (isFullyMapped()

                    ? "FULLY MAPPED"

                    : "PARTIALLY ESTIMATED")

            );

            System.out.println(

                "Placement status: NOT PLACED"

            );

        }

    }

    // ========================================
    // CONVERT COMPLETE HARDWARE DESIGN
    // ========================================

    public static PhysicalDesign convertDesign(

        YosysDesign design

    ) {

        return convertDesign(

            design,

            UnknownGatePolicy.STRICT

        );

    }

    public static PhysicalDesign convertDesign(

        YosysDesign design,

        UnknownGatePolicy policy

    ) {

        Objects.requireNonNull(

            design,

            "YosysDesign cannot be null"

        );

        Objects.requireNonNull(

            policy,

            "Unknown gate policy cannot be null"

        );

        List<PhysicalCell> physicalCells =
            new ArrayList<>();

        for (YosysCell cell
                : design.getCells().values()) {

            if (cell.isMetadata()) {

                continue;

            }

            GateSpec specification =
                getGateSpec(

                    cell.getType(),

                    policy

                );

            physicalCells.add(

                new PhysicalCell(

                    cell.getName(),

                    specification

                )

            );

        }

        return new PhysicalDesign(

            design.getModuleName(),

            physicalCells,

            design.getMetadataCellCount()

        );

    }

    // ========================================
    // CHIP AREA ESTIMATE MODEL
    // ========================================

    public record AreaEstimate(

        int chipWidth,

        int chipHeight,

        long occupiedArea,

        boolean containsEstimatedCells

    ) {

        public AreaEstimate {

            if (chipWidth <= 0
                    || chipHeight <= 0) {

                throw new IllegalArgumentException(

                    "Chip dimensions must be positive"

                );

            }

            if (occupiedArea < 0) {

                throw new IllegalArgumentException(

                    "Occupied area cannot be negative"

                );

            }

        }

        public long getChipArea() {

            return (long) chipWidth * chipHeight;

        }

        public long getFreeArea() {

            return getChipArea() - occupiedArea;

        }

        public double getUtilization() {

            return 100.0

                * occupiedArea

                / getChipArea();

        }

        public double getAspectRatio() {

            return (double) chipWidth

                / chipHeight;

        }

        public boolean hasSufficientArea() {

            return occupiedArea <= getChipArea();

        }

        public void displaySummary() {

            header("CHIP AREA ESTIMATE");

            System.out.println(

                "Chip dimensions: "

                + chipWidth

                + " x "

                + chipHeight

            );

            System.out.println(

                "Total chip area: "

                + getChipArea()

            );

            System.out.println(

                "Occupied cell area: "

                + occupiedArea

            );

            System.out.println(

                "Remaining area: "

                + getFreeArea()

            );

            System.out.printf(

                Locale.US,

                "Utilization: %.2f%%%n",

                getUtilization()

            );

            System.out.printf(

                Locale.US,

                "Chip aspect ratio: %.4f%n",

                getAspectRatio()

            );

            System.out.println(

                "Area capacity: "

                + (hasSufficientArea()

                    ? "SUFFICIENT"

                    : "INSUFFICIENT")

            );

            System.out.println(

                "Contains placeholder cells: "

                + containsEstimatedCells

            );

            System.out.println(

                "Placement feasibility: NOT TESTED"

            );

            System.out.println(

                "Routing feasibility: NOT TESTED"

            );

        }

    }

    // ========================================
    // ESTIMATE CHIP AREA AND UTILIZATION
    // ========================================

    public static AreaEstimate estimateArea(

        PhysicalDesign design,

        int chipWidth,

        int chipHeight

    ) {

        Objects.requireNonNull(

            design,

            "Physical design cannot be null"

        );

        return new AreaEstimate(

            chipWidth,

            chipHeight,

            design.getTotalCellArea(),

            !design.isFullyMapped()

        );

    }

    // ========================================
    // ESTIMATE MINIMUM AREA FOR TARGET
    // UTILIZATION
    // ========================================

    public static long estimateRequiredChipArea(

        long totalCellArea,

        double targetUtilization

    ) {

        if (totalCellArea < 0) {

            throw new IllegalArgumentException(

                "Cell area cannot be negative"

            );

        }

        if (!Double.isFinite(targetUtilization)

                || targetUtilization <= 0

                || targetUtilization > 100) {

            throw new IllegalArgumentException(

                "Target utilization must be > 0 and <= 100"

            );

        }

        double requiredArea =

            totalCellArea

            / (targetUtilization / 100.0);

        if (!Double.isFinite(requiredArea)

                || requiredArea >= Long.MAX_VALUE) {

            throw new ArithmeticException(

                "Required chip area is too large"

            );

        }

        return (long) Math.ceil(requiredArea);

    }

    // ========================================
    // SUGGEST A SQUARE CHIP SIZE
    // ========================================

    public static int suggestSquareChipSide(

        PhysicalDesign design,

        double targetUtilization

    ) {

        Objects.requireNonNull(

            design,

            "Physical design cannot be null"

        );

        long requiredArea =
            estimateRequiredChipArea(

                design.getTotalCellArea(),

                targetUtilization

            );

        long side = (long) Math.ceil(

            Math.sqrt(requiredArea)

        );

        // Ensure that the largest individual
        // cell can fit within the suggested chip.

        side = Math.max(

            side,

            design.getMaximumCellWidth()

        );

        side = Math.max(

            side,

            design.getMaximumCellHeight()

        );

        side = Math.max(1, side);

        return Math.toIntExact(side);

    }

    // ========================================
    // DISPLAY COMPLETE GATE LIBRARY
    // ========================================

    public static void displayLibrary() {

        header(LIBRARY_NAME);

        System.out.println(

            "Version: " + LIBRARY_VERSION

        );

        System.out.println(

            "Supported gate types: "

            + getSupportedGateCount()

        );

        System.out.println(

            "Units: " + AREA_UNIT

        );

        System.out.println();

        System.out.printf(

            "%-15s %7s %7s %7s %10s%n",

            "Gate type",

            "Width",

            "Height",

            "Area",

            "Ratio"

        );

        for (GateSpec specification
                : LIBRARY.values()) {

            System.out.printf(

                Locale.US,

                "%-15s %7d %7d %7d %10.4f%n",

                specification.type(),

                specification.width(),

                specification.height(),

                specification.getArea(),

                specification.getAspectRatio()

            );

        }

    }

    // ========================================
    // TESTING HELPERS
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

    private static void passed(int testNumber) {

        System.out.println();

        System.out.println(

            "TEST " + testNumber + " PASSED"

        );

    }

    // ========================================
    // TEST 1: LIBRARY INITIALIZATION
    // ========================================

    private static void testLibrary() {

        header("TEST 1: LIBRARY INITIALIZATION");

        require(

            getSupportedGateCount() == 8,

            "Expected eight gate types"

        );

        require(

            isSupported("$_NAND_"),

            "NAND must be supported"

        );

        require(

            !isSupported("$_MUX_"),

            "MUX is not in initial library"

        );

        displayLibrary();

        passed(1);

    }

    // ========================================
    // TEST 2: AREA AND ASPECT RATIO
    // ========================================

    private static void testDimensions() {

        header("TEST 2: DIMENSIONS AND AREA");

        GateSpec nand =
            getGateSpec("$_NAND_");

        GateSpec and =
            getGateSpec("$_AND_");

        GateSpec xor =
            getGateSpec("$_XOR_");

        require(

            nand.getArea() == 6,

            "NAND area must be six"

        );

        require(

            and.getArea() == 9,

            "AND area must be nine"

        );

        require(

            xor.getArea() == 15,

            "XOR area must be fifteen"

        );

        require(

            Math.abs(

                nand.getAspectRatio() - 1.5

            ) < 0.000001,

            "Incorrect NAND aspect ratio"

        );

        require(

            and.isSquare(),

            "AND must be square"

        );

        require(

            !nand.isSquare(),

            "NAND must not be square"

        );

        nand.displayDetails();

        passed(2);

    }

    // ========================================
    // TEST 3: SINGLE CELL CONVERSION
    // ========================================

    private static void testCellConversion() {

        header("TEST 3: LOGICAL TO PHYSICAL CELL");

        YosysCell logicalCell =
            new YosysCell(

                "NAND_TEST_1",

                "$_NAND_",

                Map.of(

                    "A", "input",

                    "B", "input",

                    "Y", "output"

                ),

                Map.of(

                    "A",

                    List.of(

                        YosysCell.BitRef.signal(20)

                    ),

                    "B",

                    List.of(

                        YosysCell.BitRef.signal(21)

                    ),

                    "Y",

                    List.of(

                        YosysCell.BitRef.signal(22)

                    )

                )

            );

        ChipComponent physicalCell =
            toPhysicalComponent(logicalCell);

        require(

            physicalCell.getName().equals(

                logicalCell.getName()

            ),

            "Instance name was not preserved"

        );

        require(

            physicalCell.getWidth() == 3,

            "Incorrect physical width"

        );

        require(

            physicalCell.getHeight() == 2,

            "Incorrect physical height"

        );

        require(

            physicalCell.calculateArea() == 6,

            "Incorrect physical area"

        );

        require(

            logicalCell.getSignalIds().size() == 3,

            "Logical connections were modified"

        );

        System.out.println(

            "Original logical cell: "

            + logicalCell.getName()

        );

        System.out.println(

            "Physical component: "

            + physicalCell.getName()

        );

        System.out.println(

            "Dimensions: "

            + physicalCell.getWidth()

            + " x "

            + physicalCell.getHeight()

        );

        System.out.println(

            "Physical area: "

            + physicalCell.calculateArea()

        );

        System.out.println(

            "Logical connectivity preserved"

        );

        passed(3);

    }

    // ========================================
    // TEST 4: STRICT UNKNOWN GATE HANDLING
    // ========================================

    private static void testStrictPolicy() {

        header("TEST 4: STRICT UNKNOWN GATES");

        expectIllegalArgument(

            () -> getGateSpec("$_MUX_"),

            "Unsupported MUX"

        );

        expectIllegalArgument(

            () -> getGateSpec("$_DFF_P_"),

            "Unsupported flip-flop"

        );

        expectIllegalArgument(

            () -> getGateSpec(""),

            "Empty gate type"

        );

        passed(4);

    }

    // ========================================
    // TEST 5: ESTIMATED UNKNOWN GATES
    // ========================================

    private static void testEstimatePolicy() {

        header("TEST 5: ESTIMATED UNKNOWN GATES");

        GateSpec mux =
            getGateSpec(

                "$_MUX_",

                UnknownGatePolicy.ESTIMATE

            );

        require(

            mux.estimated(),

            "Unknown gate must be marked estimated"

        );

        require(

            mux.getArea() == 16,

            "Incorrect placeholder area"

        );

        require(

            !isSupported("$_MUX_"),

            "Placeholder must not modify library"

        );

        PhysicalDesign estimatedDesign =
            new PhysicalDesign(

                "unknown_gate_test",

                List.of(

                    new PhysicalCell(

                        "MUX_TEST_1",

                        mux

                    )

                ),

                0

            );

        require(

            !estimatedDesign.isFullyMapped(),

            "Unknown gate must affect mapping status"

        );

        require(

            estimatedDesign.getEstimatedCellCount()
                == 1,

            "Expected one estimated cell"

        );

        require(

            estimatedDesign.getMappingCoverage()
                == 0.0,

            "Incorrect mapping coverage"

        );

        require(

            estimateArea(

                estimatedDesign,

                10,

                10

            ).containsEstimatedCells(),

            "Estimate warning was not preserved"

        );

        mux.displayDetails();

        estimatedDesign.displaySummary();

        passed(5);

    }

    // ========================================
    // TEST 6: METADATA EXCLUSION
    // ========================================

    private static void testMetadata() {

        header("TEST 6: METADATA EXCLUSION");

        YosysCell metadata =
            new YosysCell(

                "scope_test",

                "$scopeinfo",

                Map.of(),

                Map.of()

            );

        require(

            metadata.isMetadata(),

            "Expected metadata object"

        );

        expectIllegalArgument(

            () -> toPhysicalComponent(metadata),

            "Metadata physical conversion"

        );

        expectIllegalArgument(

            () -> getGateSpec(

                "$scopeinfo",

                UnknownGatePolicy.ESTIMATE

            ),

            "Metadata placeholder conversion"

        );

        passed(6);

    }

    // ========================================
    // TEST 7: AREA ESTIMATION
    // ========================================

    private static void testAreaEstimation() {

        header("TEST 7: CHIP AREA ESTIMATION");

        AreaEstimate estimate =
            new AreaEstimate(

                60,

                50,

                1017,

                false

            );

        require(

            estimate.getChipArea() == 3000,

            "Incorrect chip area"

        );

        require(

            estimate.getFreeArea() == 1983,

            "Incorrect remaining area"

        );

        require(

            Math.abs(

                estimate.getUtilization() - 33.9

            ) < 0.000001,

            "Incorrect utilization"

        );

        require(

            estimate.hasSufficientArea(),

            "Expected sufficient area"

        );

        AreaEstimate small =
            new AreaEstimate(

                20,

                20,

                1017,

                false

            );

        require(

            !small.hasSufficientArea(),

            "Small chip should be insufficient"

        );

        require(

            estimateRequiredChipArea(

                1017,

                40.0

            ) == 2543,

            "Incorrect target utilization area"

        );

        estimate.displaySummary();

        passed(7);

    }

    // ========================================
    // TEST 8: INPUT VALIDATION
    // ========================================

    private static void testValidation() {

        header("TEST 8: INPUT VALIDATION");

        expectIllegalArgument(

            () -> new GateSpec(

                "$_TEST_",

                "TEST",

                0,

                3,

                false

            ),

            "Zero gate width"

        );

        expectIllegalArgument(

            () -> new GateSpec(

                "$_TEST_",

                "TEST",

                3,

                -1,

                false

            ),

            "Negative gate height"

        );

        expectIllegalArgument(

            () -> new AreaEstimate(

                0,

                50,

                100,

                false

            ),

            "Zero chip width"

        );

        expectIllegalArgument(

            () -> estimateRequiredChipArea(

                1017,

                0

            ),

            "Zero target utilization"

        );

        expectIllegalArgument(

            () -> estimateRequiredChipArea(

                1017,

                110

            ),

            "Target utilization above 100 percent"

        );

        expectIllegalArgument(

            () -> estimateRequiredChipArea(

                1017,

                Double.NaN

            ),

            "Invalid numeric utilization"

        );

        passed(8);

    }

    // ========================================
    // TEST 9: ENCAPSULATION
    // ========================================

    private static void testEncapsulation() {

        header("TEST 9: ENCAPSULATION");

        boolean libraryProtected = false;

        try {

            getLibrary().clear();

        } catch (UnsupportedOperationException e) {

            libraryProtected = true;

        }

        require(

            libraryProtected,

            "Library must be immutable"

        );

        require(

            getSupportedGateCount() == 8,

            "Library was modified"

        );

        PhysicalDesign design =
            new PhysicalDesign(

                "encapsulation_test",

                List.of(

                    new PhysicalCell(

                        "AND_TEST",

                        getGateSpec("$_AND_")

                    )

                ),

                0

            );

        boolean cellsProtected = false;

        try {

            design.getPhysicalCells().clear();

        } catch (UnsupportedOperationException e) {

            cellsProtected = true;

        }

        require(

            cellsProtected,

            "Physical cell list must be protected"

        );

        ArrayList<ChipComponent> first =
            design.createComponents();

        ArrayList<ChipComponent> second =
            design.createComponents();

        require(

            first.get(0) != second.get(0),

            "Expected independent component objects"

        );

        first.clear();

        require(

            second.size() == 1,

            "Second component list was modified"

        );

        require(

            design.getComponentCount() == 1,

            "Original physical design was modified"

        );

        require(

            design.getTotalCellArea() == 9,

            "Original area was modified"

        );

        System.out.println(

            "Library map protected"

        );

        System.out.println(

            "Physical cell list protected"

        );

        System.out.println(

            "Independent component lists verified"

        );

        passed(9);

    }

    // ========================================
    // REAL HARDWARE REFERENCE DATA
    // ========================================

    private record DesignReference(

        String module,

        int logicCells,

        int metadataCells,

        long area

    ) {}

    private static final List<DesignReference>
        DESIGN_REFERENCES = List.of(

            new DesignReference(

                "simple_and",

                1,

                0,

                9

            ),

            new DesignReference(

                "half_adder",

                2,

                0,

                24

            ),

            new DesignReference(

                "full_adder",

                5,

                0,

                48

            ),

            new DesignReference(

                "ripple_carry_adder",

                20,

                4,

                192

            ),

            new DesignReference(

                "alu_4bit",

                119,

                0,

                1017

            )

        );

    // ========================================
    // TEST 10: ALL FIVE REAL HARDWARE DESIGNS
    // ========================================

    private static List<PhysicalDesign>
        testRealDesigns() throws IOException {

        header("TEST 10: REAL HARDWARE CONVERSION");

        YosysNetlistImporter importer =
            new YosysNetlistImporter();

        List<PhysicalDesign> results =
            new ArrayList<>();

        for (DesignReference reference
                : DESIGN_REFERENCES) {

            Path file =
                NETLIST_DIRECTORY.resolve(

                    reference.module() + ".json"

                );

            YosysDesign logicalDesign =
                importer.importNetlist(

                    file,

                    reference.module()

                );

            int originalCellCount =
                logicalDesign.getCellCount();

            int originalSignalCount =
                logicalDesign.getConnectedSignalCount();

            int originalEndpointCount =
                logicalDesign.getTotalEndpointCount();

            PhysicalDesign physicalDesign =
                convertDesign(logicalDesign);

            require(

                physicalDesign.getComponentCount()

                    == reference.logicCells(),

                "Incorrect physical component count"

            );

            require(

                physicalDesign.getMetadataCount()

                    == reference.metadataCells(),

                "Incorrect metadata count"

            );

            require(

                physicalDesign.getTotalCellArea()

                    == reference.area(),

                "Incorrect total cell area for "

                    + reference.module()

            );

            require(

                physicalDesign.isFullyMapped(),

                "Expected complete gate mapping"

            );

            require(

                physicalDesign.getGateDistribution()

                    .equals(

                        logicalDesign.getGateDistribution()

                    ),

                "Gate distribution changed"

            );

            ArrayList<ChipComponent> components =
                physicalDesign.createComponents();

            long actualArea = 0;

            for (ChipComponent component
                    : components) {

                actualArea +=
                    component.calculateArea();

                YosysCell original =
                    logicalDesign.getCells().get(

                        component.getName()

                    );

                require(

                    original != null,

                    "Physical instance name not found"

                );

                GateSpec specification =
                    getGateSpec(original.getType());

                require(

                    component.getWidth()

                        == specification.width(),

                    "Incorrect component width"

                );

                require(

                    component.getHeight()

                        == specification.height(),

                    "Incorrect component height"

                );

            }

            require(

                actualArea

                    == physicalDesign.getTotalCellArea(),

                "Physical component area mismatch"

            );

            require(

                logicalDesign.getCellCount()

                    == originalCellCount,

                "Logical cell count changed"

            );

            require(

                logicalDesign.getConnectedSignalCount()

                    == originalSignalCount,

                "Logical signal count changed"

            );

            require(

                logicalDesign.getTotalEndpointCount()

                    == originalEndpointCount,

                "Logical endpoint count changed"

            );

            require(

                logicalDesign.validateDesign().isValid(),

                "Logical design validation failed"

            );

            physicalDesign.displaySummary();

            System.out.println();

            System.out.println(

                "Physical component area: VERIFIED"

            );

            System.out.println(

                "Instance identity: VERIFIED"

            );

            System.out.println(

                "Logical connectivity counts: PRESERVED"

            );

            System.out.println(

                reference.module()

                + " : CONVERSION PASSED"

            );

            results.add(physicalDesign);

        }

        require(

            results.size() == 5,

            "Expected five converted designs"

        );

        passed(10);

        return results;

    }

    // ========================================
    // TEST 11: REAL ALU PHYSICAL VERIFICATION
    // ========================================

    private static void testAluPhysicalDesign(

        PhysicalDesign alu

    ) {

        header("TEST 11: REAL ALU PHYSICAL DESIGN");

        Map<String, Long> expectedAreas =
            Map.of(

                "$_ANDNOT_", 132L,

                "$_AND_", 288L,

                "$_NAND_", 270L,

                "$_NOR_", 24L,

                "$_ORNOT_", 96L,

                "$_OR_", 117L,

                "$_XNOR_", 45L,

                "$_XOR_", 45L

            );

        require(

            alu.getComponentCount() == 119,

            "Expected 119 ALU components"

        );

        require(

            alu.getTotalCellArea() == 1017,

            "Expected ALU area of 1017"

        );

        require(

            alu.getAreaDistribution()
                .equals(expectedAreas),

            "Incorrect ALU area distribution"

        );

        require(

            alu.getMaximumCellWidth() == 5,

            "Incorrect maximum ALU cell width"

        );

        require(

            alu.getMaximumCellHeight() == 3,

            "Incorrect maximum ALU cell height"

        );

        require(

            alu.getMappingCoverage() == 100.0,

            "Expected complete ALU mapping"

        );

        AreaEstimate estimate =
            estimateArea(

                alu,

                60,

                50

            );

        estimate.displaySummary();

        System.out.println();

        System.out.println(

            "TARGET UTILIZATION ESTIMATES"

        );

        double[] targets = {

            30.0,

            40.0,

            50.0,

            60.0,

            70.0

        };

        System.out.printf(

            "%-12s %-15s %-15s %-15s%n",

            "Target",

            "Required area",

            "Square chip",

            "Actual util."

        );

        for (double target : targets) {

            long requiredArea =
                estimateRequiredChipArea(

                    alu.getTotalCellArea(),

                    target

                );

            int side =
                suggestSquareChipSide(

                    alu,

                    target

                );

            AreaEstimate square =
                estimateArea(

                    alu,

                    side,

                    side

                );

            require(

                square.getUtilization()

                    <= target + 0.000001,

                "Suggested chip exceeds target"

            );

            System.out.printf(

                Locale.US,

                "%-11.1f%% %-15d %-15s %-14.2f%%%n",

                target,

                requiredArea,

                side + " x " + side,

                square.getUtilization()

            );

        }

        require(

            suggestSquareChipSide(

                alu,

                40.0

            ) == 51,

            "Incorrect 40 percent square chip size"

        );

        System.out.println();

        System.out.println(

            "119 physical components: VERIFIED"

        );

        System.out.println(

            "1017 total cell area: VERIFIED"

        );

        System.out.println(

            "All eight gate area totals: VERIFIED"

        );

        System.out.println(

            "Automatic area estimation: VERIFIED"

        );

        passed(11);

    }

    // ========================================
    // FINAL HARDWARE COMPARISON
    // ========================================

    private static void displayComparison(

        List<PhysicalDesign> designs

    ) {

        header("FINAL PHYSICAL DESIGN COMPARISON");

        System.out.printf(

            "%-23s %8s %10s %12s%n",

            "Module",

            "Cells",

            "Cell area",

            "Coverage"

        );

        long combinedArea = 0;

        int combinedCells = 0;

        for (PhysicalDesign design : designs) {

            System.out.printf(

                Locale.US,

                "%-23s %8d %10d %11.2f%%%n",

                design.getModuleName(),

                design.getComponentCount(),

                design.getTotalCellArea(),

                design.getMappingCoverage()

            );

            combinedArea +=
                design.getTotalCellArea();

            combinedCells +=
                design.getComponentCount();

        }

        System.out.println();

        System.out.println(

            "Total physical components: "

            + combinedCells

        );

        System.out.println(

            "Combined reference cell area: "

            + combinedArea

        );

        require(

            combinedCells == 147,

            "Incorrect combined component count"

        );

        require(

            combinedArea == 1290,

            "Incorrect combined reference area"

        );

    }

    // ========================================
    // MAIN PROGRAM
    // ========================================

    public static void main(String[] args) {

        header(

            "SILICONROUTE V12 - PHYSICAL GATE LIBRARY"

        );

        System.out.println(

            "Educational physical abstraction"

        );

        System.out.println(

            "Netlist directory: "

            + NETLIST_DIRECTORY

        );

        try {

            testLibrary();

            testDimensions();

            testCellConversion();

            testStrictPolicy();

            testEstimatePolicy();

            testMetadata();

            testAreaEstimation();

            testValidation();

            testEncapsulation();

            List<PhysicalDesign> designs =
                testRealDesigns();

            PhysicalDesign alu =
                designs.stream()

                    .filter(

                        design ->

                            design.getModuleName()

                                .equals("alu_4bit")

                    )

                    .findFirst()

                    .orElseThrow();

            testAluPhysicalDesign(alu);

            displayComparison(designs);

            header("FINAL VERIFICATION REPORT");

            System.out.println(

                "Gate library initialization: PASSED"

            );

            System.out.println(

                "Gate dimensions and area: PASSED"

            );

            System.out.println(

                "Logical to physical conversion: PASSED"

            );

            System.out.println(

                "Unknown gate handling: PASSED"

            );

            System.out.println(

                "Metadata exclusion: PASSED"

            );

            System.out.println(

                "Chip utilization estimation: PASSED"

            );

            System.out.println(

                "Input validation: PASSED"

            );

            System.out.println(

                "Encapsulation: PASSED"

            );

            System.out.println(

                "All five real designs: PASSED"

            );

            System.out.println(

                "Real ALU physical verification: PASSED"

            );

            header(

                "ALL 11 GATE LIBRARY TESTS PASSED!"

            );

            System.out.println(

                "ALL 5 REAL DESIGNS PHYSICALLY MAPPED!"

            );

            System.out.println(

                "119 ALU PHYSICAL COMPONENTS READY!"

            );

            System.out.println(

                "ALU TOTAL CELL AREA: 1017"

            );

            System.out.println(

                "JAVA EDA DEVELOPMENT: 8/8 STEPS COMPLETE"

            );

            System.out.println(

                "SILICONROUTE PHYSICAL GATE LIBRARY READY"

            );

            System.out.println(

                "========================================"

            );

        } catch (IOException | RuntimeException e) {

            header("GATE LIBRARY TEST FAILED");

            System.err.println(

                "Reason: " + e.getMessage()

            );

            e.printStackTrace();

        }

    }

}