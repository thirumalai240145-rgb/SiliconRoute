package com.siliconroute.studio;

import java.awt.image.BufferedImage;

import java.nio.file.Files;
import java.nio.file.Path;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

import javax.imageio.ImageIO;

import com.siliconroute.timing.DesignQualityAnalyzer;
import com.siliconroute.timing.TimingPowerVisualizer;

public final class StudioProjectCatalog {

    private static final Path ROOT = Path.of(
            System.getProperty("user.home"),
            "Documents",
            "SiliconRoute_EDA"
    );

    private static final Path REPORT_DIRECTORY =
            ROOT.resolve("studio_catalog_reports");

    private static int passedTests = 0;

    // ==========================================
    // ARTIFACT TYPES
    // ==========================================

    public enum ArtifactType {

        YOSYS_NETLIST,

        TEXT_REPORT,

        CSV_REPORT,

        PNG_VISUALIZATION
    }

    // ==========================================
    // HARDWARE DESIGN SUMMARY
    // ==========================================

    public record DesignSummary(
            String module,
            int gates,
            int nets,
            int pins,
            int totalSinks,
            long cellArea,
            long dieArea,
            double utilizationPercent,
            double logicalDelayPs,
            double logicalPowerUw,
            double estimatedFrequencyGHz,
            double actualRoutingPercent,
            int connectedSinks
    ) {

        public boolean hasActualRoutingData() {

            return Double.isFinite(
                    actualRoutingPercent
            );
        }

        public int disconnectedSinks() {

            if (!hasActualRoutingData()) {

                return -1;
            }

            return totalSinks - connectedSinks;
        }

        public String routingStatus() {

            if (!hasActualRoutingData()) {

                return "NOT_LOADED";
            }

            if (connectedSinks == totalSinks) {

                return "COMPLETE";
            }

            return "INCOMPLETE";
        }
    }

    // ==========================================
    // PROJECT ARTIFACT
    // ==========================================

    public record Artifact(
            String group,
            String name,
            ArtifactType type,
            Path relativePath,
            long bytes
    ) {

        public Path resolve(Path root) {

            return root.resolve(relativePath)
                    .normalize();
        }

        public double kilobytes() {

            return bytes / 1024.0;
        }
    }

    // ==========================================
    // IMMUTABLE STUDIO CATALOG
    // ==========================================

    public record Catalog(
            Path root,

            Map<String, DesignSummary> designs,

            List<Artifact> artifacts,

            TimingPowerVisualizer.Data timingData
    ) {

        public Catalog {

            designs = Collections.unmodifiableMap(
                    new LinkedHashMap<>(designs)
            );

            artifacts = List.copyOf(artifacts);
        }

        public int totalGates() {

            return designs.values()
                    .stream()
                    .mapToInt(DesignSummary::gates)
                    .sum();
        }

        public int totalNets() {

            return designs.values()
                    .stream()
                    .mapToInt(DesignSummary::nets)
                    .sum();
        }

        public int totalPins() {

            return designs.values()
                    .stream()
                    .mapToInt(DesignSummary::pins)
                    .sum();
        }

        public int totalSinks() {

            return designs.values()
                    .stream()
                    .mapToInt(DesignSummary::totalSinks)
                    .sum();
        }

        public long totalCellArea() {

            return designs.values()
                    .stream()
                    .mapToLong(DesignSummary::cellArea)
                    .sum();
        }

        public long count(ArtifactType type) {

            return artifacts.stream()
                    .filter(
                            artifact ->
                                    artifact.type() == type
                    )
                    .count();
        }

        public long totalArtifactBytes() {

            return artifacts.stream()
                    .mapToLong(Artifact::bytes)
                    .sum();
        }

        public Optional<Artifact> findArtifact(
                String relativePath
        ) {

            Path requested =
                    Path.of(relativePath).normalize();

            return artifacts.stream()
                    .filter(
                            artifact ->
                                    artifact.relativePath()
                                            .equals(requested)
                    )
                    .findFirst();
        }

        public List<Artifact> artifactsByGroup(
                String group
        ) {

            return artifacts.stream()
                    .filter(
                            artifact ->
                                    artifact.group().equals(group)
                    )
                    .toList();
        }
    }

