package com.siliconroute.floorplan;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

import com.siliconroute.eda.GateLibrary;
import com.siliconroute.eda.YosysDesign;
import com.siliconroute.eda.YosysNetlistImporter;

public final class FloorplanResult {

	// =========================================
	// FEASIBILITY STATUS
	// =========================================

	public enum FeasibilityStatus {

		ESTIMATED_FEASIBLE,

		FEASIBLE_WITH_WARNINGS,

		INFEASIBLE
	}

	public static final double HIGH_ROW_DEMAND_THRESHOLD = 90.0;

	private static final Path NETLIST_DIRECTORY = Path.of(System.getProperty("user.home"), "Documents",
			"SiliconRoute_EDA");

	// =========================================
	// IMMUTABLE RESULT FIELDS
	// =========================================

	private final String moduleName;

	private final FloorplanConfig config;

	private final int expectedCellCount;
	private final int componentCount;

	private final int electricalNetCount;
	private final int endpointCount;

	private final int inputBitCount;
	private final int outputBitCount;
	private final int inoutBitCount;
	private final int unknownDirectionBitCount;

	private final long totalCellArea;
	private final long totalCellWidth;

	private final int maximumCellWidth;
	private final int maximumCellHeight;

	private final int rowCompatibleCellCount;

	private final long adjustedRowDemand;
	private final long adjustedCapacityPerRow;
	private final long totalAdjustedRowCapacity;
	private final long minimumRequiredRows;

	private final boolean fullyMapped;
	private final boolean logicalDesignValid;

	private final List<String> errors;
	private final List<String> warnings;

	private final FeasibilityStatus status;

	// =========================================
	// PRIVATE CONSTRUCTOR
	// =========================================

	private FloorplanResult(YosysDesign logicalDesign, FloorplanConfig config) {

		Objects.requireNonNull(logicalDesign, "Logical design cannot be null");

		this.config = Objects.requireNonNull(config, "Configuration cannot be null");

		if (!logicalDesign.isConnectivityBuilt()) {

			throw new IllegalArgumentException("Build logical connectivity first");
		}

		this.moduleName = logicalDesign.getModuleName();

		this.expectedCellCount = logicalDesign.getCellCount();

		this.electricalNetCount = logicalDesign.getConnectedSignalCount();

		this.endpointCount = logicalDesign.getTotalEndpointCount();

		this.inputBitCount = logicalDesign.getInputBitCount();

		this.outputBitCount = logicalDesign.getOutputBitCount();

		this.inoutBitCount = logicalDesign.getInoutBitCount();

		this.unknownDirectionBitCount = logicalDesign.getTotalPortBits() - inputBitCount - outputBitCount
				- inoutBitCount;

		List<String> errorList = new ArrayList<>();

		List<String> warningList = new ArrayList<>();

		// =====================================
		// LOGICAL VALIDATION
		// =====================================

		YosysDesign.ValidationReport validation = logicalDesign.validateDesign();

		this.logicalDesignValid = validation.isValid();

		for (String error : validation.errors()) {

			errorList.add("Logical design: " + error);
		}

		for (String warning : validation.warnings()) {

			warningList.add("Logical design: " + warning);
		}

		// =====================================
		// PHYSICAL GATE MAPPING
		// =====================================

		GateLibrary.PhysicalDesign physicalDesign = GateLibrary.convertDesign(logicalDesign);

		this.componentCount = physicalDesign.getComponentCount();

		this.totalCellArea = physicalDesign.getTotalCellArea();

		this.fullyMapped = componentCount == expectedCellCount;

		long widthSum = 0;

		int compatibleCount = 0;

		int maxWidth = 0;
		int maxHeight = 0;

		// =====================================
		// INDIVIDUAL CELL ANALYSIS
		// =====================================

		for (GateLibrary.PhysicalCell cell : physicalDesign.getPhysicalCells()) {

			int width = cell.getWidth();

			int height = cell.getHeight();

			widthSum = Math.addExact(widthSum, width);

			maxWidth = Math.max(maxWidth, width);

			maxHeight = Math.max(maxHeight, height);

			if (config.canCellFitInRow(width, height)) {

				compatibleCount++;

			} else {

				errorList.add("Cell cannot fit in placement row: " + cell.instanceName() + " (" + width + " x " + height
						+ ")");
			}
		}

		this.totalCellWidth = widthSum;

		this.maximumCellWidth = maxWidth;

		this.maximumCellHeight = maxHeight;

		this.rowCompatibleCellCount = compatibleCount;

		// =====================================
		// SPACING-ADJUSTED ROW CAPACITY
		// =====================================

		this.adjustedRowDemand = Math.addExact(totalCellWidth, (long) componentCount * config.getCellSpacing());

		this.adjustedCapacityPerRow = (long) config.getCoreWidth() + config.getCellSpacing();

		this.totalAdjustedRowCapacity = Math.multiplyExact(adjustedCapacityPerRow, config.getRowCount());

		this.minimumRequiredRows = ceilingDivide(adjustedRowDemand, adjustedCapacityPerRow);

		// =====================================
		// MANDATORY CAPACITY CHECKS
		// =====================================

		if (!fullyMapped) {

			errorList.add("Physical gate mapping is incomplete");
		}

		if (!hasSufficientCoreArea()) {

			errorList.add("Insufficient core area");
		}

		if (!hasSufficientRowArea()) {

			errorList.add("Insufficient placement row area");
		}

		if (!hasSufficientRowCapacity()) {

			errorList.add("Insufficient spacing-adjusted " + "row capacity");
		}

		// Inputs use the left edge.
		// Outputs use the right edge.
		// Bidirectional terminals use the top edge.

		if (getRemainingInputCapacity() < 0) {

			errorList.add("Insufficient left-edge " + "input terminal capacity");
		}

		if (getRemainingOutputCapacity() < 0) {

			errorList.add("Insufficient right-edge " + "output terminal capacity");
		}

		if (getRemainingInoutCapacity() < 0) {

			errorList.add("Insufficient top-edge " + "bidirectional terminal capacity");
		}

		if (unknownDirectionBitCount > 0) {

			errorList.add("External ports contain unknown " + "direction bits");
		}

		// =====================================
		// NON-FATAL WARNINGS
		// =====================================

		if (!meetsTargetUtilization()) {

			warningList.add("Target core utilization exceeded");
		}

		if (getRowDemandUtilization() > HIGH_ROW_DEMAND_THRESHOLD) {

			warningList.add("High row demand utilization " + "(above 90 percent)");
		}

		if (componentCount > 0 && config.getCellSpacing() == 0) {

			warningList.add("No horizontal cell spacing");
		}

		if (componentCount > 0 && config.getRowSpacing() == 0) {

			warningList.add("No vertical row spacing");
		}

		if (config.getLeftMargin() == 0 || config.getRightMargin() == 0 || config.getTopMargin() == 0
				|| config.getBottomMargin() == 0) {

			warningList.add("One or more chip margins are zero");
		}

		if (componentCount == 0) {

			warningList.add("Design contains no physical cells");
		}

		// =====================================
		// PROTECT RESULT COLLECTIONS
		// =====================================

		this.errors = List.copyOf(errorList);

		this.warnings = List.copyOf(warningList);

		// =====================================
		// FINAL FEASIBILITY STATUS
		// =====================================

		if (!errors.isEmpty()) {

			this.status = FeasibilityStatus.INFEASIBLE;

		} else if (!warnings.isEmpty()) {

			this.status = FeasibilityStatus.FEASIBLE_WITH_WARNINGS;

		} else {

			this.status = FeasibilityStatus.ESTIMATED_FEASIBLE;
		}
	}

