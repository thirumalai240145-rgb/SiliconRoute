package com.siliconroute.timing;

import java.awt.image.BufferedImage;

import java.nio.file.Files;
import java.nio.file.Path;

import java.security.MessageDigest;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import javax.imageio.ImageIO;

import com.siliconroute.closure.RoutingClosureValidator;

public final class TimingPowerTest {

    private static final Path ROOT = Path.of(
            System.getProperty("user.home"),
            "Documents",
            "SiliconRoute_EDA"
    );

    private static final Path REPORT_DIRECTORY =
            ROOT.resolve("v18_final_reports");

    private static final int WARMUP_RUNS = 1;

    private static final int MEASURED_RUNS = 3;

    private static int passedTests = 0;

    // ==========================================
    // BENCHMARK RESULT MODELS
    // ==========================================

    public record BenchmarkRun(
            String module,
            String mode,
            int run,
            double milliseconds,
            boolean resultMatched
    ) {
    }

    public record BenchmarkStatistics(
            String module,
            String mode,
            int runs,
            double minimum,
            double maximum,
            double average,
            double median
    ) {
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

        if (Double.isNaN(first)
                && Double.isNaN(second)) {

            return true;
        }

        return Double.isFinite(first)
                && Double.isFinite(second)
                && Math.abs(first - second)
                        <= 0.000001
                        * Math.max(
                                1.0,
                                Math.max(
                                        Math.abs(first),
                                        Math.abs(second)
                                )
                        );
    }

    private static boolean roundedMatch(
            double value,
            double reference
    ) {

        return Double.isFinite(value)
                && Math.abs(value - reference)
                        <= 0.011;
    }

    // ==========================================
    // FILE INTEGRITY VERIFICATION
    // ==========================================

    private static String checksum(
            Path path
    ) throws Exception {

        MessageDigest digest =
                MessageDigest.getInstance(
                        "SHA-256"
                );

        return HexFormat.of().formatHex(
                digest.digest(
                        Files.readAllBytes(path)
                )
        );
    }

    private static Map<Path, String> snapshot(
            List<Path> files
    ) throws Exception {

        Map<Path, String> result =
                new LinkedHashMap<>();

        for (Path file : files) {

            result.put(
                    file,
                    checksum(file)
            );
        }

        return result;
    }

    private static boolean filesUnchanged(
            Map<Path, String> original
    ) throws Exception {

        for (var entry : original.entrySet()) {

            if (!Files.isRegularFile(
                    entry.getKey()
                )) {

                return false;
            }

            if (!entry.getValue().equals(
                    checksum(entry.getKey())
                )) {

                return false;
            }
        }

        return true;
    }

    // ==========================================
    // POWER AND TIMING DETERMINISM
    // ==========================================

    private static boolean sameResult(
            DesignQualityAnalyzer.Result reference,
            DesignQualityAnalyzer.Result actual
    ) {

        return reference.moduleName().equals(
                actual.moduleName()
        )
        && reference.mode() == actual.mode()
        && reference.gateCount() == actual.gateCount()
        && reference.netCount() == actual.netCount()
        && reference.cellArea() == actual.cellArea()
        && reference.modeledSinks() == actual.modeledSinks()
        && reference.hasCompletePpa() == actual.hasCompletePpa()
        && close(
                reference.criticalDelayPs(),
                actual.criticalDelayPs()
        )
        && close(
                reference.power().dynamicPowerUw(),
                actual.power().dynamicPowerUw()
        )
        && close(
                reference.power().leakagePowerUw(),
                actual.power().leakagePowerUw()
        )
        && close(
                reference.powerDelayProductAj(),
                actual.powerDelayProductAj()
        )
        && reference.timing()
                .availableEndpointCount()
                == actual.timing()
                        .availableEndpointCount();
    }

    // ==========================================
    // REPEATED PERFORMANCE BENCHMARK
    // ==========================================

