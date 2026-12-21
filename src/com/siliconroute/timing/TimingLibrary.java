package com.siliconroute.timing;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

import com.siliconroute.eda.YosysNetlistImporter;
import com.siliconroute.realrouting.PhysicalNetlistBuilder;

public final class TimingLibrary {

    private static final Path ROOT = Path.of(
            System.getProperty("user.home"),
            "Documents",
            "SiliconRoute_EDA"
    );

    private static final Path OUTPUT =
            ROOT.resolve("timing_library_reports");

    private static int passedTests = 0;

    // ==========================================
    // TRANSITION TYPES
    // ==========================================

    public enum Transition {

        RISE,

        FALL
    }

    // ==========================================
    // TECHNOLOGY PARAMETERS
    // ==========================================

    public record Technology(
            double voltage,
            double frequencyGHz,
            double wireCapacitanceFfPerUnit,
            double wireResistanceOhmsPerUnit,
            double viaCapacitanceFf,
            double viaResistanceOhms
    ) {

        public Technology {

            positive(voltage, "Voltage");

            positive(frequencyGHz, "Frequency");

            nonNegative(
                    wireCapacitanceFfPerUnit,
                    "Wire capacitance"
            );

            nonNegative(
                    wireResistanceOhmsPerUnit,
                    "Wire resistance"
            );

            nonNegative(
                    viaCapacitanceFf,
                    "Via capacitance"
            );

            nonNegative(
                    viaResistanceOhms,
                    "Via resistance"
            );
        }

        public double clockPeriodPs() {

            return 1000.0 / frequencyGHz;
        }
    }

    // ==========================================
    // STANDARD CELL TIMING MODEL
    // ==========================================

    public record CellModel(
            String gateType,
            int inputCount,
            double inputCapacitanceFf,
            double intrinsicRisePs,
            double intrinsicFallPs,
            double loadCoefficientPsPerFf,
            double leakagePowerUw
    ) {

        public CellModel {

            if (gateType == null || gateType.isBlank()) {

                throw new IllegalArgumentException(
                        "Invalid gate type"
                );
            }

            if (inputCount <= 0) {

                throw new IllegalArgumentException(
                        "Input count must be positive"
                );
            }

            positive(
                    inputCapacitanceFf,
                    "Input capacitance"
            );

            positive(
                    intrinsicRisePs,
                    "Intrinsic rise delay"
            );

            positive(
                    intrinsicFallPs,
                    "Intrinsic fall delay"
            );

            nonNegative(
                    loadCoefficientPsPerFf,
                    "Load coefficient"
            );

            nonNegative(
                    leakagePowerUw,
                    "Leakage power"
            );
        }

        public double delayPs(
                Transition transition,
                double outputLoadFf
        ) {

            nonNegative(
                    outputLoadFf,
                    "Output load"
            );

            if (transition == null) {

                throw new IllegalArgumentException(
                        "Transition cannot be null"
                );
            }

            double intrinsic =
                    transition == Transition.RISE

                            ? intrinsicRisePs

                            : intrinsicFallPs;

            return intrinsic
                    + loadCoefficientPsPerFf
                    * outputLoadFf;
        }

        public double worstDelayPs(
                double outputLoadFf
        ) {

            return Math.max(
                    delayPs(
                            Transition.RISE,
                            outputLoadFf
                    ),
                    delayPs(
                            Transition.FALL,
                            outputLoadFf
                    )
            );
        }

        public double totalInputCapacitanceFf() {

            return inputCount
                    * inputCapacitanceFf;
        }
    }

    // ==========================================
    // IMMUTABLE TIMING LIBRARY
    // ==========================================

    private final Technology technology;

    private final Map<String, CellModel> models;

    private TimingLibrary(
            Technology technology,
            Map<String, CellModel> models
    ) {

        this.technology = technology;

        this.models = Collections.unmodifiableMap(
                new LinkedHashMap<>(models)
        );
    }