	// =========================================
	// FACTORY METHOD
	// =========================================

	public static FloorplanResult evaluate(YosysDesign logicalDesign, FloorplanConfig config) {

		return new FloorplanResult(logicalDesign, config);
	}

	// =========================================
	// CEILING DIVISION
	// =========================================

	private static long ceilingDivide(long numerator, long denominator) {

		if (numerator < 0 || denominator <= 0) {

			throw new IllegalArgumentException("Invalid ceiling division");
		}

		return numerator / denominator + (numerator % denominator == 0 ? 0 : 1);
	}

	// =========================================
	// BASIC RESULT GETTERS
	// =========================================

	public String getModuleName() {
		return moduleName;
	}

	public FloorplanConfig getConfig() {
		return config;
	}

	public int getExpectedCellCount() {
		return expectedCellCount;
	}

	public int getComponentCount() {
		return componentCount;
	}

	public int getUnmappedCellCount() {

		return Math.max(0, expectedCellCount - componentCount);
	}

	public int getElectricalNetCount() {
		return electricalNetCount;
	}

	public int getEndpointCount() {
		return endpointCount;
	}

	public int getInputBitCount() {
		return inputBitCount;
	}

	public int getOutputBitCount() {
		return outputBitCount;
	}

	public int getInoutBitCount() {
		return inoutBitCount;
	}

	public int getUnknownDirectionBitCount() {
		return unknownDirectionBitCount;
	}

	public int getTotalTerminalCount() {

		return inputBitCount + outputBitCount + inoutBitCount + unknownDirectionBitCount;
	}

	// =========================================
	// PHYSICAL CELL STATISTICS
	// =========================================

	public long getTotalCellArea() {
		return totalCellArea;
	}

	public long getTotalCellWidth() {
		return totalCellWidth;
	}

	public int getMaximumCellWidth() {
		return maximumCellWidth;
	}

	public int getMaximumCellHeight() {
		return maximumCellHeight;
	}

	public int getRowCompatibleCellCount() {
		return rowCompatibleCellCount;
	}

	public int getRowIncompatibleCellCount() {

		return componentCount - rowCompatibleCellCount;
	}

	public double getAverageCellArea() {

		return componentCount == 0 ? 0.0 : (double) totalCellArea / componentCount;
	}

	public double getAverageCellWidth() {

		return componentCount == 0 ? 0.0 : (double) totalCellWidth / componentCount;
	}

	public double getMappingCoverage() {

		if (expectedCellCount == 0) {

			return fullyMapped ? 100.0 : 0.0;
		}

		return 100.0 * componentCount / expectedCellCount;
	}