    private static BenchmarkStatistics benchmark(
            DesignQualityAnalyzer.Result reference,
            List<BenchmarkRun> allRuns
    ) {

        WireDelayEstimator.Result wire =
                reference.power().wireResult();

        // JVM warm-up.

        for (int index = 0;
                index < WARMUP_RUNS;
                index++) {

            DesignQualityAnalyzer.analyze(
                    wire,
                    reference.mode(),
                    reference.timing().budgetPs()
            );
        }

        double[] times =
                new double[MEASURED_RUNS];

        boolean allMatched = true;

        // Measured executions.

        for (int index = 0;
                index < MEASURED_RUNS;
                index++) {

            long started =
                    System.nanoTime();

            DesignQualityAnalyzer.Result actual =
                    DesignQualityAnalyzer.analyze(
                            wire,
                            reference.mode(),
                            reference.timing().budgetPs()
                    );

            double elapsed =
                    (System.nanoTime() - started)
                            / 1_000_000.0;

            times[index] = elapsed;

            boolean matched =
                    sameResult(reference, actual);

            allMatched &= matched;

            allRuns.add(
                    new BenchmarkRun(
                            reference.moduleName(),
                            reference.mode().name(),
                            index + 1,
                            elapsed,
                            matched
                    )
            );
        }

        Arrays.sort(times);

        double average = Arrays.stream(times)
                .average()
                .orElseThrow();

        double median;

        if (times.length % 2 == 0) {

            median = (
                    times[times.length / 2 - 1]
                    + times[times.length / 2]
            ) / 2.0;

        } else {

            median =
                    times[times.length / 2];
        }

        test(
                reference.moduleName()
                        + " "
                        + reference.mode()
                        + " deterministic benchmark",
                allMatched
                && times[0] >= 0
                && average >= times[0]
                && average <= times[times.length - 1]
        );

        return new BenchmarkStatistics(
                reference.moduleName(),
                reference.mode().name(),
                times.length,
                times[0],
                times[times.length - 1],
                average,
                median
        );
    }

    // ==========================================
    // CSV UTILITIES
    // ==========================================

    private static void csv(
            StringBuilder text,
            Object... fields
    ) {

        for (int index = 0;
                index < fields.length;
                index++) {

            if (index > 0) {

                text.append(',');
            }

            Object field = fields[index];

            String value;

            if (field instanceof Double number
                    && !Double.isFinite(number)) {

                value = "";

            } else {

                value = String.valueOf(field);
            }

            text.append('"')
                    .append(
                            value.replace("\"", "\"\"")
                    )
                    .append('"');
        }

        text.append('\n');
    }

    private static void qualityRow(
            StringBuilder text,
            DesignQualityAnalyzer.Result result
    ) {

        csv(
                text,

                result.moduleName(),

                result.mode(),

                result.gateCount(),

                result.netCount(),

                result.pinCount(),

                result.cellArea(),

                result.dieArea(),

                result.utilizationPercent(),

                result.criticalDelayPs(),

                result.estimatedFrequencyGHz(),

                result.timing().worstOutputSlackPs(),

                result.power().dynamicPowerUw(),

                result.power().leakagePowerUw(),

                result.power().totalPowerUw(),

                result.powerDelayProductAj(),

                result.areaDelayProduct(),

                result.modeledSinks(),

                result.totalSinks(),

                result.routingConnectivityPercent(),

                result.timingCoveragePercent(),

                result.status()
        );
    }

    // ==========================================
    // FINAL REPORT EXPORT
    // ==========================================

