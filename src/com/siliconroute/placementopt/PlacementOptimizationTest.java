package com.siliconroute.placementopt;

import java.awt.image.BufferedImage;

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
import java.util.Set;

import javax.imageio.ImageIO;

import com.siliconroute.eda.YosysDesign;
import com.siliconroute.eda.YosysNetlistImporter;

import com.siliconroute.floorplan.RealGatePlacer;
import com.siliconroute.floorplan.RealGatePlacer.PlacedGate;

import com.siliconroute.realrouting.PhysicalNetlistBuilder;
import com.siliconroute.realrouting.PhysicalNetlistBuilder.PhysicalNetlist;

import com.siliconroute.realrouting.RoutingConfig;
import com.siliconroute.realrouting.RoutingPin;
import com.siliconroute.realrouting.RoutingPin.PinKey;

import com.siliconroute.optimization.RipUpRerouteEngine.RoutingState;
import com.siliconroute.optimization.RipUpRerouteEngine.RoutingMetrics;

import com.siliconroute.optimization.NegotiatedCongestionRouter;
import com.siliconroute.optimization.NegotiatedCongestionRouter.Layout;
import com.siliconroute.optimization.NegotiatedCongestionRouter.Validation;

import com.siliconroute.placementopt.PlacementRoutingBridge.RoutingRun;

public final class PlacementOptimizationTest {

    public static final String VERSION = "V15";

    private static final Path EDA_DIRECTORY = Path.of(
            System.getProperty("user.home"),
            "Documents",
            "SiliconRoute_EDA"
    );

    private static final Path JOINT_DIRECTORY =
            EDA_DIRECTORY.resolve(
                    "joint_optimization_reports"
            );

    private static final Path OUTPUT_DIRECTORY =
            EDA_DIRECTORY.resolve(
                    "v15_final_reports"
            );

    private static final int WARMUP_RUNS = 1;

    private static final int MEASURED_RUNS = 3;

    private static int passedTests = 0;

    // ==================================================
    // REAL HARDWARE REFERENCE
    // ==================================================

    public record DesignSpec(
            String module,
            int gates,
            int nets,
            int pins,
            int terminals,
            int sinks
    ) {
    }

    private static final List<DesignSpec> DESIGNS =
            List.of(

                    new DesignSpec(
                            "simple_and",
                            1, 3, 6, 3, 3
                    ),

                    new DesignSpec(
                            "half_adder",
                            2, 4, 10, 4, 6
                    ),

                    new DesignSpec(
                            "full_adder",
                            5, 8, 20, 5, 12
                    ),

                    new DesignSpec(
                            "ripple_carry_adder",
                            20, 29, 74, 14, 45
                    ),

                    new DesignSpec(
                            "alu_4bit",
                            119, 130, 375, 18, 245
                    )
            );

    // ==================================================
    // SMALL DESIGN ROUTING RESULT
    // ==================================================

    private record SmallRun(
            PhysicalNetlist netlist,
            RoutingRun standard,
            NegotiatedCongestionRouter.Result negotiation,
            Validation validation
    ) {

        RoutingMetrics metrics() {

            return negotiation.best()
                    .getMetrics();
        }

        boolean valid() {

            return standard.isIntegrityValid()

                    && negotiation.validation().isValid()

                    && validation.isValid();
        }

        Set<PinKey> connectedPins() {

            return negotiation.best()
                    .getConnectedPins();
        }
    }

    // ==================================================
    // COMPLETE DESIGN AUDIT RESULT
    // ==================================================

    public record DesignAudit(
            String module,
            PhysicalNetlist original,
            PhysicalNetlist selectedNetlist,
            RoutingMetrics control,
            RoutingMetrics alternative,
            RoutingMetrics selected,
            RoutingMetrics selectedStandard,
            String selectedStrategy,
            int movedGates,
            boolean integrityValid,
            int shortCircuits,
            int integrityErrors,
            Set<PinKey> controlSinks,
            Set<PinKey> selectedSinks,
            double pipelineMilliseconds
    ) {

        public DesignAudit {

            controlSinks =
                    Set.copyOf(controlSinks);

            selectedSinks =
                    Set.copyOf(selectedSinks);
        }

        public double connectivity() {

            return selected
                    .getConnectivityPercentage();
        }

        public double connectivityGain() {

            return selected
                    .getConnectivityPercentage()

                    - control
                            .getConnectivityPercentage();
        }

        public long gainedSinks() {

            return selectedSinks.stream()

                    .filter(pin ->
                            !controlSinks.contains(pin)
                    )

                    .count();
        }

        public long lostSinks() {

            return controlSinks.stream()

                    .filter(pin ->
                            !selectedSinks.contains(pin)
                    )

                    .count();
        }
    }

    // ==================================================
    // PERFORMANCE RESULT
    // ==================================================

    public record Performance(
            String module,
            List<Double> milliseconds,
            boolean deterministic
    ) {

        public Performance {

            milliseconds =
                    List.copyOf(milliseconds);
        }

        public double minimum() {

            return milliseconds.stream()

                    .mapToDouble(Double::doubleValue)

                    .min()

                    .orElse(0.0);
        }

        public double maximum() {

            return milliseconds.stream()

                    .mapToDouble(Double::doubleValue)

                    .max()

                    .orElse(0.0);
        }

        public double average() {

            return milliseconds.stream()

                    .mapToDouble(Double::doubleValue)

                    .average()

                    .orElse(0.0);
        }

        public double median() {

            List<Double> sorted =
                    new ArrayList<>(milliseconds);

            sorted.sort(
                    Comparator.naturalOrder()
            );

            int size = sorted.size();

            if (size == 0) {

                return 0.0;
            }

            if (size % 2 == 1) {

                return sorted.get(size / 2);
            }

            return (
                    sorted.get(size / 2 - 1)

                    + sorted.get(size / 2)
            ) / 2.0;
        }
    }