    // ==========================================
    // SUPPORTED REPORT DIRECTORIES
    // ==========================================

    private static final String[] REPORT_FOLDERS = {

            "benchmark_reports",

            "conflict_reports",

            "congestion_history_reports",

            "net_priority_reports",

            "ripup_reports",

            "adaptive_reports",

            "negotiated_reports",

            "optimization_visuals",

            "placement_congestion_reports",

            "placement_cost_reports",

            "placement_routing_reports",

            "joint_optimization_reports",

            "placement_optimization_visuals",

            "v15_final_reports",

            "pin_access_reports",

            "pin_escape_reports",

            "routing_resource_reports",

            "access_netlist_reports",

            "access_routing_reports",

            "resource_optimization_reports",

            "closure_analysis_reports",

            "negotiated_demand_reports",

            "closure_negotiation_reports",

            "multi_net_recovery_reports",

            "closure_optimizer_reports",

            "closure_validation_reports",

            "closure_visuals",

            "v17_final_reports",

            "timing_library_reports",

            "timing_graph_reports",

            "wire_delay_reports",

            "static_timing_reports",

            "power_estimation_reports",

            "design_quality_reports",

            "timing_power_visuals",

            "v18_final_reports"
    };

    // ==========================================
    // ARTIFACT DISCOVERY
    // ==========================================

    private static ArtifactType detectType(
            Path file
    ) {

        String name = file.getFileName()
                .toString()
                .toLowerCase(Locale.US);

        if (name.endsWith(".json")) {

            return ArtifactType.YOSYS_NETLIST;
        }

        if (name.endsWith(".txt")) {

            return ArtifactType.TEXT_REPORT;
        }

        if (name.endsWith(".csv")) {

            return ArtifactType.CSV_REPORT;
        }

        if (name.endsWith(".png")) {

            return ArtifactType.PNG_VISUALIZATION;
        }

        return null;
    }

    private static void registerArtifact(
            Map<Path, Artifact> artifacts,
            String group,
            Path file
    ) throws Exception {

        if (!Files.isRegularFile(file)) {

            return;
        }

        ArtifactType type =
                detectType(file);

        if (type == null) {

            return;
        }

        long size =
                Files.size(file);

        if (size <= 0) {

            return;
        }

        Path relative = ROOT.relativize(
                file
        ).normalize();

        Artifact artifact = new Artifact(

                group,

                file.getFileName().toString(),

                type,

                relative,

                size
        );

        artifacts.put(
                relative,
                artifact
        );
    }

    private static List<Artifact> discoverArtifacts(
            List<String> modules
    ) throws Exception {

        Map<Path, Artifact> artifacts =
                new LinkedHashMap<>();

        // Actual five Yosys JSON files.

        for (String module : modules) {

            registerArtifact(
                    artifacts,
                    "Yosys netlists",
                    ROOT.resolve(
                            module + ".json"
                    )
            );
        }

        // Existing project report folders.

        for (String folder : REPORT_FOLDERS) {

            Path directory =
                    ROOT.resolve(folder);

            if (!Files.isDirectory(directory)) {

                continue;
            }

            try (var files = Files.list(directory)) {

                List<Path> sorted = files
                        .filter(Files::isRegularFile)
                        .sorted()
                        .toList();

                for (Path file : sorted) {

                    registerArtifact(
                            artifacts,
                            folder,
                            file
                    );
                }
            }
        }

        return new ArrayList<>(
                artifacts.values()
        );
    }

    // ==========================================
    // MAIN CATALOG LOADER
    // ==========================================