    public static TimingLibrary defaults() {

        Technology technology = new Technology(

                1.0,

                1.0,

                0.20,

                8.0,

                0.15,

                5.0
        );

        Map<String, CellModel> models =
                new LinkedHashMap<>();

        // Gate type, input count, input capacitance,
        // rise delay, fall delay, load coefficient,
        // leakage power.

        add(
                models,
                new CellModel(
                        "$_ANDNOT_",
                        2, 1.30, 21.0, 19.0, 1.50, 0.080
                )
        );

        add(
                models,
                new CellModel(
                        "$_AND_",
                        2, 1.20, 20.0, 18.0, 1.40, 0.075
                )
        );

        add(
                models,
                new CellModel(
                        "$_NAND_",
                        2, 1.00, 13.0, 12.0, 1.10, 0.055
                )
        );

        add(
                models,
                new CellModel(
                        "$_NOR_",
                        2, 1.10, 16.0, 14.0, 1.25, 0.060
                )
        );

        add(
                models,
                new CellModel(
                        "$_ORNOT_",
                        2, 1.30, 22.0, 20.0, 1.50, 0.080
                )
        );

        add(
                models,
                new CellModel(
                        "$_OR_",
                        2, 1.20, 21.0, 19.0, 1.40, 0.075
                )
        );

        add(
                models,
                new CellModel(
                        "$_XNOR_",
                        2, 1.60, 30.0, 28.0, 1.80, 0.110
                )
        );

        add(
                models,
                new CellModel(
                        "$_XOR_",
                        2, 1.60, 29.0, 27.0, 1.80, 0.110
                )
        );

        return new TimingLibrary(
                technology,
                models
        );
    }

    private static void add(
            Map<String, CellModel> models,
            CellModel model
    ) {

        if (models.putIfAbsent(
                model.gateType(),
                model
        ) != null) {

            throw new IllegalArgumentException(
                    "Duplicate model: " + model.gateType()
            );
        }
    }

    public Technology getTechnology() {

        return technology;
    }

    public Map<String, CellModel> getModels() {

        return models;
    }

    public int size() {

        return models.size();
    }

    public boolean supports(String gateType) {

        return models.containsKey(gateType);
    }

    public Optional<CellModel> find(String gateType) {

        return Optional.ofNullable(
                models.get(gateType)
        );
    }

    public CellModel getModel(String gateType) {

        return find(gateType).orElseThrow(
                () -> new IllegalArgumentException(
                        "Unsupported timing cell: "
                        + gateType
                )
        );
    }

    // ==========================================
    // LOAD ESTIMATION
    // ==========================================

    public double fanoutCapacitanceFf(
            String sinkGateType,
            int fanout
    ) {

        if (fanout < 0) {

            throw new IllegalArgumentException(
                    "Negative fanout"
            );
        }

        return getModel(sinkGateType)
                .inputCapacitanceFf()
                * fanout;
    }

    // ==========================================
    // ABSTRACT WIRE RC MODEL
    // ==========================================

    public double wireCapacitanceFf(
            double wireLength,
            int vias
    ) {

        validateWire(wireLength, vias);

        return wireLength
                * technology.wireCapacitanceFfPerUnit()

                + vias
                * technology.viaCapacitanceFf();
    }

    public double wireResistanceOhms(
            double wireLength,
            int vias
    ) {

        validateWire(wireLength, vias);

        return wireLength
                * technology.wireResistanceOhmsPerUnit()

                + vias
                * technology.viaResistanceOhms();
    }

    public double wireDelayPs(
            double wireLength,
            int vias,
            double receiverLoadFf
    ) {

        nonNegative(
                receiverLoadFf,
                "Receiver load"
        );

        double resistance =
                wireResistanceOhms(
                        wireLength,
                        vias
                );

        double capacitance =
                wireCapacitanceFf(
                        wireLength,
                        vias
                );

        // Simplified lumped RC / Elmore approximation.
        // Ohms multiplied by fF, then converted to ps.

        return resistance
                * (capacitance / 2.0 + receiverLoadFf)
                * 0.001;
    }

    // ==========================================
    // DYNAMIC POWER MODEL
    // ==========================================

    public double dynamicPowerUw(
            double switchedCapacitanceFf,
            double activity
    ) {

        nonNegative(
                switchedCapacitanceFf,
                "Switched capacitance"
        );

        if (!Double.isFinite(activity)

                || activity < 0

                || activity > 1) {

            throw new IllegalArgumentException(
                    "Activity must be between 0 and 1"
            );
        }

        double voltage = technology.voltage();

        return activity
                * switchedCapacitanceFf
                * voltage
                * voltage
                * technology.frequencyGHz();
    }