    // ==================================================
    // LOAD REAL YOSYS DESIGN
    // ==================================================

    private static YosysDesign loadDesign(
            String module
    ) throws IOException {

        return new YosysNetlistImporter()
                .importNetlist(
                        EDA_DIRECTORY.resolve(
                                module + ".json"
                        )
                );
    }

    // ==================================================
    // PREPARE FOUR-LAYER REFERENCE
    // ==================================================

    private static PhysicalNetlist prepare(
            YosysDesign design
    ) {

        PhysicalNetlist automatic =
                PhysicalNetlistBuilder.build(
                        design
                );

        RoutingConfig config =
                automatic.getConfig()

                        .withLayerCount(4)

                        .withSearchLimits(
                                250000,
                                4
                        );

        PhysicalNetlist result =
                PhysicalNetlistBuilder.build(
                        design,
                        config
                );

        if (!result.isReadyForRouting()) {

            throw new IllegalStateException(
                    "Invalid physical netlist: "

                    + result.getErrors()
            );
        }

        return result;
    }

    // ==================================================
    // COUNT REPOSITIONED GATES
    // ==================================================

    private static int movedGates(
            PhysicalNetlist original,
            PhysicalNetlist other
    ) {

        Map<String, PlacedGate> index =
                new HashMap<>();

        for (PlacedGate gate :
                original.getPlacedGates()) {

            index.put(
                    gate.instanceName(),
                    gate
            );
        }

        int count = 0;

        for (PlacedGate gate :
                other.getPlacedGates()) {

            PlacedGate old =
                    index.get(
                            gate.instanceName()
                    );

            if (old == null) {

                throw new IllegalStateException(
                        "Missing original gate"
                );
            }

            if (old.x() != gate.x()

                    || old.y() != gate.y()

                    || old.rowIndex()
                    != gate.rowIndex()) {

                count++;
            }
        }

        return count;
    }

    // ==================================================
    // CREATE CUSTOM LEGAL PLACEMENT
    // ==================================================

    private static PhysicalNetlist createVariant(
            YosysDesign design,
            PhysicalNetlist reference
    ) {

        PlacementRoutingBridge bridge =
                new PlacementRoutingBridge();

        List<PlacedGate> original =
                reference.getPlacedGates();

        var floorplan =
                reference.getConfig()
                        .getFloorplan();

        // Search legal vacant positions.

        for (PlacedGate gate : original) {

            for (var row :
                    floorplan.getPlacementRows()) {

                if (row.height() < gate.height()

                        || row.width() < gate.width()) {

                    continue;
                }

                int maximumX =
                        row.x()

                        + row.width()

                        - gate.width();

                for (int x = row.x();
                        x <= maximumX;
                        x++) {

                    if (x == gate.x()

                            && row.y() == gate.y()

                            && row.index()
                            == gate.rowIndex()) {

                        continue;
                    }

                    List<PlacedGate> candidate =
                            PlacementCostModel.moveGate(
                                    original,
                                    gate.instanceName(),
                                    x,
                                    row.y(),
                                    row.index()
                            );

                    if (!RealGatePlacer.validatePlacement(
                            design,
                            floorplan,
                            candidate
                    ).isEmpty()) {

                        continue;
                    }

                    try {

                        PhysicalNetlist rebuilt =
                                bridge.rebuild(
                                        design,
                                        reference,
                                        candidate
                                );

                        if (rebuilt.isReadyForRouting()) {

                            return rebuilt;
                        }

                    } catch (
                            IllegalArgumentException

                            | IllegalStateException exception
                    ) {

                        // Try another legal site.
                    }
                }
            }
        }

        // Same-size swap fallback.

        for (int i = 0;
                i < original.size();
                i++) {

            PlacedGate a =
                    original.get(i);

            for (int j = i + 1;
                    j < original.size();
                    j++) {

                PlacedGate b =
                        original.get(j);

                if (a.width() != b.width()

                        || a.height() != b.height()) {

                    continue;
                }

                List<PlacedGate> candidate =
                        PlacementCostModel.swapSameSize(
                                original,
                                a.instanceName(),
                                b.instanceName()
                        );

                try {

                    PhysicalNetlist rebuilt =
                            bridge.rebuild(
                                    design,
                                    reference,
                                    candidate
                            );

                    if (rebuilt.isReadyForRouting()) {

                        return rebuilt;
                    }

                } catch (
                        IllegalArgumentException

                        | IllegalStateException exception
                ) {

                    // Continue searching.
                }
            }
        }

        // Legal identity fallback.

        return bridge.rebuild(
                design,
                reference,
                original
        );
    }

    // ==================================================
    // SMALL DESIGN NEGOTIATION
    // ==================================================

    private static SmallRun runSmallCandidate(
            String label,
            PhysicalNetlist netlist
    ) {

        PlacementRoutingBridge bridge =
                new PlacementRoutingBridge();

        RoutingRun standard =
                bridge.route(
                        label,
                        netlist,
                        PlacementRoutingBridge
                                .routingOptions()
                );

        if (!standard.isIntegrityValid()) {

            throw new IllegalStateException(
                    "Standard routing integrity failed"
            );
        }

        Layout seed =
                Layout.from(
                        RoutingState.from(
                                standard.routing()
                        )
                );

        NegotiatedCongestionRouter router =
                new NegotiatedCongestionRouter(
                        new NegotiatedCongestionRouter.Options(
                                2,
                                250000,
                                4,
                                8,
                                5,
                                500
                        )
                );

        NegotiatedCongestionRouter.Result result =
                router.optimize(
                        seed,
                        Map.of(),
                        Map.of()
                );

        Validation validation =
                NegotiatedCongestionRouter.validate(
                        result.best()
                );

        return new SmallRun(
                netlist,
                standard,
                result,
                validation
        );
    }

    // ==================================================
    // NON-REGRESSIVE SMALL DESIGN SELECTION
    // ==================================================