    public static Catalog load() throws Exception {

        TimingPowerVisualizer.Data timingData =
                TimingPowerVisualizer.loadData();

        Map<String, DesignSummary> designs =
                new LinkedHashMap<>();

        for (var result :
                timingData.logicalResults().values()) {

            double actualRouting =
                    Double.NaN;

            int connectedSinks = -1;

            if (result.moduleName().equals("alu_4bit")) {

                actualRouting =
                        timingData.routedAlu()
                                .routingConnectivityPercent();

                connectedSinks =
                        timingData.routedAlu()
                                .modeledSinks();
            }

            DesignSummary summary = new DesignSummary(

                    result.moduleName(),

                    result.gateCount(),

                    result.netCount(),

                    result.pinCount(),

                    result.totalSinks(),

                    result.cellArea(),

                    result.dieArea(),

                    result.utilizationPercent(),

                    result.criticalDelayPs(),

                    result.power().totalPowerUw(),

                    result.estimatedFrequencyGHz(),

                    actualRouting,

                    connectedSinks
            );

            designs.put(
                    result.moduleName(),
                    summary
            );
        }

        List<Artifact> artifacts =
                discoverArtifacts(
                        new ArrayList<>(
                                designs.keySet()
                        )
                );

        return new Catalog(

                ROOT,

                designs,

                artifacts,

                timingData
        );
    }

    // ==========================================
    // FORMATTING
    // ==========================================

    private static String format(
            double value
    ) {

        if (!Double.isFinite(value)) {

            return "N/A";
        }

        return String.format(
                Locale.US,
                "%.4f",
                value
        );
    }

    // ==========================================
    // CSV UTILITY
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

            Object field =
                    fields[index];

            String value;

            if (field instanceof Double number
                    && !Double.isFinite(number)) {

                value = "";

            } else {

                value = String.valueOf(field);
            }