    private static void exportReports(
            TimingPowerVisualizer.Data data,
            List<BenchmarkRun> runs,
            List<BenchmarkStatistics> statistics,
            Map<Path, String> previousFiles
    ) throws Exception {

        Files.createDirectories(REPORT_DIRECTORY);

        var logicalAlu =
                data.logicalResults()
                        .get("alu_4bit");

        var routedAlu =
                data.routedAlu();

        // REPORT 1: FINAL V18 SUMMARY

        StringBuilder summary = new StringBuilder();

        summary.append(
                "==========================================\n"
        );

        summary.append(
                "SILICONROUTE V18 - FINAL INTEGRATION REPORT\n"
        );

        summary.append(
                "==========================================\n"
        );

        summary.append(
                "\nREAL HARDWARE DESIGNS: 5\n"
        );

        summary.append(
                "PHYSICAL CELLS: 147\n"
        );

        summary.append(
                "ELECTRICAL NETS: 174\n"
        );

        summary.append(
                "PHYSICAL PINS: 485\n"
        );

        summary.append(
                "TOTAL CELL AREA: 1290\n"
        );

        summary.append(
                "\nALU LOGICAL MODEL\n"
        );

        summary.append(
                "------------------------------------------\n"
        );

        summary.append(
                DesignQualityAnalyzer.createSummary(
                        logicalAlu
                )
        );

        summary.append(
                "\nALU ROUTED RESOURCE MODEL\n"
        );

        summary.append(
                "------------------------------------------\n"
        );

        summary.append(
                DesignQualityAnalyzer.createSummary(
                        routedAlu
                )
        );

        summary.append(
                "\nPERFORMANCE BENCHMARK\n"
        );

        summary.append(
                "------------------------------------------\n"
        );

        summary.append(
                "Warm-up runs per case: "
                + WARMUP_RUNS
                + "\n"
        );

        summary.append(
                "Measured runs per case: "
                + MEASURED_RUNS
                + "\n"
        );

        summary.append(
                "Measured cases: "
                + statistics.size()
                + "\n"
        );

        summary.append(
                "Measured executions: "
                + runs.size()
                + "\n"
        );

        summary.append(
                "Scope: STA, power estimation and PPA "
                + "aggregation using prepared wire models.\n"
        );

        summary.append(
                "Import, routing, graph construction, "
                + "wire extraction and GUI excluded.\n"
        );

        for (var entry : statistics) {

            summary.append(
                    String.format(
                            Locale.US,
                            "%s | %s | Min=%.4f ms"
                            + " | Max=%.4f ms"
                            + " | Average=%.4f ms"
                            + " | Median=%.4f ms%n",
                            entry.module(),
                            entry.mode(),
                            entry.minimum(),
                            entry.maximum(),
                            entry.average(),
                            entry.median()
                    )
            );
        }

        summary.append(
                "\nMODEL LIMITATIONS\n"
        );

        summary.append(
                "Abstract timing and capacitance models.\n"
        );

        summary.append(
                "Assumed switching activity.\n"
        );

        summary.append(
                "Actual ALU routing: INCOMPLETE.\n"
        );

        summary.append(
                "Full physical PPA sign-off: NOT PERFORMED.\n"
        );

        Files.writeString(
                REPORT_DIRECTORY.resolve(
                        "v18_final_test_summary.txt"
                ),
                summary
        );

        // REPORT 2: CROSS DESIGN PPA COMPARISON

        StringBuilder comparison = new StringBuilder(

                "Module,Mode,Gates,Nets,Pins,"
                + "Cell_Area,Die_Area,Utilization_Percent,"
                + "Critical_Delay_ps,Estimated_Frequency_GHz,"
                + "Worst_Available_Slack_ps,"
                + "Dynamic_Power_uW,Leakage_uW,"
                + "Power_Subtotal_uW,PDP_aJ,ADP,"
                + "Modeled_Sinks,Total_Sinks,"
                + "Actual_Routing_Percent,"
                + "Timing_Coverage_Percent,Status\n"
        );

        for (var result :
                data.logicalResults().values()) {

            qualityRow(
                    comparison,
                    result
            );
        }

        qualityRow(
                comparison,
                routedAlu
        );

        Files.writeString(
                REPORT_DIRECTORY.resolve(
                        "v18_cross_design_ppa.csv"
                ),
                comparison
        );

        // REPORT 3: RAW BENCHMARK RUNS

        StringBuilder rawRuns = new StringBuilder(
                "Module,Mode,Run,Elapsed_ms,Result_Matched\n"
        );

        for (var run : runs) {

            csv(
                    rawRuns,
                    run.module(),
                    run.mode(),
                    run.run(),
                    run.milliseconds(),
                    run.resultMatched()
            );
        }

        Files.writeString(
                REPORT_DIRECTORY.resolve(
                        "v18_performance_runs.csv"
                ),
                rawRuns
        );

        // REPORT 4: PERFORMANCE STATISTICS

        StringBuilder performance = new StringBuilder(
                "Module,Mode,Measured_Runs,"
                + "Minimum_ms,Maximum_ms,"
                + "Average_ms,Median_ms\n"
        );

        for (var entry : statistics) {

            csv(
                    performance,
                    entry.module(),
                    entry.mode(),
                    entry.runs(),
                    entry.minimum(),
                    entry.maximum(),
                    entry.average(),
                    entry.median()
            );
        }

        Files.writeString(
                REPORT_DIRECTORY.resolve(
                        "v18_performance_statistics.csv"
                ),
                performance
        );

        // REPORT 5: PREVIOUS FILE INTEGRITY

        StringBuilder manifest = new StringBuilder(
                "Previous_File,Original_SHA256,"
                + "Final_SHA256,Unchanged\n"
        );

        for (var entry : previousFiles.entrySet()) {

            String current =
                    checksum(entry.getKey());

            csv(
                    manifest,
                    ROOT.relativize(entry.getKey()),
                    entry.getValue(),
                    current,
                    entry.getValue().equals(current)
            );
        }

        Files.writeString(
                REPORT_DIRECTORY.resolve(
                        "v18_previous_artifact_manifest.csv"
                ),
                manifest
        );
    }