    private static boolean betterSmall(
            SmallRun candidate,
            SmallRun control
    ) {

        if (!candidate.valid()) {

            return false;
        }

        RoutingMetrics a =
                candidate.metrics();

        RoutingMetrics b =
                control.metrics();

        if (a.connectedSinks()
                < b.connectedSinks()

                || a.fullyRoutedNets()
                < b.fullyRoutedNets()) {

            return false;
        }

        if (a.connectedSinks()
                != b.connectedSinks()) {

            return a.connectedSinks()
                    > b.connectedSinks();
        }

        if (a.fullyRoutedNets()
                != b.fullyRoutedNets()) {

            return a.fullyRoutedNets()
                    > b.fullyRoutedNets();
        }

        if (a.wireLength()
                != b.wireLength()) {

            return a.wireLength()
                    < b.wireLength();
        }

        return a.viaCount()
                < b.viaCount();
    }

    // ==================================================
    // SMALL HARDWARE INTEGRATION
    // ==================================================

    private static DesignAudit auditSmall(
            YosysDesign design
    ) {

        long start =
                System.nanoTime();

        PhysicalNetlist original =
                prepare(design);

        PhysicalNetlist variant =
                createVariant(
                        design,
                        original
                );

        SmallRun control =
                runSmallCandidate(
                        "ORIGINAL_PLACEMENT",
                        original
                );

        SmallRun alternative =
                runSmallCandidate(
                        "CUSTOM_PLACEMENT",
                        variant
                );

        if (!control.valid()) {

            throw new IllegalStateException(
                    "Invalid control routing"
            );
        }

        SmallRun chosen =
                betterSmall(
                        alternative,
                        control
                )

                ? alternative

                : control;

        boolean allValid =
                control.valid()

                && alternative.valid()

                && chosen.valid();

        return new DesignAudit(
                design.getModuleName(),
                original,
                chosen.netlist(),
                control.metrics(),
                alternative.metrics(),
                chosen.metrics(),
                chosen.standard().metrics(),

                chosen == alternative

                        ? "CUSTOM_PLACEMENT"

                        : "ORIGINAL_PLACEMENT",

                movedGates(
                        original,
                        chosen.netlist()
                ),

                allValid,

                control.validation().shortCircuits()

                        + alternative.validation()
                                .shortCircuits(),

                control.validation().integrityErrors()

                        + alternative.validation()
                                .integrityErrors(),

                control.connectedPins(),

                chosen.connectedPins(),

                elapsed(start)
        );
    }

    // ==================================================
    // COMPLETE ACTUAL ALU OPTIMIZATION REPLAY
    // ==================================================

    private static DesignAudit auditAlu(
            YosysDesign design
    ) throws IOException {

        long start =
                System.nanoTime();

        PhysicalNetlist original =
                prepare(design);

        PlacementCongestionAnalyzer.Result historical =
                new PlacementCongestionAnalyzer()
                        .analyze(
                                original,
                                EDA_DIRECTORY.resolve(
                                        "negotiated_reports"
                                )
                        );

        PlacementCostModel model =
                new PlacementCostModel(
                        design,
                        original,
                        historical
                );

        List<PlacedGate> selectedPlacement =
                PlacementLegalizer.loadPlacement(
                        JOINT_DIRECTORY.resolve(
                                "alu_joint_selected_placement.csv"
                        ),
                        original.getPlacedGates()
                );

        List<PlacementOptimizationEngine.Candidate>
                candidates = List.of(

                new PlacementOptimizationEngine.Candidate(
                        "ORIGINAL_PLACEMENT",
                        original.getPlacedGates(),
                        model.evaluate(
                                original.getPlacedGates()
                        )
                ),

                new PlacementOptimizationEngine.Candidate(
                        "OPTIMIZED_PLACEMENT",
                        selectedPlacement,
                        model.evaluate(
                                selectedPlacement
                        )
                )
        );

        PlacementOptimizationEngine.Result result =
                new PlacementOptimizationEngine()
                        .optimize(
                                design,
                                original,
                                candidates
                        );

        var control =
                result.control();

        var alternative =
                result.runs().get(1);

        var selected =
                result.selected();

        boolean valid =
                result.runs().stream()

                        .allMatch(
                                PlacementOptimizationEngine
                                        .CandidateRun::isValid
                        );

        int shorts =
                result.runs().stream()

                        .mapToInt(
                                run ->
                                        run.independentValidation()
                                                .shortCircuits()
                        )

                        .sum();

        int errors =
                result.runs().stream()

                        .mapToInt(
                                run ->
                                        run.independentValidation()
                                                .integrityErrors()
                        )

                        .sum();

        return new DesignAudit(
                design.getModuleName(),
                original,
                selected.netlist(),
                control.finalMetrics(),
                alternative.finalMetrics(),
                selected.finalMetrics(),
                selected.standardRouting().metrics(),
                selected.candidate().name(),

                movedGates(
                        original,
                        selected.netlist()
                ),

                valid,

                shorts,

                errors,

                control.finalLayout()
                        .getConnectedPins(),

                selected.finalLayout()
                        .getConnectedPins(),

                elapsed(start)
        );
    }

    // ==================================================
    // INDEPENDENT PHYSICAL INVENTORY AUDIT
    // ==================================================