            text.append('"')
                    .append(
                            value.replace(
                                    "\"",
                                    "\"\""
                            )
                    )
                    .append('"');
        }

        text.append('\n');
    }

    // ==========================================
    // PROJECT SUMMARY
    // ==========================================

    public static String createSummary(
            Catalog catalog
    ) {

        StringBuilder text =
                new StringBuilder();

        text.append(

                "==========================================\n"

                + "SILICONROUTE V19 - STUDIO PROJECT CATALOG\n"

                + "==========================================\n"
        );

        text.append("Project directory: ")
                .append(catalog.root())
                .append('\n');

        text.append("Hardware designs: ")
                .append(catalog.designs().size())
                .append('\n');

        text.append("Combined gates: ")
                .append(catalog.totalGates())
                .append('\n');

        text.append("Combined nets: ")
                .append(catalog.totalNets())
                .append('\n');

        text.append("Combined pins: ")
                .append(catalog.totalPins())
                .append('\n');

        text.append("Combined sinks: ")
                .append(catalog.totalSinks())
                .append('\n');

        text.append("Combined cell area: ")
                .append(catalog.totalCellArea())
                .append('\n');

        text.append("\nHARDWARE DESIGNS\n");

        text.append("------------------------------------------\n");

        for (DesignSummary design :
                catalog.designs().values()) {

            text.append(
                    String.format(
                            Locale.US,
                            "%-22s | Gates=%3d | Nets=%3d"
                            + " | Delay=%s ps"
                            + " | Power=%s uW%n",

                            design.module(),

                            design.gates(),

                            design.nets(),

                            format(
                                    design.logicalDelayPs()
                            ),

                            format(
                                    design.logicalPowerUw()
                            )
                    )
            );
        }

        DesignSummary alu =
                catalog.designs()
                        .get("alu_4bit");

        text.append("\nALU REFERENCE RESULTS\n");

        text.append("------------------------------------------\n");

        text.append("Logical critical delay: ")
                .append(
                        format(
                                alu.logicalDelayPs()
                        )
                )
                .append(" ps\n");

        text.append("Logical modeled power: ")
                .append(
                        format(
                                alu.logicalPowerUw()
                        )
                )
                .append(" uW\n");

        text.append("Actual routing connectivity: ")
                .append(
                        format(
                                alu.actualRoutingPercent()
                        )
                )
                .append("%\n");

        text.append("Connected sinks: ")
                .append(alu.connectedSinks())
                .append(" / ")
                .append(alu.totalSinks())
                .append('\n');

        text.append("Routing status: ")
                .append(alu.routingStatus())
                .append('\n');

        text.append("\nDISCOVERED PROJECT ARTIFACTS\n");

        text.append("------------------------------------------\n");

        for (ArtifactType type :
                ArtifactType.values()) {

            text.append(type)
                    .append(": ")
                    .append(catalog.count(type))
                    .append('\n');
        }

        text.append("Total artifacts: ")
                .append(
                        catalog.artifacts().size()
                )
                .append('\n');

        text.append("Artifact bytes: ")
                .append(
                        catalog.totalArtifactBytes()
                )
                .append('\n');

        text.append("\nRELEASE SCOPE\n");

        text.append("------------------------------------------\n");

        text.append(
                "Release type: ACADEMIC EDA PROTOTYPE\n"
        );

        text.append(
                "Technology model: ABSTRACT\n"
        );

        text.append(
                "Power switching activity: ASSUMED\n"
        );

        text.append(
                "ALU physical routing: INCOMPLETE\n"
        );

        text.append(
                "Manufacturing sign-off: NOT PERFORMED\n"
        );

        return text.toString();
    }

    // ==========================================
    // CATALOG REPORT EXPORT
    // ==========================================

    public static void exportReports(
            Catalog catalog
    ) throws Exception {

        Files.createDirectories(
                REPORT_DIRECTORY
        );

        // REPORT 1: DESIGN CATALOG

        StringBuilder designs =
                new StringBuilder(

                        "Module,Gates,Nets,Pins,Sinks,"
                        + "Cell_Area,Die_Area,"
                        + "Utilization_Percent,"
                        + "Logical_Delay_ps,"
                        + "Logical_Power_uW,"
                        + "Estimated_Frequency_GHz,"
                        + "Actual_Routing_Percent,"
                        + "Connected_Sinks,Routing_Status\n"
                );

        for (DesignSummary design :
                catalog.designs().values()) {

            csv(
                    designs,

                    design.module(),

                    design.gates(),

                    design.nets(),

                    design.pins(),

                    design.totalSinks(),

                    design.cellArea(),

                    design.dieArea(),

                    design.utilizationPercent(),

                    design.logicalDelayPs(),

                    design.logicalPowerUw(),

                    design.estimatedFrequencyGHz(),

                    design.actualRoutingPercent(),

                    design.hasActualRoutingData()
                            ? design.connectedSinks()
                            : "",

                    design.routingStatus()
            );
        }

        Files.writeString(
                REPORT_DIRECTORY.resolve(
                        "studio_design_catalog.csv"
                ),
                designs
        );

        // REPORT 2: ARTIFACT CATALOG

        StringBuilder artifacts =
                new StringBuilder(

                        "Group,Name,Type,"
                        + "Relative_Path,Bytes\n"
                );

        for (Artifact artifact :
                catalog.artifacts()) {

            csv(
                    artifacts,

                    artifact.group(),

                    artifact.name(),

                    artifact.type(),

                    artifact.relativePath(),

                    artifact.bytes()
            );
        }

        Files.writeString(
                REPORT_DIRECTORY.resolve(
                        "studio_artifact_catalog.csv"
                ),
                artifacts
        );

        // REPORT 3: OVERALL SUMMARY

        Files.writeString(
                REPORT_DIRECTORY.resolve(
                        "studio_catalog_summary.txt"
                ),
                createSummary(catalog)
        );
    }

    // ==========================================
    // TEST UTILITY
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

    // ==========================================
    // MAIN METHOD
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

                "SILICONROUTE V19 - STUDIO PROJECT CATALOG"
        );

        System.out.println(

                "DAY 20 - STEP 1"
        );

        System.out.println(

                "=========================================="
        );

        System.out.println(
                "\nLoading existing hardware engines..."
        );

        Catalog catalog = load();

        // ======================================
        // HARDWARE INTEGRATION TESTS
        // ======================================

        test(
                "All five hardware designs loaded",
                catalog.designs().size() == 5
        );

        test(
                "Combined hardware inventory preserved",
                catalog.totalGates() == 147
                && catalog.totalNets() == 174
                && catalog.totalPins() == 485
                && catalog.totalSinks() == 311
                && catalog.totalCellArea() == 1290
        );

        test(
                "Existing PPA engines independently validated",
                catalog.timingData()
                        .logicalResults()
                        .values()
                        .stream()
                        .allMatch(
                                result ->
                                        result.hasCompletePpa()
                                        && DesignQualityAnalyzer
                                                .verifyQualityAccounting(
                                                        result
                                                )
                        )
        );

        DesignSummary alu =
                catalog.designs()
                        .get("alu_4bit");

        test(
                "Actual V18 ALU logical numerical reference",
                Math.abs(
                        alu.logicalDelayPs() - 385.32
                ) <= 0.011
                && Math.abs(
                        alu.logicalPowerUw() - 337.27
                ) <= 0.011
        );

        test(
                "Actual V17 ALU routing reference",
                alu.connectedSinks() == 195
                && alu.totalSinks() == 245
                && alu.disconnectedSinks() == 50
                && Math.abs(
                        alu.actualRoutingPercent()
                        - 79.5918
                ) < 0.0001
        );

        test(
                "Actual ALU cell and die area preserved",
                alu.cellArea() == 1017
                && alu.dieArea() == 2880
        );

        test(
                "Unloaded physical routing marked correctly",
                catalog.designs()
                        .values()
                        .stream()
                        .filter(
                                design ->
                                        !design.module().equals(
                                                "alu_4bit"
                                        )
                        )
                        .allMatch(
                                design ->
                                        !design.hasActualRoutingData()
                        )
        );

        // ======================================
        // PROJECT ARTIFACT TESTS
        // ======================================

        test(
                "All five real Yosys JSON files discovered",
                catalog.count(
                        ArtifactType.YOSYS_NETLIST
                ) == 5
        );

        test(
                "Previous V17 and V18 final reports discovered",
                catalog.findArtifact(
                        "v17_final_reports/"
                        + "v17_final_test_summary.txt"
                ).isPresent()

                && catalog.findArtifact(
                        "v18_final_reports/"
                        + "v18_final_test_summary.txt"
                ).isPresent()
        );

        Path png = ROOT.resolve(
                "timing_power_visuals/"
                + "alu_timing_power_dashboard.png"
        );

        BufferedImage image =
                ImageIO.read(png.toFile());

        test(
                "Existing V18 dashboard resolution preserved",
                image != null
                && image.getWidth() == 2400
                && image.getHeight() == 1800
        );

        test(
                "Unique nonempty project artifact records",
                catalog.artifacts()
                        .stream()
                        .map(Artifact::relativePath)
                        .distinct()
                        .count()
                        == catalog.artifacts().size()

                && catalog.artifacts()
                        .stream()
                        .allMatch(
                                artifact ->
                                        artifact.bytes() > 0
                        )
        );

        // ======================================
        // EXPORT
        // ======================================

        exportReports(catalog);

        boolean exportValid = true;

        String[] reports = {

                "studio_design_catalog.csv",

                "studio_artifact_catalog.csv",

                "studio_catalog_summary.txt"
        };

        for (String report : reports) {

            Path path =
                    REPORT_DIRECTORY.resolve(report);

            exportValid &=
                    Files.isRegularFile(path)
                    && Files.size(path) > 0;

            System.out.println(
                    "EXPORTED: " + report
            );
        }

        test(
                "All three studio catalog reports exported",
                exportValid
        );

        // ======================================
        // FINAL REPORT
        // ======================================

        System.out.println(
                "\n" + createSummary(catalog)
        );

        System.out.println(
                "=========================================="
        );

        System.out.printf(
                "ALL %d STUDIO CATALOG TESTS PASSED!%n",
                passedTests
        );

        System.out.println(
                "=========================================="
        );

        System.out.println(
                "FIVE REAL HARDWARE DESIGNS: LOADED"
        );

        System.out.println(
                "PREVIOUS REPORTS: DISCOVERED"
        );

        System.out.println(
                "TIMING AND POWER ENGINES: INTEGRATED"
        );

        System.out.println(
                "ALU LOGICAL REFERENCE: MATCHED"
        );

        System.out.println(
                "ALU ACTUAL ROUTING REFERENCE: MATCHED"
        );

        System.out.println(
                "TOTAL PROJECT ARTIFACTS: "
                + catalog.artifacts().size()
        );

        System.out.println(
                "CATALOG REPORTS EXPORTED: 3"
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
                "\nSILICONROUTE UNIFIED PROJECT CATALOG READY!"
        );

        System.out.println(
                "\nDAY 20 STEP 1 COMPLETE!"
        );

        System.out.println(
                "\nNEXT: SiliconRouteStudio.java"
        );

        System.out.println(
                "=========================================="
        );
    }
}