	// =========================================
	// DIE AND CORE STATISTICS
	// =========================================

	public int getDieWidth() {
		return config.getDieWidth();
	}

	public int getDieHeight() {
		return config.getDieHeight();
	}

	public long getDieArea() {

		return (long) getDieWidth() * getDieHeight();
	}

	public int getCoreWidth() {
		return config.getCoreWidth();
	}

	public int getCoreHeight() {
		return config.getCoreHeight();
	}

	public long getCoreArea() {

		return (long) getCoreWidth() * getCoreHeight();
	}

	public long getPeripheralArea() {

		return getDieArea() - getCoreArea();
	}

	public long getFreeDieArea() {

		return getDieArea() - totalCellArea;
	}

	public long getFreeCoreArea() {

		return getCoreArea() - totalCellArea;
	}

	public double getDieUtilization() {

		return 100.0 * totalCellArea / getDieArea();
	}

	public double getCoreUtilization() {

		return 100.0 * totalCellArea / getCoreArea();
	}

	public double getTargetUtilization() {

		return config.getTargetUtilization();
	}

	public double getUtilizationHeadroom() {

		return getTargetUtilization() - getCoreUtilization();
	}

	// =========================================
	// PLACEMENT ROW STATISTICS
	// =========================================

	public int getAvailableRows() {
		return config.getRowCount();
	}

	public long getTotalRowArea() {

		return (long) getAvailableRows() * getCoreWidth() * config.getRowHeight();
	}

	public long getFreeRowArea() {

		return getTotalRowArea() - totalCellArea;
	}

	public long getAreaOutsideRows() {

		return getCoreArea() - getTotalRowArea();
	}

	public double getRowAreaUtilization() {

		if (getTotalRowArea() == 0) {

			return totalCellArea == 0 ? 0.0 : Double.POSITIVE_INFINITY;
		}

		return 100.0 * totalCellArea / getTotalRowArea();
	}

	public long getAdjustedRowDemand() {
		return adjustedRowDemand;
	}

	public long getAdjustedCapacityPerRow() {
		return adjustedCapacityPerRow;
	}

	public long getTotalAdjustedRowCapacity() {
		return totalAdjustedRowCapacity;
	}

	public long getRemainingAdjustedCapacity() {

		return totalAdjustedRowCapacity - adjustedRowDemand;
	}

	public double getRowDemandUtilization() {

		if (totalAdjustedRowCapacity == 0) {

			return adjustedRowDemand == 0 ? 0.0 : Double.POSITIVE_INFINITY;
		}

		return 100.0 * adjustedRowDemand / totalAdjustedRowCapacity;
	}

	public long getMinimumRequiredRows() {
		return minimumRequiredRows;
	}

	public long getEstimatedSpareRows() {

		return getAvailableRows() - minimumRequiredRows;
	}

	// =========================================
	// TERMINAL CAPACITY STATISTICS
	// =========================================

	public int getRemainingInputCapacity() {

		return config.getLeftTerminalCapacity() - inputBitCount;
	}

	public int getRemainingOutputCapacity() {

		return config.getRightTerminalCapacity() - outputBitCount;
	}

	public int getRemainingInoutCapacity() {

		return config.getTopTerminalCapacity() - inoutBitCount;
	}

	// =========================================
	// INDIVIDUAL FEASIBILITY CHECKS
	// =========================================

	public boolean isFullyMapped() {
		return fullyMapped;
	}

	public boolean isLogicalDesignValid() {
		return logicalDesignValid;
	}

	public boolean hasSufficientCoreArea() {

		return totalCellArea <= getCoreArea();
	}

	public boolean hasSufficientRowArea() {

		return totalCellArea <= getTotalRowArea();
	}

	public boolean areAllCellsRowCompatible() {

		return rowCompatibleCellCount == componentCount;
	}

	public boolean hasSufficientRowCapacity() {

		return adjustedRowDemand <= totalAdjustedRowCapacity;
	}

	public boolean hasSufficientTerminalCapacity() {

		return getRemainingInputCapacity() >= 0 && getRemainingOutputCapacity() >= 0 && getRemainingInoutCapacity() >= 0
				&& unknownDirectionBitCount == 0;
	}

	public boolean meetsTargetUtilization() {

		return getCoreUtilization() <= getTargetUtilization();
	}

	// =========================================
	// FINAL RESULT GETTERS
	// =========================================

	public FeasibilityStatus getStatus() {
		return status;
	}

	public boolean isFeasible() {

		return status != FeasibilityStatus.INFEASIBLE;
	}