    private static boolean samePhysicalInventory(
            PhysicalNetlist first,
            PhysicalNetlist second
    ) {

        if (!first.getNetIndex()
                .keySet().equals(
                        second.getNetIndex()
                                .keySet()
                )) {

            return false;
        }

        if (!first.getPinIndex()
                .keySet().equals(
                        second.getPinIndex()
                                .keySet()
                )) {

            return false;
        }

        Map<String, PlacedGate> gates =
                new HashMap<>();

        for (PlacedGate gate :
                first.getPlacedGates()) {

            gates.put(
                    gate.instanceName(),
                    gate
            );
        }

        for (PlacedGate gate :
                second.getPlacedGates()) {

            PlacedGate old =
                    gates.get(
                            gate.instanceName()
                    );

            if (old == null

                    || old.width() != gate.width()

                    || old.height() != gate.height()

                    || !old.gateType()
                            .equals(gate.gateType())) {

                return false;
            }
        }

        for (PinKey key :
                first.getPinIndex().keySet()) {

            RoutingPin a =
                    first.getPinIndex().get(key);

            RoutingPin b =
                    second.getPinIndex().get(key);

            if (!a.getBit().equals(b.getBit())

                    || a.isExternal()
                    != b.isExternal()

                    || a.isSink() != b.isSink()) {

                return false;
            }

            if (a.isExternal()

                    && !a.getLocation()
                            .equals(b.getLocation())) {

                return false;
            }
        }

        return first.getGateCount()
                == second.getGateCount()

                && first.getPinCollisionCount() == 0

                && second.getPinCollisionCount() == 0;
    }

    // ==================================================
    // REPEATED PERFORMANCE BENCHMARK
    // ==================================================

    private static Performance benchmark(
            DesignAudit audit
    ) {

        PlacementRoutingBridge bridge =
                new PlacementRoutingBridge();

        List<Double> timings =
                new ArrayList<>();

        boolean deterministic = true;

        // JVM warm-up.

        for (int i = 0;
                i < WARMUP_RUNS;
                i++) {

            RoutingRun warmup =
                    bridge.route(
                            "WARMUP",
                            audit.selectedNetlist(),
                            PlacementRoutingBridge
                                    .routingOptions()
                    );

            deterministic &=
                    warmup.isIntegrityValid()

                    && warmup.metrics().equals(
                            audit.selectedStandard()
                    );
        }

        // Measured runs.

        for (int i = 0;
                i < MEASURED_RUNS;
                i++) {

            long start =
                    System.nanoTime();

            RoutingRun routing =
                    bridge.route(
                            "BENCHMARK_" + (i + 1),
                            audit.selectedNetlist(),
                            PlacementRoutingBridge
                                    .routingOptions()
                    );

            double duration =
                    elapsed(start);

            timings.add(duration);

            deterministic &=
                    routing.isIntegrityValid()

                    && routing.metrics().equals(
                            audit.selectedStandard()
                    );

            System.out.printf(
                    Locale.US,
                    "%s | Run %d | %.3f ms%n",
                    audit.module(),
                    i + 1,
                    duration
            );
        }

        return new Performance(
                audit.module(),
                timings,
                deterministic
        );
    }

    // ==================================================
    // PREVIOUS REPORT PROTECTION
    // ==================================================

    private static Map<Path, byte[]> snapshotReports()
            throws IOException {

        List<Path> files =
                new ArrayList<>();

        String[] jointReports = {

                "alu_joint_optimization_summary.txt",

                "alu_joint_candidate_benchmark.csv",

                "alu_joint_control_placement.csv",

                "alu_joint_selected_placement.csv",

                "alu_joint_control_routes.csv",

                "alu_joint_selected_routes.csv",

                "alu_joint_control_pins.csv",

                "alu_joint_selected_pins.csv",

                "alu_joint_sink_comparison.csv",

                "alu_joint_convergence.csv",

                "alu_joint_selected_resource_history.csv"
        };

        for (String name : jointReports) {

            files.add(
                    JOINT_DIRECTORY.resolve(name)
            );
        }

        files.add(
                EDA_DIRECTORY.resolve(
                        "placement_optimization_visuals"
                ).resolve(
                        "alu_placement_optimization_dashboard.png"
                )
        );

        files.add(
                EDA_DIRECTORY.resolve(
                        "negotiated_reports"
                ).resolve(
                        "alu_negotiated_summary.txt"
                )
        );

        files.add(
                EDA_DIRECTORY.resolve(
                        "negotiated_reports"
                ).resolve(
                        "alu_negotiated_final_routes.csv"
                )
        );

        files.add(
                EDA_DIRECTORY.resolve(
                        "placement_optimization_reports"
                ).resolve(
                        "alu_congestion_aware_placement.csv"
                )
        );

        files.add(
                EDA_DIRECTORY.resolve(
                        "placement_legalization_reports"
                ).resolve(
                        "alu_legalized_placement.csv"
                )
        );

        files.add(
                EDA_DIRECTORY.resolve(
                        "placement_routing_reports"
                ).resolve(
                        "alu_placement_routing_benchmark.csv"
                )
        );

        Map<Path, byte[]> result =
                new LinkedHashMap<>();

        for (Path file : files) {

            result.put(
                    file,
                    Files.readAllBytes(file)
            );
        }

        return result;
    }

    private static boolean reportsUnchanged(
            Map<Path, byte[]> snapshots
    ) throws IOException {

        for (var entry :
                snapshots.entrySet()) {

            if (!Arrays.equals(
                    entry.getValue(),
                    Files.readAllBytes(
                            entry.getKey()
                    )
            )) {

                return false;
            }
        }

        return true;
    }

    // ==================================================
    // GENERAL UTILITIES
    // ==================================================

    private static double elapsed(
            long start
    ) {

        return (System.nanoTime() - start)
                / 1_000_000.0;
    }

    private static long area(
            PhysicalNetlist netlist
    ) {

        long result = 0;

        for (PlacedGate gate :
                netlist.getPlacedGates()) {

            result += (long) gate.width()
                    * gate.height();
        }

        return result;
    }

    private static Set<String> stringKeys(
            Set<PinKey> keys
    ) {

        Set<String> result =
                new HashSet<>();

        for (PinKey key : keys) {

            result.add(key.toString());
        }

        return result;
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
                    "TEST FAILED | "
                    + description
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

    // ==================================================
    // CSV UTILITIES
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

            output.append(
                    csv(values[i])
            );
        }