    // ==========================================
    // MAIN FINAL INTEGRATION TEST
    // ==========================================

    public static void main(
            String[] args
    ) throws Exception {

        Locale.setDefault(Locale.US);

        passedTests = 0;

        long started =
                System.nanoTime();

        System.out.println(
                "=========================================="
        );

        System.out.println(
                "SILICONROUTE V18 - FINAL INTEGRATION TEST"
        );

        System.out.println(
                "DAY 19 - STEP 8"
        );

        System.out.println(
                "=========================================="
        );

        // Preserve previous reports.

        List<Path> protectedFiles = List.of(

                ROOT.resolve(
                        "v17_final_reports/"
                        + "v17_final_test_summary.txt"
                ),

                ROOT.resolve(
                        "power_estimation_reports/"
                        + "power_summary.txt"
                ),

                ROOT.resolve(
                        "design_quality_reports/"
                        + "ppa_summary.txt"
                ),

                ROOT.resolve(
                        "timing_power_visuals/"
                        + "alu_timing_power_dashboard.png"
                )
        );

        for (Path file : protectedFiles) {

            if (!Files.isRegularFile(file)) {

                throw new IllegalStateException(
                        "Required previous report is missing: "
                        + file
                );
            }
        }

        Map<Path, String> previousFiles =
                snapshot(protectedFiles);

        TimingPowerVisualizer.Data data =
                TimingPowerVisualizer.loadData();

        String[] modules = {

                "simple_and",

                "half_adder",

                "full_adder",

                "ripple_carry_adder",

                "alu_4bit"
        };

        int[] expectedGates = {

                1, 2, 5, 20, 119
        };

        int[] expectedNets = {

                3, 4, 8, 29, 130
        };

        int[] expectedPins = {

                6, 10, 20, 74, 375
        };

        int[] expectedSinks = {

                3, 6, 12, 45, 245
        };

        int[] expectedOutputs = {

                1, 2, 2, 5, 7
        };

        long[] expectedAreas = {

                9, 24, 48, 192, 1017
        };

        // Actual rounded references from V18 dashboard.

        double[] expectedDelay = {

                24.12,

                37.50,

                77.12,

                205.48,

                385.32
        };

        double[] expectedPower = {

                1.64,

                4.43,

                9.43,

                38.46,

                337.27
        };

        int totalGates = 0;

        int totalNets = 0;

        int totalPins = 0;

        int totalSinks = 0;

        long totalArea = 0;

        long totalArcs = 0;

        // ======================================
        // PHASE 1: ALL FIVE REAL HARDWARE DESIGNS
        // ======================================

        System.out.println(
                "\nPHASE 1: REAL HARDWARE INTEGRATION"
        );

        for (int index = 0;
                index < modules.length;
                index++) {

            String module =
                    modules[index];

            var result = data.logicalResults()
                    .get(module);

            TimingGraph graph =
                    result.graph();

            totalGates += result.gateCount();

            totalNets += result.netCount();

            totalPins += result.pinCount();

            totalSinks += result.totalSinks();

            totalArea += result.cellArea();

            totalArcs += graph.arcCount();

            // TEST 1

            test(
                    module + " hardware inventory",
                    module.equals(result.moduleName())
                    && result.gateCount()
                            == expectedGates[index]
                    && result.netCount()
                            == expectedNets[index]
                    && result.pinCount()
                            == expectedPins[index]
            );

            // TEST 2

            test(
                    module + " electrical sink coverage",
                    result.totalSinks()
                            == expectedSinks[index]
                    && result.modeledSinks()
                            == expectedSinks[index]
            );

            // TEST 3

            test(
                    module + " timing graph accounting",
                    graph.nodeCount()
                            == expectedPins[index]
                    && graph.cellArcCount()
                            == expectedGates[index] * 2L
                    && graph.netArcCount()
                            == expectedSinks[index]
                    && graph.arcCount()
                            == graph.cellArcCount()
                            + graph.netArcCount()
            );

            // TEST 4

            test(
                    module + " acyclic timing topology",
                    graph.isTopologicallyValid()
                    && graph.allOutputsLogicallyReachable()
            );

            // TEST 5

            test(
                    module + " area accounting",
                    result.cellArea()
                            == expectedAreas[index]
                    && result.freeArea() >= 0
                    && result.utilizationPercent() > 0
                    && result.utilizationPercent() <= 100
            );

            // TEST 6

            test(
                    module + " logical timing recurrence",
                    result.timing()
                            .hasCompleteEndpointTiming()
                    && result.timing()
                            .availableEndpointCount()
                            == expectedOutputs[index]
                    && StaticTimingAnalyzer
                            .verifyRecurrence(
                                    result.timing()
                            )
            );

            // TEST 7

            test(
                    module + " critical path integrity",
                    result.timing()
                            .criticalPath()
                            .isPresent()
                    && StaticTimingAnalyzer
                            .verifyCriticalPath(
                                    result.timing()
                            )
            );

            // TEST 8

            test(
                    module + " power accounting",
                    PowerEstimator.verifyPowerAccounting(
                            result.power()
                    )
            );

            // TEST 9

            test(
                    module + " combined PPA accounting",
                    result.hasCompletePpa()
                    && DesignQualityAnalyzer
                            .verifyQualityAccounting(result)
            );

            // TEST 10

            test(
                    module + " V18 numerical reference",
                    roundedMatch(
                            result.criticalDelayPs(),
                            expectedDelay[index]
                    )
                    && roundedMatch(
                            result.power().totalPowerUw(),
                            expectedPower[index]
                    )
            );
        }

        test(
                "Combined five-design hardware inventory",
                totalGates == 147
                && totalNets == 174
                && totalPins == 485
                && totalSinks == 311
                && totalArea == 1290
                && totalArcs == 605
        );

        // ======================================
        // PHASE 2: ACTUAL ALU REGRESSION
        // ======================================

        System.out.println(
                "\nPHASE 2: ACTUAL ALU REGRESSION TESTS"
        );

        var logicalAlu =
                data.logicalResults()
                        .get("alu_4bit");

        var routedAlu =
                data.routedAlu();

        var wire =
                routedAlu.power().wireResult();

        test(
                "Actual ALU 195 connected sinks",
                routedAlu.modeledSinks() == 195
                && routedAlu.totalSinks() == 245
                && close(
                        routedAlu.routingConnectivityPercent(),
                        195.0 * 100.0 / 245.0
                )
        );

        test(
                "Actual 50 missing sink timing arcs",
                routedAlu.disconnectedSinks() == 50
                && routedAlu.timing().missingArcCount() == 50
        );

        test(
                "Physical timing arc status accounting",
                routedAlu.graph().count(
                        TimingGraph.RouteStatus
                                .CONNECTED_IN_V17
                ) == 195
                && routedAlu.graph().count(
                        TimingGraph.RouteStatus
                                .OPEN_IN_V17
                ) == 50
        );

        test(
                "Actual ALU die and physical area",
                routedAlu.dieWidth() == 64
                && routedAlu.dieHeight() == 45
                && routedAlu.dieArea() == 2880
                && routedAlu.cellArea() == 1017
                && close(
                        routedAlu.utilizationPercent(),
                        35.3125
                )
        );

        test(
                "Actual ALU routed geometry",
                wire.totalRoutedWireLength() == 5017
                && wire.totalRoutedVias() == 686
        );

        test(
                "Actual routed capacitance and modeled power",
                close(
                        routedAlu.power().wireCapacitanceFf(),
                        1106.3
                )
                && close(
                        routedAlu.power().wireDynamicUw(),
                        221.26
                )
        );

        test(
                "Logical receiver capacitance and leakage",
                close(
                        logicalAlu.power()
                                .receiverCapacitanceFf(),
                        289.4
                )
                && close(
                        logicalAlu.power()
                                .leakagePowerUw(),
                        8.27
                )
        );

        test(
                "Actual logical ALU power components",
                close(
                        logicalAlu.power()
                                .receiverDynamicUw(),
                        57.88
                )
                && close(
                        logicalAlu.power()
                                .wireDynamicUw(),
                        271.12
                )
                && close(
                        logicalAlu.power()
                                .totalPowerUw(),
                        337.27
                )
        );

        test(
                "Full-cell leakage preserved in routed model",
                close(
                        logicalAlu.power().leakagePowerUw(),
                        routedAlu.power().leakagePowerUw()
                )
        );

        test(
                "Incomplete routed PPA classification",
                !routedAlu.hasCompletePpa()
                && routedAlu.status().equals(
                        "INCOMPLETE_ROUTED_PPA"
                )
        );

        test(
                "Unavailable physical PPA metrics withheld",
                Double.isNaN(
                        routedAlu.criticalDelayPs()
                )
                && Double.isNaN(
                        routedAlu.estimatedFrequencyGHz()
                )
                && Double.isNaN(
                        routedAlu.powerDelayProductAj()
                )
        );

        test(
                "Actual ALU logical delay and slack",
                logicalAlu.timing()
                        .availableEndpointCount() == 7
                && roundedMatch(
                        logicalAlu.criticalDelayPs(),
                        385.32
                )
                && roundedMatch(
                        logicalAlu.timing()
                                .worstOutputSlackPs(),
                        614.68
                )
        );

        // ======================================
        // PHASE 3: INDEPENDENT ROUTING VALIDATION
        // ======================================

        System.out.println(
                "\nPHASE 3: ROUTING AND ARTIFACT VALIDATION"
        );

        var originalV17 =
                RoutingClosureValidator.loadData();

        var independent =
                RoutingClosureValidator.validate(
                        originalV17.access(),
                        data.aluPaths(),
                        false
                );

        test(
                "Independent V17 routing integrity",
                independent.integrityPassed()
                && independent.connectedSinks() == 195
                && independent.completeNets() == 96
                && independent.openNets() == 34
        );

        test(
                "Previous reports and visualization available",
                previousFiles.size() == 4
        );

        Path png = ROOT.resolve(
                "timing_power_visuals/"
                + "alu_timing_power_dashboard.png"
        );

        BufferedImage dashboard =
                ImageIO.read(png.toFile());

        test(
                "Existing dashboard PNG resolution",
                dashboard != null
                && dashboard.getWidth() == 2400
                && dashboard.getHeight() == 1800
        );

        // ======================================
        // PHASE 4: PERFORMANCE BENCHMARK
        // ======================================

        System.out.println(
                "\nPHASE 4: REPEATED PERFORMANCE BENCHMARK"
        );

        List<BenchmarkRun> runs =
                new ArrayList<>();

        List<BenchmarkStatistics> statistics =
                new ArrayList<>();

        for (var result :
                data.logicalResults().values()) {

            statistics.add(
                    benchmark(
                            result,
                            runs
                    )
            );
        }

        statistics.add(
                benchmark(
                        routedAlu,
                        runs
                )
        );

        test(
                "All measured benchmark executions completed",
                runs.size() == 18
                && statistics.size() == 6
                && runs.stream().allMatch(
                        BenchmarkRun::resultMatched
                )
        );

        // ======================================
        // BENCHMARK CONSOLE REPORT
        // ======================================

        System.out.println(
                "\n=========================================="
        );

        System.out.println(
                "TIMING AND POWER PERFORMANCE STATISTICS"
        );

        System.out.println(
                "=========================================="
        );

        for (var entry : statistics) {

            System.out.printf(

                    "%s | %s%n"
                    + "Min: %.4f ms%n"
                    + "Max: %.4f ms%n"
                    + "Average: %.4f ms%n"
                    + "Median: %.4f ms%n%n",

                    entry.module(),

                    entry.mode(),

                    entry.minimum(),

                    entry.maximum(),

                    entry.average(),

                    entry.median()
            );
        }

        // ======================================
        // PHASE 5: PREVIOUS FILE PRESERVATION
        // ======================================

        System.out.println(
                "PHASE 5: PREVIOUS FILE PRESERVATION"
        );

        test(
                "Previous report checksums preserved",
                filesUnchanged(previousFiles)
        );

        // ======================================
        // PHASE 6: FINAL RELEASE REPORTS
        // ======================================

        System.out.println(
                "\nPHASE 6: FINAL REPORT EXPORT"
        );

        exportReports(
                data,
                runs,
                statistics,
                previousFiles
        );

        String[] exportedFiles = {

                "v18_final_test_summary.txt",

                "v18_cross_design_ppa.csv",

                "v18_performance_runs.csv",

                "v18_performance_statistics.csv",

                "v18_previous_artifact_manifest.csv"
        };

        boolean exportsValid = true;

        for (String file : exportedFiles) {

            Path path =
                    REPORT_DIRECTORY.resolve(file);

            boolean valid =
                    Files.isRegularFile(path)
                    && Files.size(path) > 0;

            exportsValid &= valid;

            if (valid) {

                System.out.println(
                        "EXPORTED: " + file
                );
            }
        }

        test(
                "All five final V18 reports exported",
                exportsValid
                && filesUnchanged(previousFiles)
        );

        // ======================================
        // FINAL V18 RELEASE SUMMARY
        // ======================================

        System.out.println(
                "\n=========================================="
        );

        System.out.printf(
                "ALL %d V18 INTEGRATION TESTS PASSED!%n",
                passedTests
        );

        System.out.println(
                "=========================================="
        );

        System.out.println(
                "ALL FIVE REAL HARDWARE DESIGNS VERIFIED!"
        );

        System.out.println(
                "PHYSICAL CELLS: " + totalGates
        );

        System.out.println(
                "ELECTRICAL NETS: " + totalNets
        );

        System.out.println(
                "PHYSICAL PINS: " + totalPins
        );

        System.out.println(
                "TIMING ARCS: " + totalArcs
        );

        System.out.println(
                "TOTAL CELL AREA: " + totalArea
        );

        System.out.println(
                "\nACTUAL ALU LOGICAL MODEL RESULTS"
        );

        System.out.println(
                "------------------------------------------"
        );

        System.out.printf(
                "Critical delay: %.2f ps%n",
                logicalAlu.criticalDelayPs()
        );

        System.out.printf(
                "Estimated reciprocal delay frequency: "
                + "%.4f GHz%n",
                logicalAlu.estimatedFrequencyGHz()
        );

        System.out.printf(
                "Worst output slack: %.2f ps%n",
                logicalAlu.timing()
                        .worstOutputSlackPs()
        );

        System.out.printf(
                "Modeled dynamic power: %.2f uW%n",
                logicalAlu.power()
                        .dynamicPowerUw()
        );

        System.out.printf(
                "Modeled leakage: %.2f uW%n",
                logicalAlu.power()
                        .leakagePowerUw()
        );

        System.out.printf(
                "Modeled total power: %.2f uW%n",
                logicalAlu.power()
                        .totalPowerUw()
        );

        System.out.printf(
                "Power-delay product: %.2f aJ%n",
                logicalAlu.powerDelayProductAj()
        );

        System.out.printf(
                "Die utilization: %.4f%%%n",
                logicalAlu.utilizationPercent()
        );

        System.out.println(
                "\nACTUAL PHYSICAL ROUTING RESULTS"
        );

        System.out.println(
                "------------------------------------------"
        );

        System.out.printf(
                "Connectivity: %.4f%%%n",
                routedAlu.routingConnectivityPercent()
        );

        System.out.println(
                "Connected sinks: "
                + routedAlu.modeledSinks()
                + " / "
                + routedAlu.totalSinks()
        );

        System.out.println(
                "Disconnected sinks: "
                + routedAlu.disconnectedSinks()
        );

        System.out.println(
                "Independent routing integrity: PASSED"
        );

        System.out.println(
                "Routing completion: INCOMPLETE"
        );

        System.out.println(
                "Full physical PPA: NOT AVAILABLE"
        );

        System.out.println(
                "\nFINAL VERIFICATION"
        );

        System.out.println(
                "------------------------------------------"
        );

        System.out.println(
                "TIMING MODEL: VERIFIED"
        );

        System.out.println(
                "POWER MODEL: VERIFIED"
        );

        System.out.println(
                "PPA ACCOUNTING: VERIFIED"
        );

        System.out.println(
                "18 MEASURED BENCHMARKS: COMPLETED"
        );

        System.out.println(
                "PREVIOUS REPORT FILES: PRESERVED"
        );

        System.out.println(
                "DASHBOARD EXPORT: 2400 x 1800 VERIFIED"
        );

        System.out.println(
                "FINAL REPORTS EXPORTED: 5"
        );

        System.out.println(
                "REPORT DIRECTORY: "
                + REPORT_DIRECTORY
        );

        System.out.printf(
                "TOTAL EXECUTION TIME: %.4f seconds%n",
                (System.nanoTime() - started)
                        / 1_000_000_000.0
        );

        System.out.println(
                "MANUFACTURING SIGN-OFF: NOT PERFORMED"
        );

        System.out.println(
                "\n=========================================="
        );

        System.out.println(
                "DAY 19 - ALL 8 STEPS COMPLETE!"
        );

        System.out.println(
                "SILICONROUTE V18 COMPLETED!"
        );

        System.out.println(
                "=========================================="
        );

        System.out.println(
                "NEXT: DAY 20 - SILICONROUTE V19"
        );

        System.out.println(
                "UNIFIED EDA STUDIO AND FINAL PROJECT RELEASE"
        );

        System.out.println(
                "=========================================="
        );
    }
}