	public boolean isWarningFree() {
		return warnings.isEmpty();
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

	// =========================================
	// FUTURE PLACEMENT INTEGRATION
	// =========================================

	public boolean isPlacementPerformed() {
		return false;
	}

	public boolean isRoutingPerformed() {
		return false;
	}

	public String getPlacementStatus() {
		return "NOT PERFORMED";
	}

	public String getRoutingStatus() {
		return "NOT PERFORMED";
	}

	// =========================================
	// DISPLAY UTILITIES
	// =========================================

	private static void header(String title) {

		System.out.println();

		System.out.println("========================================");

		System.out.println(title);

		System.out.println("========================================");
	}

	private static String check(boolean value) {

		return value ? "PASSED" : "FAILED";
	}

	private static void print(String label, Object value) {

		System.out.println(label + ": " + value);
	}

	private static void percent(String label, double value) {

		System.out.printf(Locale.US, "%s: %.2f%%%n", label, value);
	}

	// =========================================
	// COMPLETE FLOORPLAN REPORT
	// =========================================

	public void displaySummary() {

		header("FLOORPLAN RESULT");

		print("Module", moduleName);

		print("Expected logic cells", expectedCellCount);

		print("Mapped physical cells", componentCount);

		print("Unmapped cells", getUnmappedCellCount());

		percent("Mapping coverage", getMappingCoverage());

		print("Electrical nets", electricalNetCount);

		print("Electrical endpoints", endpointCount);

		header("PHYSICAL CELL STATISTICS");

		print("Total cell area", totalCellArea);

		print("Total cell width", totalCellWidth);

		print("Maximum cell width", maximumCellWidth);

		print("Maximum cell height", maximumCellHeight);

		System.out.printf(Locale.US, "Average cell area: %.2f%n", getAverageCellArea());

		System.out.printf(Locale.US, "Average cell width: %.2f%n", getAverageCellWidth());

		header("DIE AND CORE STATISTICS");

		print("Die dimensions", getDieWidth() + " x " + getDieHeight());

		print("Die area", getDieArea());

		print("Core dimensions", getCoreWidth() + " x " + getCoreHeight());

		print("Core area", getCoreArea());

		print("Peripheral area", getPeripheralArea());

		print("Free die area", getFreeDieArea());

		print("Free core area", getFreeCoreArea());

		percent("Die utilization", getDieUtilization());

		percent("Core utilization", getCoreUtilization());

		percent("Target utilization", getTargetUtilization());

		System.out.printf(Locale.US, "Utilization headroom: %.2f " + "percentage points%n", getUtilizationHeadroom());

		header("PLACEMENT CAPACITY ANALYSIS");

		print("Available rows", getAvailableRows());

		print("Minimum theoretical rows", minimumRequiredRows);

		print("Estimated spare rows", getEstimatedSpareRows());

		print("Row-compatible cells", rowCompatibleCellCount);

		print("Row-incompatible cells", getRowIncompatibleCellCount());

		print("Total row area", getTotalRowArea());

		print("Free row area", getFreeRowArea());

		print("Area outside rows", getAreaOutsideRows());

		percent("Row area utilization", getRowAreaUtilization());

		print("Adjusted row demand", adjustedRowDemand);

		print("Adjusted capacity per row", adjustedCapacityPerRow);

		print("Total adjusted row capacity", totalAdjustedRowCapacity);

		print("Remaining adjusted capacity", getRemainingAdjustedCapacity());

		percent("Row demand utilization", getRowDemandUtilization());

		header("EXTERNAL TERMINAL ANALYSIS");

		print("Input terminals", inputBitCount);

		print("Output terminals", outputBitCount);

		print("Bidirectional terminals", inoutBitCount);

		print("Unknown direction terminals", unknownDirectionBitCount);

		print("Total terminals", getTotalTerminalCount());

		print("Remaining input capacity", getRemainingInputCapacity());

		print("Remaining output capacity", getRemainingOutputCapacity());

		print("Remaining inout capacity", getRemainingInoutCapacity());

		header("FEASIBILITY CHECKS");

		print("Physical gate mapping", check(isFullyMapped()));

		print("Logical design validation", check(isLogicalDesignValid()));

		print("Core area capacity", check(hasSufficientCoreArea()));

		print("Placement row area", check(hasSufficientRowArea()));

		print("Individual cell compatibility", check(areAllCellsRowCompatible()));

		print("Adjusted row capacity", check(hasSufficientRowCapacity()));

		print("Terminal capacity", check(hasSufficientTerminalCapacity()));

		print("Target utilization", meetsTargetUtilization() ? "MET" : "EXCEEDED");

		header("ERRORS AND WARNINGS");

		print("Errors", getErrorCount());

		for (String error : errors) {

			System.out.println("ERROR: " + error);
		}

		print("Warnings", getWarningCount());

		for (String warning : warnings) {

			System.out.println("WARNING: " + warning);
		}

		header("FINAL FLOORPLAN STATUS");

		print("Feasibility", status);

		print("Placement", getPlacementStatus());

		print("Routing", getRoutingStatus());

		print("Units", "Abstract layout units");

		print("Assessment", "Preliminary capacity analysis only");
	}

	// =========================================
	// SHORT RESULT REPRESENTATION
	// =========================================

	@Override
	public String toString() {

		return String.format(Locale.US,
				"%s | Die=%dx%d | Cells=%d " + "| Core=%.2f%% " + "| Row demand=%.2f%% " + "| Status=%s", moduleName,
				getDieWidth(), getDieHeight(), componentCount, getCoreUtilization(), getRowDemandUtilization(), status);
	}

	// =========================================
	// TESTING UTILITIES
	// =========================================

	private static void require(boolean condition, String message) {

		if (!condition) {

			throw new IllegalStateException("TEST FAILED: " + message);
		}
	}

	private static void requireClose(double actual, double expected, String message) {

		require(Math.abs(actual - expected) < 0.000001, message + " | Expected: " + expected + " | Actual: " + actual);
	}

	private static void passed(int number) {

		System.out.println();

		System.out.println("TEST " + number + " PASSED");
	}

	private static YosysDesign loadDesign(String module) throws IOException {

		YosysNetlistImporter importer = new YosysNetlistImporter();

		return importer.importNetlist(NETLIST_DIRECTORY.resolve(module + ".json"), module);
	}

	private static FloorplanResult defaultResult(YosysDesign design) {

		return evaluate(design, FloorplanConfig.createDefault());
	}

	// =========================================
	// TEST 1: SIMPLE AND GATE
	// =========================================

	private static void testSimpleAnd() throws IOException {

		header("TEST 1: SIMPLE AND GATE");

		FloorplanResult result = defaultResult(loadDesign("simple_and"));

		require(result.getComponentCount() == 1, "Incorrect AND cell count");

		require(result.getTotalCellArea() == 9, "Incorrect AND area");

		require(result.getTotalCellWidth() == 3, "Incorrect AND width");

		require(result.getElectricalNetCount() == 3, "Incorrect AND net count");

		require(result.getEndpointCount() == 6, "Incorrect AND endpoint count");

		require(result.getTotalTerminalCount() == 3, "Incorrect terminal count");

		require(result.getAdjustedRowDemand() == 4, "Incorrect adjusted demand");

		require(result.getMinimumRequiredRows() == 1, "AND should require one row");

		require(result.getStatus() == FeasibilityStatus.ESTIMATED_FEASIBLE, "AND should be estimated feasible");

		System.out.println(result);

		passed(1);
	}

	// =========================================
	// TEST 2: REAL ALU STATISTICS
	// =========================================

	private static void testAluStatistics(YosysDesign alu) {

		header("TEST 2: REAL ALU STATISTICS");

		FloorplanResult result = defaultResult(alu);

		require(result.getComponentCount() == 119, "Incorrect ALU cell count");

		require(result.getExpectedCellCount() == 119, "Incorrect expected cell count");

		require(result.getTotalCellArea() == 1017, "Incorrect ALU area");

		require(result.getTotalCellWidth() == 388, "Incorrect ALU combined width");

		require(result.getMaximumCellWidth() == 5, "Incorrect maximum width");

		require(result.getMaximumCellHeight() == 3, "Incorrect maximum height");

		require(result.getElectricalNetCount() == 130, "Incorrect ALU net count");

		require(result.getEndpointCount() == 375, "Incorrect ALU endpoint count");

		require(result.getInputBitCount() == 11, "Incorrect input count");

		require(result.getOutputBitCount() == 7, "Incorrect output count");

		requireClose(result.getMappingCoverage(), 100.0, "Incorrect mapping coverage");

		requireClose(result.getAverageCellArea(), 1017.0 / 119, "Incorrect average cell area");

		requireClose(result.getAverageCellWidth(), 388.0 / 119, "Incorrect average cell width");

		require(result.getErrorCount() == 0 && result.getWarningCount() == 0, "Unexpected errors or warnings");

		require(result.getStatus() == FeasibilityStatus.ESTIMATED_FEASIBLE, "Default ALU should be feasible");

		result.displaySummary();

		passed(2);
	}

	// =========================================
	// TEST 3: AREA AND UTILIZATION
	// =========================================

	private static void testAreaUtilization(YosysDesign alu) {

		header("TEST 3: AREA AND UTILIZATION");

		FloorplanResult result = defaultResult(alu);

		require(result.getDieArea() == 3000, "Incorrect die area");

		require(result.getCoreArea() == 2376, "Incorrect core area");

		require(result.getFreeDieArea() == 1983, "Incorrect free die area");

		require(result.getFreeCoreArea() == 1359, "Incorrect free core area");

		require(result.getTotalRowArea() == 1782, "Incorrect row area");

		require(result.getFreeRowArea() == 765, "Incorrect free row area");

		requireClose(result.getDieUtilization(), 33.9, "Incorrect die utilization");

		requireClose(result.getCoreUtilization(), 100.0 * 1017 / 2376, "Incorrect core utilization");

		requireClose(result.getRowAreaUtilization(), 100.0 * 1017 / 1782, "Incorrect row area utilization");

		require(result.meetsTargetUtilization(), "Target utilization should be met");

		passed(3);
	}

	// =========================================
	// TEST 4: ADJUSTED ROW CAPACITY
	// =========================================

	private static void testRowCapacity(YosysDesign alu) {

		header("TEST 4: ADJUSTED ROW CAPACITY");

		FloorplanResult result = defaultResult(alu);

		require(result.getAdjustedRowDemand() == 507, "Incorrect adjusted demand");

		require(result.getAdjustedCapacityPerRow() == 55, "Incorrect capacity per row");

		require(result.getTotalAdjustedRowCapacity() == 605, "Incorrect total capacity");

		require(result.getRemainingAdjustedCapacity() == 98, "Incorrect remaining capacity");

		require(result.getMinimumRequiredRows() == 10, "Incorrect minimum rows");

		require(result.getAvailableRows() == 11, "Incorrect available rows");

		require(result.getEstimatedSpareRows() == 1, "Incorrect spare rows");

		require(result.getRowCompatibleCellCount() == 119, "Incorrect compatible cell count");

		requireClose(result.getRowDemandUtilization(), 100.0 * 507 / 605, "Incorrect row demand utilization");

		print("Adjusted demand", result.getAdjustedRowDemand());

		print("Adjusted capacity", result.getTotalAdjustedRowCapacity());

		passed(4);
	}

	// =========================================
	// TEST 5: INSUFFICIENT CORE AREA
	// =========================================

	private static void testInsufficientCore(YosysDesign alu) {

		header("TEST 5: INSUFFICIENT CORE AREA");

		FloorplanConfig config = FloorplanConfig.createDefault().withDieDimensions(30, 30);

		FloorplanResult result = evaluate(alu, config);

		require(!result.hasSufficientCoreArea(), "Core area failure not detected");

		require(result.getFreeCoreArea() < 0, "Expected negative free core area");

		require(result.getStatus() == FeasibilityStatus.INFEASIBLE, "Small die should fail");

		require(result.getErrors().contains("Insufficient core area"), "Missing core area error");

		print("Errors", result.getErrors());

		passed(5);
	}

	// =========================================
	// TEST 6: ROW CAPACITY FAILURE
	// =========================================

	private static void testRowCapacityFailure(YosysDesign alu) {

		header("TEST 6: ROW CAPACITY FAILURE");

		FloorplanConfig config = new FloorplanConfig(60, 50, 3, 3, 1, 3, 2, 45.0);

		FloorplanResult result = evaluate(alu, config);

		require(result.hasSufficientCoreArea(), "Core area should pass");

		require(result.hasSufficientRowArea(), "Raw row area should pass");

		require(!result.hasSufficientRowCapacity(), "Row capacity should fail");

		require(result.getAdjustedRowDemand() == 745, "Incorrect adjusted demand");

		require(result.getTotalAdjustedRowCapacity() == 627, "Incorrect adjusted capacity");

		require(!result.isFeasible(), "Row capacity failure not detected");

		print("Core area", "PASSED");

		print("Adjusted row capacity", "FAILED");

		passed(6);
	}

	// =========================================
	// TEST 7: CELL HEIGHT FAILURE
	// =========================================

	private static void testCellHeightFailure(YosysDesign alu) {

		header("TEST 7: CELL HEIGHT FAILURE");

		FloorplanConfig config = new FloorplanConfig(60, 50, 3, 1, 1, 2, 2, 45.0);

		FloorplanResult result = evaluate(alu, config);

		require(result.getRowCompatibleCellCount() == 49, "Incorrect compatible cell count");

		require(result.getRowIncompatibleCellCount() == 70, "Incorrect incompatible cell count");

		require(!result.areAllCellsRowCompatible(), "Tall cells not detected");

		require(!result.isFeasible(), "Incompatible cells should fail");

		print("Compatible cells", result.getRowCompatibleCellCount());

		print("Incompatible cells", result.getRowIncompatibleCellCount());

		passed(7);
	}

	// =========================================
	// TEST 8: TERMINAL CAPACITY FAILURE
	// =========================================

	private static void testTerminalCapacity(YosysDesign alu) {

		header("TEST 8: TERMINAL CAPACITY");

		FloorplanConfig config = new FloorplanConfig(60, 50, 3, 1, 1, 3, 6, 45.0);

		FloorplanResult result = evaluate(alu, config);

		require(result.hasSufficientRowCapacity(), "Row capacity should pass");

		require(!result.hasSufficientTerminalCapacity(), "Terminal shortage not detected");

		require(result.getRemainingInputCapacity() < 0, "Expected input terminal deficit");

		require(result.getRemainingOutputCapacity() >= 0, "Output terminals should fit");

		require(!result.isFeasible(), "Terminal shortage should fail");

		print("Remaining input capacity", result.getRemainingInputCapacity());

		passed(8);
	}

	// =========================================
	// TEST 9: UTILIZATION WARNING
	// =========================================

	private static void testUtilizationWarning(YosysDesign alu) {

		header("TEST 9: UTILIZATION WARNING");

		FloorplanConfig config = FloorplanConfig.createDefault().withTargetUtilization(35.0);

		FloorplanResult result = evaluate(alu, config);

		require(result.isFeasible(), "Warning should not cause failure");

		require(!result.meetsTargetUtilization(), "Target should be exceeded");

		require(result.getErrorCount() == 0, "Unexpected error");

		require(result.getWarningCount() == 1, "Expected one warning");

		require(result.getStatus() == FeasibilityStatus.FEASIBLE_WITH_WARNINGS, "Incorrect warning status");

		print("Warnings", result.getWarnings());

		passed(9);
	}

	// =========================================
	// TEST 10: HIGH ROW DEMAND
	// =========================================

	private static void testHighRowDemand(YosysDesign alu) {

		header("TEST 10: HIGH ROW DEMAND");

		FloorplanConfig config = FloorplanConfig.createDefault().withDieDimensions(52, 50).withTargetUtilization(55.0);

		FloorplanResult result = evaluate(alu, config);

		require(result.getTotalAdjustedRowCapacity() == 517, "Incorrect row capacity");

		require(result.hasSufficientRowCapacity(), "Raw row capacity should pass");

		require(result.getRowDemandUtilization() > 90, "Expected high row demand");

		require(result.getStatus() == FeasibilityStatus.FEASIBLE_WITH_WARNINGS, "Missing high demand warning");

		require(result.getWarnings().contains("High row demand utilization " + "(above 90 percent)"),
				"Incorrect warning");

		percent("Row demand utilization", result.getRowDemandUtilization());

		print("Warnings", result.getWarnings());

		passed(10);
	}

	// =========================================
	// TEST 11: IMMUTABLE RESULTS
	// =========================================

	private static void testImmutability(YosysDesign alu) {

		header("TEST 11: IMMUTABLE RESULTS");

		FloorplanConfig config = FloorplanConfig.createDefault();

		FloorplanResult original = evaluate(alu, config);

		FloorplanResult larger = evaluate(alu, config.withDieDimensions(80, 70));

		require(original.getDieWidth() == 60 && original.getDieHeight() == 50, "Original result was modified");

		require(larger.getDieWidth() == 80 && larger.getDieHeight() == 70, "New dimensions incorrect");

		require(original.getTotalCellArea() == larger.getTotalCellArea(), "Hardware area should not change");

		boolean errorsProtected = false;

		try {

			original.getErrors().add("External modification");

		} catch (UnsupportedOperationException e) {

			errorsProtected = true;
		}

		require(errorsProtected, "Error list must be immutable");

		boolean warningsProtected = false;

		try {

			original.getWarnings().add("External modification");

		} catch (UnsupportedOperationException e) {

			warningsProtected = true;
		}

		require(warningsProtected, "Warning list must be immutable");

		print("Independent results", "VERIFIED");

		print("Immutable collections", "VERIFIED");

		passed(11);
	}

	// =========================================
	// TEST 12: ALL FIVE REAL DESIGNS
	// =========================================

	private static void testAllRealDesigns() throws IOException {

		header("TEST 12: ALL FIVE REAL DESIGNS");

		String[] modules = {

				"simple_and", "half_adder", "full_adder", "ripple_carry_adder", "alu_4bit" };

		int[] expectedCells = {

				1, 2, 5, 20, 119 };

		long[] expectedAreas = {

				9, 24, 48, 192, 1017 };

		long[] expectedWidths = {

				3, 8, 19, 76, 388 };

		int[] expectedNets = {

				3, 4, 8, 29, 130 };

		int totalCells = 0;

		long totalArea = 0;

		int totalNets = 0;

		long combinedWidth = 0;

		for (int i = 0; i < modules.length; i++) {

			FloorplanResult result = defaultResult(loadDesign(modules[i]));

			require(result.getComponentCount() == expectedCells[i], "Incorrect cells: " + modules[i]);

			require(result.getTotalCellArea() == expectedAreas[i], "Incorrect area: " + modules[i]);

			require(result.getTotalCellWidth() == expectedWidths[i], "Incorrect width: " + modules[i]);

			require(result.getElectricalNetCount() == expectedNets[i], "Incorrect nets: " + modules[i]);

			require(result.isFullyMapped(), "Incomplete mapping: " + modules[i]);

			require(result.isFeasible(), "Floorplan failed: " + modules[i]);

			require(result.getErrorCount() == 0 && result.getWarningCount() == 0, "Unexpected issues: " + modules[i]);

			totalCells += result.getComponentCount();

			totalArea += result.getTotalCellArea();

			totalNets += result.getElectricalNetCount();

			combinedWidth += result.getTotalCellWidth();

			System.out.println(result);
		}

		require(totalCells == 147, "Incorrect combined cell count");

		require(totalArea == 1290, "Incorrect combined area");

		require(totalNets == 174, "Incorrect combined net count");

		require(combinedWidth == 494, "Incorrect combined width");

		print("Real designs evaluated", 5);

		print("Combined physical cells", totalCells);

		print("Combined cell area", totalArea);

		print("Combined electrical nets", totalNets);

		print("Combined cell width", combinedWidth);

		passed(12);
	}

	// =========================================
	// TEST 13: CANDIDATE COMPARISON
	// =========================================

	private static void testCandidateComparison(YosysDesign alu) {

		header("TEST 13: CANDIDATE COMPARISON");

		FloorplanConfig base = FloorplanConfig.createDefault();

		int[][] dimensions = {

				{ 30, 30 }, { 40, 40 }, { 52, 50 }, { 54, 54 }, { 60, 50 }, { 80, 70 } };

		List<FloorplanResult> candidates = new ArrayList<>();

		for (int[] dimension : dimensions) {

			FloorplanResult result = evaluate(alu, base.withDieDimensions(dimension[0], dimension[1]));

			candidates.add(result);

			System.out.println(result);
		}

		FloorplanResult best = null;

		int feasibleCount = 0;

		for (FloorplanResult candidate : candidates) {

			if (!candidate.isFeasible()) {

				continue;
			}

			feasibleCount++;

			if (!candidate.meetsTargetUtilization() || !candidate.isWarningFree()) {

				continue;
			}

			if (best == null || candidate.getDieArea() < best.getDieArea()) {

				best = candidate;
			}
		}

		require(feasibleCount == 4, "Incorrect feasible candidate count");

		require(best != null, "No acceptable candidate found");

		require(best.getDieWidth() == 54 && best.getDieHeight() == 54, "Unexpected selected candidate");

		print("Candidates evaluated", candidates.size());

		print("Estimated feasible candidates", feasibleCount);

		print("Selected candidate", best);

		print("Selection policy", "Smallest tested warning-free die");

		passed(13);
	}

	// =========================================
	// TEST 14: PLACEMENT STATUS INTEGRITY
	// =========================================

	private static void testPlacementStatus(YosysDesign alu) {

		header("TEST 14: PLACEMENT STATUS");

		FloorplanResult result = defaultResult(alu);

		require(result.isFeasible(), "Default estimate should pass");

		require(!result.isPlacementPerformed(), "Placement has not been performed");

		require(!result.isRoutingPerformed(), "Routing has not been performed");

		require(result.getPlacementStatus().equals("NOT PERFORMED"), "Incorrect placement status");

		require(result.getRoutingStatus().equals("NOT PERFORMED"), "Incorrect routing status");

		print("Estimated feasibility", "VERIFIED");

		print("Actual placement", result.getPlacementStatus());

		print("Actual routing", result.getRoutingStatus());

		passed(14);
	}

	// =========================================
	// TEST 15: ZERO SPACING WARNINGS
	// =========================================

	private static void testZeroSpacing(YosysDesign alu) {

		header("TEST 15: ZERO SPACING WARNINGS");

		FloorplanConfig config = new FloorplanConfig(60, 50, 3, 0, 0, 3, 2, 45.0);

		FloorplanResult result = evaluate(alu, config);

		require(result.isFeasible(), "Zero spacing should pass estimates");

		require(result.getAdjustedRowDemand() == 388, "Incorrect zero-spacing demand");

		require(result.getWarnings().contains("No horizontal cell spacing"), "Missing horizontal spacing warning");

		require(result.getWarnings().contains("No vertical row spacing"), "Missing vertical spacing warning");

		require(result.getStatus() == FeasibilityStatus.FEASIBLE_WITH_WARNINGS, "Incorrect zero-spacing status");

		print("Warnings", result.getWarnings());

		passed(15);
	}

	// =========================================
	// MAIN PROGRAM
	// =========================================

	public static void main(String[] args) {

		header("SILICONROUTE V12 - FLOORPLAN RESULT");

		print("Development", "Day 13 - Step 2");

		print("Netlist directory", NETLIST_DIRECTORY);

		try {

			YosysDesign alu = loadDesign("alu_4bit");

			testSimpleAnd();

			testAluStatistics(alu);

			testAreaUtilization(alu);

			testRowCapacity(alu);

			testInsufficientCore(alu);

			testRowCapacityFailure(alu);

			testCellHeightFailure(alu);

			testTerminalCapacity(alu);

			testUtilizationWarning(alu);

			testHighRowDemand(alu);

			testImmutability(alu);

			testAllRealDesigns();

			testCandidateComparison(alu);

			testPlacementStatus(alu);

			testZeroSpacing(alu);

			header("FINAL VERIFICATION REPORT");

			print("Simple AND integration", "PASSED");

			print("Real ALU statistics", "PASSED");

			print("Area and utilization", "PASSED");

			print("Adjusted row capacity", "PASSED");

			print("Insufficient core detection", "PASSED");

			print("Row capacity failure detection", "PASSED");

			print("Cell height validation", "PASSED");

			print("Terminal capacity validation", "PASSED");

			print("Utilization warnings", "PASSED");

			print("High row demand warnings", "PASSED");

			print("Immutable result objects", "PASSED");

			print("All five real designs", "PASSED");

			print("Candidate comparison", "PASSED");

			print("Placement status integrity", "PASSED");

			print("Zero spacing warnings", "PASSED");

			header("ALL 15 FLOORPLAN RESULT TESTS PASSED!");

			System.out.println("ALL 5 REAL HARDWARE DESIGNS EVALUATED!");

			System.out.println("119 ALU PHYSICAL CELLS ANALYZED!");

			System.out.println("ALU ADJUSTED ROW DEMAND: 507");

			System.out.println("ALU ADJUSTED ROW CAPACITY: 605");

			System.out.println("FLOORPLAN FEASIBILITY ENGINE READY");

			System.out.println("DAY 13 - STEP 2 COMPLETE");

			System.out.println("========================================");

		} catch (IOException | RuntimeException e) {

			header("FLOORPLAN RESULT TEST FAILED");

			System.err.println("Reason: " + e.getMessage());

			e.printStackTrace();

			System.exit(1);
		}
	}
}