    // ==========================================
    // INPUT VALIDATION
    // ==========================================

    private static void validateWire(
            double wireLength,
            int vias
    ) {

        nonNegative(wireLength, "Wire length");

        if (vias < 0) {

            throw new IllegalArgumentException(
                    "Via count cannot be negative"
            );
        }
    }

    private static void positive(
            double value,
            String name
    ) {

        if (!Double.isFinite(value) || value <= 0) {

            throw new IllegalArgumentException(
                    name + " must be positive"
            );
        }
    }

    private static void nonNegative(
            double value,
            String name
    ) {

        if (!Double.isFinite(value) || value < 0) {

            throw new IllegalArgumentException(
                    name + " must be nonnegative"
            );
        }
    }

    // ==========================================
    // TEST UTILITIES
    // ==========================================

    private static void test(
            String name,
            boolean condition
    ) {

        if (!condition) {

            throw new AssertionError(
                    "TEST FAILED: " + name
            );
        }

        passedTests++;

        System.out.printf(
                "TEST %02d PASSED | %s%n",
                passedTests,
                name
        );
    }

    private static boolean close(
            double first,
            double second
    ) {

        return Math.abs(first - second) < 0.000001;
    }

    private static boolean rejects(Runnable action) {

        try {

            action.run();

            return false;

        } catch (IllegalArgumentException exception) {

            return true;
        }
    }

    private static void title(String message) {

        System.out.println();

        System.out.println(
                "=========================================="
        );

        System.out.println(message);

        System.out.println(
                "=========================================="
        );
    }

    private static String decimal(double value) {

        return String.format(
                Locale.US,
                "%.4f",
                value
        );
    }

    // ==========================================
    // EXPECTED HARDWARE INVENTORY
    // ==========================================

    private record Reference(
            String module,
            int cells,
            int nets,
            int pins,
            long area
    ) {
    }

    // ==========================================
    // MAIN VERIFICATION PROGRAM
    // ==========================================