        output.append('\n');
    }

    private static Path write(
            String filename,
            String content
    ) throws IOException {

        Path file =
                OUTPUT_DIRECTORY.resolve(
                        filename
                );

        Files.writeString(
                file,
                content,
                StandardCharsets.UTF_8
        );

        return file;
    }

    // ==================================================
    // FINAL CROSS-DESIGN SUMMARY
    // ==================================================

    private static String createSummary(
            List<DesignAudit> results,
            List<Performance> performance,
            boolean identityReplay,
            double totalMilliseconds
    ) {

        StringBuilder report =
                new StringBuilder();

        report.append(
                "==========================================\n"
        );

        report.append(
                "SILICONROUTE V15 - FINAL INTEGRATION REPORT\n"
        );

        report.append(
                "==========================================\n\n"
        );

        report.append(
                "HARDWARE DESIGN RESULTS\n"
        );

        report.append(
                "------------------------------------------\n"
        );

        report.append(
                String.format(
                        Locale.US,
                        "%-22s %8s %8s %10s %10s%n",
                        "Module",
                        "Gates",
                        "Nets",
                        "Connected",
                        "Final %"
                )
        );

        for (DesignAudit audit : results) {

            report.append(
                    String.format(
                            Locale.US,
                            "%-22s %8d %8d %10d %9.4f%%%n",
                            audit.module(),
                            audit.selectedNetlist()
                                    .getGateCount(),
                            audit.selectedNetlist()
                                    .getNetCount(),
                            audit.selected()
                                    .connectedSinks(),
                            audit.connectivity()
                    )
            );
        }

        DesignAudit alu =
                results.stream()

                        .filter(audit ->
                                audit.module()
                                        .equals("alu_4bit")
                        )

                        .findFirst()

                        .orElseThrow();

        report.append(
                "\nALU FINAL DEVELOPMENT RESULT\n"
        );

        report.append(
                "------------------------------------------\n"
        );

        report.append(
                "Original V13 two-layer connectivity: 32.6531%\n"
        );

        report.append(
                "Original V13 four-layer connectivity: 40.0000%\n"
        );

        report.append(
                "V14 negotiated connectivity: 46.1224%\n"
        );

        report.append(
                "V15 optimized placement connectivity: 50.2041%\n"
        );

        report.append(
                String.format(
                        Locale.US,
                        "V15 joint optimization connectivity: %.4f%%%n",
                        alu.connectivity()
                )
        );

        report.append(
                "Connected sinks: "
        ).append(
                alu.selected().connectedSinks()
        ).append('\n');

        report.append(
                "Disconnected sinks: "
        ).append(
                alu.selected().failedSinks()
        ).append('\n');

        report.append(
                "Fully routed nets: "
        ).append(
                alu.selected().fullyRoutedNets()
        ).append('\n');

        report.append(
                "Open nets: "
        ).append(
                alu.selected().getOpenNetCount()
        ).append('\n');

        report.append(
                "Selected strategy: "
        ).append(
                alu.selectedStrategy()
        ).append('\n');

        report.append(
                "HPWL: "
        ).append(
                alu.selectedNetlist()
                        .getTotalHPWL()
        ).append('\n');

        report.append(
                "Wire length: "
        ).append(
                alu.selected().wireLength()
        ).append('\n');

        report.append(
                "Vias: "
        ).append(
                alu.selected().viaCount()
        ).append('\n');

        report.append(
                "Moved gates: "
        ).append(
                alu.movedGates()
        ).append('\n');

        report.append(
                "Gained sink identities: "
        ).append(
                alu.gainedSinks()
        ).append('\n');

        report.append(
                "Lost sink identities: "
        ).append(
                alu.lostSinks()
        ).append('\n');

        report.append(
                "Previous sink identity replay: "
        ).append(
                identityReplay
                        ? "MATCHED"
                        : "DIFFERENT"
        ).append('\n');

        report.append(
                "\nPERFORMANCE BENCHMARK\n"
        );

        report.append(
                "------------------------------------------\n"
        );

        report.append(
                "Warm-up runs per design: 1\n"
        );

        report.append(
                "Measured runs per design: 3\n"
        );

        report.append(
                "Timing scope: Standard routing "
                + "and independent validation\n"
        );

        report.append(
                "These timings do not represent "
                + "full joint optimization runtime.\n\n"
        );

        for (Performance item :
                performance) {

            report.append(
                    String.format(
                            Locale.US,
                            "%s | Min=%.3f ms "
                            + "| Max=%.3f ms "
                            + "| Average=%.3f ms "
                            + "| Median=%.3f ms%n",
                            item.module(),
                            item.minimum(),
                            item.maximum(),
                            item.average(),
                            item.median()
                    )
            );
        }

        report.append(
                "\nFINAL PROJECT VALIDATION\n"
        );

        report.append(
                "------------------------------------------\n"
        );

        report.append(
                "Real hardware designs: 5\n"
        );

        report.append(
                "Combined physical cells: 147\n"
        );

        report.append(
                "Combined electrical nets: 174\n"
        );

        report.append(
                "Combined physical pins: 485\n"
        );

        report.append(
                "Combined physical cell area: 1290\n"
        );

        report.append(
                "ALU short circuits: "
        ).append(
                alu.shortCircuits()
        ).append('\n');

        report.append(
                "ALU integrity errors: "
        ).append(
                alu.integrityErrors()
        ).append('\n');

        report.append(
                "Dashboard export: 2400 x 1800 pixels\n"
        );

        report.append(
                "ALU routing: "
        ).append(
                alu.selected().failedSinks() == 0

                        ? "COMPLETE"

                        : "INCOMPLETE"
        ).append('\n');

        report.append(
                "Manufacturing sign-off: NOT PERFORMED\n"
        );

        report.append(
                "Layout units: ABSTRACT\n"
        );

        report.append(
                "Small-design negotiation budget: 2 rounds\n"
        );

        report.append(
                "ALU negotiation budget: 6 rounds\n"
        );

        report.append(
                String.format(
                        Locale.US,
                        "Execution time before final export: "
                        + "%.3f seconds%n",
                        totalMilliseconds / 1000.0
                )
        );

        return report.toString();
    }

    // ==================================================
    // EXPORT FINAL FIVE REPORTS
    // ==================================================

    private static List<Path> export(
            List<DesignAudit> results,
            List<Performance> performance,
            boolean identityReplay,
            double totalMilliseconds
    ) throws IOException {

        Files.createDirectories(
                OUTPUT_DIRECTORY
        );

        List<Path> files =
                new ArrayList<>();

        // FILE 1: FINAL SUMMARY

        files.add(
                write(
                        "v15_final_test_summary.txt",
                        createSummary(
                                results,
                                performance,
                                identityReplay,
                                totalMilliseconds
                        )
                )
        );

        // FILE 2: CROSS-DESIGN BENCHMARK

        StringBuilder cross =
                new StringBuilder();

        row(
                cross,
                "Module",
                "Die_Width",
                "Die_Height",
                "Layers",
                "Gates",
                "Nets",
                "Pins",
                "Cell_Area",
                "Control_Connected",
                "Alternative_Connected",
                "Selected_Connected",
                "Selected_Failed",
                "Complete_Nets",
                "Open_Nets",
                "Connectivity_Percent",
                "Connectivity_Gain",
                "HPWL",
                "Wire_Length",
                "Vias",
                "Moved_Gates",
                "Selected_Strategy",
                "Short_Circuits",
                "Integrity_Errors",
                "Pipeline_ms"
        );

        for (DesignAudit audit :
                results) {

            PhysicalNetlist netlist =
                    audit.selectedNetlist();

            RoutingMetrics selected =
                    audit.selected();

            row(
                    cross,
                    audit.module(),
                    netlist.getConfig()
                            .getGridWidth(),
                    netlist.getConfig()
                            .getGridHeight(),
                    netlist.getConfig()
                            .getLayerCount(),
                    netlist.getGateCount(),
                    netlist.getNetCount(),
                    netlist.getPinCount(),
                    area(netlist),
                    audit.control()
                            .connectedSinks(),
                    audit.alternative()
                            .connectedSinks(),
                    selected.connectedSinks(),
                    selected.failedSinks(),
                    selected.fullyRoutedNets(),
                    selected.getOpenNetCount(),
                    audit.connectivity(),
                    audit.connectivityGain(),
                    netlist.getTotalHPWL(),
                    selected.wireLength(),
                    selected.viaCount(),
                    audit.movedGates(),
                    audit.selectedStrategy(),
                    audit.shortCircuits(),
                    audit.integrityErrors(),
                    audit.pipelineMilliseconds()
            );
        }

        files.add(
                write(
                        "v15_cross_design_benchmark.csv",
                        cross.toString()
                )
        );

        // FILE 3: INDIVIDUAL MEASURED RUNS

        StringBuilder runs =
                new StringBuilder();

        row(
                runs,
                "Module",
                "Run",
                "Elapsed_ms",
                "Routing_Reproduced"
        );

        for (Performance item :
                performance) {

            for (int i = 0;
                    i < item.milliseconds().size();
                    i++) {

                row(
                        runs,
                        item.module(),
                        i + 1,
                        item.milliseconds().get(i),
                        item.deterministic()
                );
            }
        }

        files.add(
                write(
                        "v15_performance_runs.csv",
                        runs.toString()
                )
        );

        // FILE 4: PERFORMANCE STATISTICS

        StringBuilder statistics =
                new StringBuilder();

        row(
                statistics,
                "Module",
                "Warmup_Runs",
                "Measured_Runs",
                "Minimum_ms",
                "Maximum_ms",
                "Average_ms",
                "Median_ms",
                "Deterministic"
        );

        for (Performance item :
                performance) {

            row(
                    statistics,
                    item.module(),
                    WARMUP_RUNS,
                    item.milliseconds().size(),
                    item.minimum(),
                    item.maximum(),
                    item.average(),
                    item.median(),
                    item.deterministic()
            );
        }

        files.add(
                write(
                        "v15_performance_statistics.csv",
                        statistics.toString()
                )
        );

        // FILE 5: ALU DEVELOPMENT COMPARISON

        DesignAudit alu =
                results.stream()

                        .filter(audit ->
                                audit.module()
                                        .equals("alu_4bit")
                        )

                        .findFirst()

                        .orElseThrow();

        StringBuilder comparison =
                new StringBuilder();

        row(
                comparison,
                "Version",
                "Scenario",
                "Connected_Sinks",
                "Total_Sinks",
                "Connectivity_Percent",
                "Complete_Nets",
                "Open_Nets"
        );

        row(
                comparison,
                "V13",
                "TWO_LAYER_BASELINE",
                80,
                245,
                80.0 / 245 * 100,
                25,
                105
        );

        row(
                comparison,
                "V13",
                "FOUR_LAYER_ROUTING",
                98,
                245,
                98.0 / 245 * 100,
                36,
                94
        );

        row(
                comparison,
                "V14",
                "NEGOTIATED_ROUTING",
                113,
                245,
                113.0 / 245 * 100,
                39,
                91
        );

        row(
                comparison,
                "V15",
                "OPTIMIZED_PLACEMENT",
                123,
                245,
                123.0 / 245 * 100,
                44,
                86
        );

        row(
                comparison,
                "V15",
                "JOINT_OPTIMIZATION_REPLAY",
                alu.selected().connectedSinks(),
                alu.selected().getTotalSinks(),
                alu.connectivity(),
                alu.selected().fullyRoutedNets(),
                alu.selected().getOpenNetCount()
        );

        files.add(
                write(
                        "v15_alu_reference_comparison.csv",
                        comparison.toString()
                )
        );

        return List.copyOf(files);
    }

    // ==================================================
    // VERIFY EXPORTED REPORT FILES
    // ==================================================

    private static boolean validExports(
            List<Path> exported
    ) throws IOException {

        if (exported.size() != 5

                || new HashSet<>(exported)
                        .size() != 5) {

            return false;
        }

        for (Path file : exported) {

            if (!Files.isRegularFile(file)

                    || Files.size(file) <= 0) {

                return false;
            }
        }

        return true;
    }

    // ==================================================
    // MAIN PROGRAM
    // ==================================================

    public static void main(
            String[] args
    ) throws Exception {

        Locale.setDefault(Locale.US);

        passedTests = 0;

        long start =
                System.nanoTime();

        System.out.println(
                "=========================================="
        );

        System.out.println(
                "SILICONROUTE V15 - "
                + "PLACEMENT OPTIMIZATION TEST"
        );

        System.out.println(
                "DAY 16 - STEP 8"
        );

        System.out.println(
                "=========================================="
        );

        // ==============================================
        // PHASE 1: PREVIOUS RESULT VERIFICATION
        // ==============================================

        System.out.println(
                "\nPHASE 1: VISUALIZATION REGRESSION"
        );

        PlacementOptimizationVisualizer.Data visualData =
                PlacementOptimizationVisualizer.loadData();

        System.out.println(
                "\nSTARTING FINAL INTEGRATION TESTS"
        );

        test(
                visualData.selected()
                        .gates().size() == 119

                && visualData.selected()
                        .pins().size() == 375,

                "Verified visualization data loaded"
        );

        test(
                visualData.control()
                        .audit()
                        .connectedPins()
                        .size() == 113

                && visualData.selected()
                        .audit()
                        .connectedPins()
                        .size() == 137

                && visualData.selected()
                        .audit()
                        .completeNets() == 48,

                "Actual 55.9184% ALU reference preserved"
        );

        Path png =
                EDA_DIRECTORY.resolve(
                        "placement_optimization_visuals"
                ).resolve(
                        "alu_placement_optimization_dashboard.png"
                );

        BufferedImage image =
                ImageIO.read(
                        png.toFile()
                );

        test(
                image != null

                && image.getWidth() == 2400

                && image.getHeight() == 1800,

                "Actual 2400x1800 dashboard PNG verified"
        );

        Map<Path, byte[]> protectedReports =
                snapshotReports();

        test(
                protectedReports.size() == 17

                && protectedReports.values()
                        .stream()
                        .allMatch(bytes ->
                                bytes.length > 0
                        ),

                "Previous optimization reports preserved for regression"
        );

        // ==============================================
        // PHASE 2: ALL FIVE REAL HARDWARE DESIGNS
        // ==============================================

        List<DesignAudit> results =
                new ArrayList<>();

        List<Performance> performance =
                new ArrayList<>();

        System.out.println(
                "\nPHASE 2: REAL HARDWARE INTEGRATION"
        );

        for (DesignSpec spec : DESIGNS) {

            System.out.println(
                    "\n=========================================="
            );

            System.out.println(
                    "TESTING: "
                    + spec.module()
            );

            System.out.println(
                    "=========================================="
            );

            YosysDesign design =
                    loadDesign(
                            spec.module()
                    );

            DesignAudit audit;

            if (spec.module()
                    .equals("alu_4bit")) {

                audit =
                        auditAlu(design);

            } else {

                audit =
                        auditSmall(design);
            }

            results.add(audit);

            PhysicalNetlist selected =
                    audit.selectedNetlist();

            // TEST 1 PER DESIGN

            test(
                    selected.getGateCount()
                    == spec.gates()

                    && selected.getNetCount()
                    == spec.nets()

                    && selected.getPinCount()
                    == spec.pins()

                    && selected.getExternalPinCount()
                    == spec.terminals(),

                    spec.module()

                    + " physical hardware statistics"
            );

            // TEST 2 PER DESIGN

            test(
                    samePhysicalInventory(
                            audit.original(),
                            selected
                    ),

                    spec.module()

                    + " gate and pin identity preservation"
            );

            // TEST 3 PER DESIGN

            test(
                    audit.integrityValid()

                    && audit.shortCircuits() == 0

                    && audit.integrityErrors() == 0,

                    spec.module()

                    + " independent routing integrity"
            );

            // TEST 4 PER DESIGN

            test(
                    audit.selected()
                            .getTotalSinks()
                    == spec.sinks()

                    && audit.selected()
                            .connectedSinks()

                    >= audit.control()
                            .connectedSinks()

                    && audit.selected()
                            .fullyRoutedNets()

                    >= audit.control()
                            .fullyRoutedNets(),

                    spec.module()

                    + " sink accounting and regression protection"
            );

            System.out.println(
                    "\nPERFORMANCE BENCHMARK"
            );

            Performance timing =
                    benchmark(audit);

            performance.add(timing);

            // TEST 5 PER DESIGN

            test(
                    timing.milliseconds()
                            .size() == MEASURED_RUNS

                    && timing.deterministic()

                    && timing.minimum() > 0,

                    spec.module()

                    + " repeated deterministic routing"
            );

            System.out.printf(
                    Locale.US,
                    "Connectivity: %.4f%%%n",
                    audit.connectivity()
            );

            System.out.printf(
                    Locale.US,
                    "Median routing time: %.3f ms%n",
                    timing.median()
            );
        }

        // ==============================================
        // PHASE 3: COMBINED HARDWARE VERIFICATION
        // ==============================================

        System.out.println(
                "\nPHASE 3: COMBINED HARDWARE VERIFICATION"
        );

        test(
                results.size() == 5

                && performance.size() == 5,

                "All five real hardware designs evaluated"
        );

        int totalGates =
                results.stream()

                        .mapToInt(audit ->
                                audit.selectedNetlist()
                                        .getGateCount()
                        )

                        .sum();

        int totalNets =
                results.stream()

                        .mapToInt(audit ->
                                audit.selectedNetlist()
                                        .getNetCount()
                        )

                        .sum();

        int totalPins =
                results.stream()

                        .mapToInt(audit ->
                                audit.selectedNetlist()
                                        .getPinCount()
                        )

                        .sum();

        int totalTerminals =
                results.stream()

                        .mapToInt(audit ->
                                audit.selectedNetlist()
                                        .getExternalPinCount()
                        )

                        .sum();

        long totalArea =
                results.stream()

                        .mapToLong(audit ->
                                area(
                                        audit.selectedNetlist()
                                )
                        )

                        .sum();

        int totalSinks =
                results.stream()

                        .mapToInt(audit ->
                                audit.selected()
                                        .getTotalSinks()
                        )

                        .sum();

        test(
                totalGates == 147

                && totalNets == 174

                && totalPins == 485

                && totalTerminals == 44

                && totalArea == 1290

                && totalSinks == 311,

                "Combined real hardware inventory verified"
        );

        // ==============================================
        // PHASE 4: ACTUAL ALU REPRODUCIBILITY
        // ==============================================

        System.out.println(
                "\nPHASE 4: ALU 55.9184% REPRODUCIBILITY"
        );

        DesignAudit alu =
                results.stream()

                        .filter(audit ->
                                audit.module()
                                        .equals("alu_4bit")
                        )

                        .findFirst()

                        .orElseThrow();

        test(
                alu.control().connectedSinks() == 113

                && alu.control().fullyRoutedNets() == 39

                && alu.selected().connectedSinks() == 137

                && alu.selected().fullyRoutedNets() == 48

                && alu.selected().failedSinks() == 108

                && alu.selected().getOpenNetCount() == 82,

                "Actual V14 and V15 connectivity reproduced"
        );

        test(
                alu.selectedNetlist()
                        .getTotalHPWL() == 3762

                && alu.selected()
                        .wireLength() == 3309

                && alu.selected()
                        .viaCount() == 394

                && alu.movedGates() == 82,

                "Actual V15 physical routing metrics reproduced"
        );

        test(
                alu.gainedSinks()
                - alu.lostSinks() == 24

                && alu.selectedSinks()
                        .size() == 137

                && alu.controlSinks()
                        .size() == 113,

                "ALU gained and lost sink accounting"
        );

        boolean identityReplay =
                stringKeys(
                        alu.controlSinks()
                ).equals(
                        visualData.control()
                                .audit()
                                .connectedPins()
                )

                && stringKeys(
                        alu.selectedSinks()
                ).equals(
                        visualData.selected()
                                .audit()
                                .connectedPins()
                );

        System.out.println(
                "Previous sink identity replay: "

                + (identityReplay
                        ? "MATCHED"
                        : "DIFFERENT")
        );

        // ==============================================
        // PHASE 5: FINAL REPORT EXPORT
        // ==============================================

        System.out.println(
                "\nPHASE 5: FINAL REPORT EXPORT"
        );

        List<Path> exported =
                export(
                        results,
                        performance,
                        identityReplay,
                        elapsed(start)
                );

        test(
                validExports(exported),

                "Five final integration reports exported"
        );

        test(
                reportsUnchanged(
                        protectedReports
                ),

                "All protected V14 and V15 reports unchanged"
        );

        // ==============================================
        // FINAL DEVELOPMENT SUMMARY
        // ==============================================

        System.out.println(
                "\n"
                + createSummary(
                        results,
                        performance,
                        identityReplay,
                        elapsed(start)
                )
        );

        System.out.println(
                "=========================================="
        );

        System.out.println(
                "ALL " + passedTests

                + " PLACEMENT OPTIMIZATION "
                + "INTEGRATION TESTS PASSED!"
        );

        System.out.println(
                "=========================================="
        );

        System.out.println(
                "ALL 5 REAL HARDWARE DESIGNS VERIFIED!"
        );

        System.out.println(
                "COMBINED PHYSICAL GATES: "
                + totalGates
        );

        System.out.println(
                "COMBINED ELECTRICAL NETS: "
                + totalNets
        );

        System.out.println(
                "COMBINED PHYSICAL PINS: "
                + totalPins
        );

        System.out.println(
                "COMBINED CELL AREA: "
                + totalArea
        );

        System.out.println(
                "WARM-UP ROUTING RUNS: "
                + DESIGNS.size() * WARMUP_RUNS
        );

        System.out.println(
                "MEASURED ROUTING RUNS: "
                + DESIGNS.size() * MEASURED_RUNS
        );

        System.out.println(
                "ALU HPWL: 3762"
        );

        System.out.println(
                "ALU REPOSITIONED GATES: 82"
        );

        System.out.println(
                "ALU CONNECTED SINKS: 137 / 245"
        );

        System.out.println(
                "ALU FULLY ROUTED NETS: 48 / 130"
        );

        System.out.println(
                "ALU REMAINING OPEN NETS: 82"
        );

        System.out.printf(
                Locale.US,
                "FINAL ALU CONNECTIVITY: %.4f%%%n",
                alu.connectivity()
        );

        System.out.println(
                "ALU SHORT CIRCUITS: 0"
        );

        System.out.println(
                "ALU INTEGRITY ERRORS: 0"
        );

        System.out.println(
                "INDEPENDENT VALIDATION: PASSED"
        );

        System.out.println(
                "DASHBOARD PNG: VERIFIED"
        );

        System.out.println(
                "PREVIOUS REPORTS: PRESERVED"
        );

        System.out.println(
                "REPORTS EXPORTED: "
                + exported.size()
        );

        for (Path file : exported) {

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
                "\nMANUFACTURING SIGN-OFF: NOT PERFORMED"
        );

        System.out.println(
                "ALU ROUTING COMPLETION: INCOMPLETE"
        );

        System.out.println(
                "\nDAY 16 DEVELOPMENT: 8/8 STEPS COMPLETE"
        );

        System.out.println(
                "SILICONROUTE V15 COMPLETED SUCCESSFULLY!"
        );

        System.out.println(
                "CONGESTION-AWARE PLACEMENT "
                + "AND ROUTING ENGINE READY!"
        );

        System.out.println(
                "=========================================="
        );
    }
}