    public static void main(String[] args)
            throws Exception {

        Locale.setDefault(Locale.US);

        passedTests = 0;

        long started = System.nanoTime();

        title("SILICONROUTE V18 - TIMING LIBRARY");

        System.out.println("DAY 19 - STEP 1");

        TimingLibrary library =
                TimingLibrary.defaults();

        Technology technology =
                library.getTechnology();

        // ======================================
        // PHASE 1: TECHNOLOGY PARAMETERS
        // ======================================

        title("TECHNOLOGY MODEL");

        System.out.println(
                "Model: Illustrative educational technology"
        );

        System.out.println(
                "Supply voltage: "
                + technology.voltage() + " V"
        );

        System.out.println(
                "Reference frequency: "
                + technology.frequencyGHz() + " GHz"
        );

        System.out.println(
                "Reference clock period: "
                + technology.clockPeriodPs() + " ps"
        );

        System.out.println(
                "Wire capacitance: "
                + technology.wireCapacitanceFfPerUnit()
                + " fF / layout unit"
        );

        System.out.println(
                "Wire resistance: "
                + technology.wireResistanceOhmsPerUnit()
                + " ohms / layout unit"
        );

        System.out.println(
                "Supported gate types: " + library.size()
        );

        // ======================================
        // PHASE 2: LIBRARY TABLE
        // ======================================

        title("STANDARD CELL TIMING MODELS");

        System.out.printf(
                "%-14s %7s %9s %9s %9s %10s%n",
                "Gate",
                "Inputs",
                "Cap_fF",
                "Rise_ps",
                "Fall_ps",
                "Leak_uW"
        );

        StringBuilder libraryCSV =
                new StringBuilder();

        libraryCSV.append(
                "Gate_Type,Inputs,Input_Capacitance_fF,"
                + "Intrinsic_Rise_ps,Intrinsic_Fall_ps,"
                + "Load_Coefficient_ps_per_fF,"
                + "Leakage_Power_uW\n"
        );

        for (CellModel model :
                library.getModels().values()) {

            System.out.printf(
                    "%-14s %7d %9.2f %9.2f %9.2f %10.3f%n",

                    model.gateType(),

                    model.inputCount(),

                    model.inputCapacitanceFf(),

                    model.intrinsicRisePs(),

                    model.intrinsicFallPs(),

                    model.leakagePowerUw()
            );

            libraryCSV
                    .append(model.gateType()).append(',')
                    .append(model.inputCount()).append(',')
                    .append(model.inputCapacitanceFf()).append(',')
                    .append(model.intrinsicRisePs()).append(',')
                    .append(model.intrinsicFallPs()).append(',')
                    .append(model.loadCoefficientPsPerFf())
                    .append(',')
                    .append(model.leakagePowerUw()).append('\n');
        }

        // ======================================
        // PHASE 3: SYNTHETIC TESTS
        // ======================================

        title("TIMING MODEL VERIFICATION");

        CellModel nand =
                library.getModel("$_NAND_");

        test(
                "Eight gate models available",

                library.size() == 8
        );

        test(
                "Intrinsic NAND rise delay",

                close(
                        nand.delayPs(
                                Transition.RISE,
                                0
                        ),
                        13.0
                )
        );

        test(
                "Increased capacitance increases delay",

                nand.worstDelayPs(10)

                        > nand.worstDelayPs(1)
        );

        test(
                "Rise and fall transitions distinguished",

                nand.delayPs(Transition.RISE, 5)

                        != nand.delayPs(Transition.FALL, 5)
        );

        test(
                "Dynamic power equation verified",

                close(
                        library.dynamicPowerUw(10, 0.2),
                        2.0
                )
        );

        test(
                "Zero switching produces zero dynamic power",

                close(
                        library.dynamicPowerUw(10, 0),
                        0
                )
        );

        test(
                "Positive leakage models",

                library.getModels().values()
                        .stream()
                        .allMatch(
                                m -> m.leakagePowerUw() > 0
                        )
        );

        test(
                "Zero length produces zero wire delay",

                close(
                        library.wireDelayPs(0, 0, 1),
                        0
                )
        );

        test(
                "Longer wires increase RC delay",

                library.wireDelayPs(20, 2, 5)

                        > library.wireDelayPs(10, 2, 5)
        );

        test(
                "Unknown timing cell rejected",

                rejects(
                        () -> library.getModel(
                                "UNKNOWN_GATE"
                        )
                )
        );

        test(
                "Negative physical values rejected",

                rejects(
                        () -> library.wireCapacitanceFf(
                                -1,
                                0
                        )
                )

                        && rejects(
                                () -> nand.worstDelayPs(-1)
                        )

                        && rejects(
                                () -> library.dynamicPowerUw(
                                        10,
                                        1.5
                                )
                        )
        );

        boolean immutable = false;

        try {

            library.getModels().clear();

        } catch (UnsupportedOperationException exception) {

            immutable = true;
        }

        test(
                "Timing library is immutable",

                immutable
        );

        // ======================================
        // PHASE 4: REAL HARDWARE VERIFICATION
        // ======================================

        title("FIVE REAL HARDWARE DESIGNS");

        Reference[] references = {

                new Reference(
                        "simple_and",
                        1, 3, 6, 9
                ),

                new Reference(
                        "half_adder",
                        2, 4, 10, 24
                ),

                new Reference(
                        "full_adder",
                        5, 8, 20, 48
                ),

                new Reference(
                        "ripple_carry_adder",
                        20, 29, 74, 192
                ),

                new Reference(
                        "alu_4bit",
                        119, 130, 375, 1017
                )
        };

        Map<String, Integer> aluDistribution =
                new LinkedHashMap<>();

        StringBuilder coverageCSV =
                new StringBuilder();

        coverageCSV.append(
                "Module,Physical_Cells,Electrical_Nets,"
                + "Physical_Pins,Mapped_Cells,Coverage,"
                + "Physical_Area,Model_Input_Capacitance_fF,"
                + "Estimated_Leakage_uW\n"
        );

        int combinedCells = 0;

        int combinedNets = 0;

        int combinedPins = 0;

        int combinedMapped = 0;

        long combinedArea = 0;

        double aluLeakage = 0;

        double aluInputCapacitance = 0;

        for (Reference reference : references) {

            var design = new YosysNetlistImporter()
                    .importNetlist(
                            ROOT.resolve(
                                    reference.module()
                                    + ".json"
                            )
                    );

            var physical =
                    PhysicalNetlistBuilder.build(design);

            int mapped = 0;

            long area = 0;

            double totalLeakage = 0;

            double totalInputCapacitance = 0;

            for (var gate : physical.getPlacedGates()) {

                String type = gate.gateType();

                area += (long) gate.width()
                        * gate.height();

                CellModel model =
                        library.getModel(type);

                mapped++;

                totalLeakage += model.leakagePowerUw();

                totalInputCapacitance +=
                        model.totalInputCapacitanceFf();

                if (reference.module().equals("alu_4bit")) {

                    aluDistribution.merge(
                            type,
                            1,
                            Integer::sum
                    );
                }
            }

            test(
                    reference.module()
                    + " physical design valid",

                    physical.getModuleName()
                            .equals(reference.module())

                            && physical.isValid()

                            && physical.getPinCollisionCount() == 0
            );

            test(
                    reference.module()
                    + " hardware inventory preserved",

                    physical.getGateCount()
                            == reference.cells()

                            && physical.getNetCount()
                            == reference.nets()

                            && physical.getPinCount()
                            == reference.pins()
            );

            test(
                    reference.module()
                    + " complete timing mapping",

                    mapped == reference.cells()

                            && area == reference.area()
            );

            double coverage =
                    mapped * 100.0 / reference.cells();

            System.out.printf(
                    "%s | Cells=%d | Mapped=%d"
                    + " | Coverage=%.2f%%%n",

                    reference.module(),
                    reference.cells(),
                    mapped,
                    coverage
            );

            coverageCSV
                    .append(reference.module()).append(',')
                    .append(reference.cells()).append(',')
                    .append(reference.nets()).append(',')
                    .append(reference.pins()).append(',')
                    .append(mapped).append(',')
                    .append(decimal(coverage)).append(',')
                    .append(area).append(',')
                    .append(decimal(totalInputCapacitance))
                    .append(',')
                    .append(decimal(totalLeakage)).append('\n');

            combinedCells += reference.cells();

            combinedNets += reference.nets();

            combinedPins += reference.pins();

            combinedMapped += mapped;

            combinedArea += area;

            if (reference.module().equals("alu_4bit")) {

                aluLeakage = totalLeakage;

                aluInputCapacitance =
                        totalInputCapacitance;
            }
        }

        // ======================================
        // PHASE 5: ALU DISTRIBUTION
        // ======================================

        title("ACTUAL ALU TIMING MODEL DISTRIBUTION");

        Map<String, Integer> expected = Map.of(

                "$_ANDNOT_", 11,

                "$_AND_", 32,

                "$_NAND_", 45,

                "$_NOR_", 4,

                "$_ORNOT_", 8,

                "$_OR_", 13,

                "$_XNOR_", 3,

                "$_XOR_", 3
        );

        StringBuilder aluCSV =
                new StringBuilder();

        aluCSV.append(
                "Gate_Type,Instances,"
                + "Total_Input_Capacitance_fF,"
                + "Estimated_Leakage_uW\n"
        );

        for (CellModel model :
                library.getModels().values()) {

            int count = aluDistribution.getOrDefault(
                    model.gateType(),
                    0
            );

            System.out.printf(
                    "%-14s %d%n",
                    model.gateType(),
                    count
            );

            aluCSV.append(model.gateType()).append(',')
                    .append(count).append(',')
                    .append(decimal(
                            count
                            * model.totalInputCapacitanceFf()
                    )).append(',')
                    .append(decimal(
                            count
                            * model.leakagePowerUw()
                    )).append('\n');
        }

        test(
                "Actual ALU gate distribution matched",

                aluDistribution.equals(expected)
        );

        test(
                "Combined hardware reference matched",

                combinedCells == 147

                        && combinedNets == 174

                        && combinedPins == 485

                        && combinedArea == 1290
        );

        test(
                "100 percent timing model coverage",

                combinedMapped == combinedCells
        );

        // ======================================
        // PHASE 6: ILLUSTRATIVE LOAD EXPERIMENT
        // ======================================

        title("FANOUT DELAY EXPERIMENT");

        for (int fanout : new int[]{
                1, 2, 4, 8, 9
        }) {

            double load =
                    library.fanoutCapacitanceFf(
                            "$_NAND_",
                            fanout
                    );

            System.out.printf(
                    "Fanout=%d | Load=%.2f fF"
                    + " | NAND delay=%.2f ps%n",

                    fanout,

                    load,

                    nand.worstDelayPs(load)
            );
        }

        // ======================================
        // PHASE 7: FINAL SUMMARY
        // ======================================

        double elapsed =
                (System.nanoTime() - started)
                        / 1_000_000.0;

        String summary = String.format(
                Locale.US,

                """
                ==========================================
                SILICONROUTE V18 - TIMING LIBRARY REPORT
                ==========================================

                Technology model: EDUCATIONAL ASSUMPTIONS
                Supply voltage: %.2f V
                Reference frequency: %.2f GHz
                Reference period: %.2f ps

                Supported gate types: %d
                Real hardware designs: 5
                Combined physical cells: %d
                Combined electrical nets: %d
                Combined physical pins: %d
                Combined physical cell area: %d

                Timing mapped cells: %d
                Timing mapping coverage: 100.00%%

                ALU physical cells: 119
                ALU timing mapped cells: 119
                ALU total modeled gate input capacitance: %.4f fF
                ALU modeled leakage power: %.4f uW

                Historical V17 connected sinks: 195 / 245
                Historical V17 connectivity: 79.5918%%

                Static timing analysis: NOT PERFORMED
                Critical path analysis: NOT PERFORMED
                Actual switching activity: NOT MEASURED
                Whole-design dynamic power: NOT ESTIMATED
                Routing modification: NOT PERFORMED

                Timing coefficients are illustrative.
                No characterized Liberty library used.
                No physical RC extraction performed.
                Technology-specific sign-off: NOT PERFORMED

                Passed tests: %d
                Failed tests: 0

                Execution time: %.3f ms
                """,

                technology.voltage(),

                technology.frequencyGHz(),

                technology.clockPeriodPs(),

                library.size(),

                combinedCells,

                combinedNets,

                combinedPins,

                combinedArea,

                combinedMapped,

                aluInputCapacitance,

                aluLeakage,

                passedTests,

                elapsed
        );

        System.out.println(summary);

        // ======================================
        // PHASE 8: CSV AND REPORT EXPORTS
        // ======================================

        title("TIMING LIBRARY REPORT EXPORT");

        Files.createDirectories(OUTPUT);

        Map<String, String> reports =
                new LinkedHashMap<>();

        reports.put(
                "technology_library.csv",
                libraryCSV.toString()
        );

        reports.put(
                "design_timing_model_coverage.csv",
                coverageCSV.toString()
        );

        reports.put(
                "alu_timing_model_distribution.csv",
                aluCSV.toString()
        );

        reports.put(
                "timing_library_summary.txt",
                summary
        );

        for (var entry : reports.entrySet()) {

            Files.writeString(
                    OUTPUT.resolve(entry.getKey()),
                    entry.getValue()
            );

            System.out.println(
                    "EXPORTED: " + entry.getKey()
            );
        }

        title("FINAL TIMING LIBRARY VERIFICATION");

        System.out.println(
                "ALL " + passedTests
                + " TIMING LIBRARY TESTS PASSED!"
        );

        System.out.println(
                "ALL 5 REAL DESIGNS TIMING MAPPED!"
        );

        System.out.println(
                "147 PHYSICAL CELLS TIMING MAPPED!"
        );

        System.out.println(
                "119 ALU TIMING MODELS READY!"
        );

        System.out.println(
                "TIMING MAPPING COVERAGE: 100.00%"
        );

        System.out.println(
                "V17 ROUTING MODIFICATION: NOT PERFORMED"
        );

        System.out.println(
                "FINAL REPORTS EXPORTED: 4"
        );

        System.out.println(
                "DAY 19 STEP 1 COMPLETE!"
        );

        System.out.println();

        System.out.println(
                "NEXT: TimingGraph.java"
        );

        System.out.println(
                "=========================================="
        );
    }
}