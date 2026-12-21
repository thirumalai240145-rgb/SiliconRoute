package com.siliconroute.studio;

import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.time.LocalDateTime;

import javax.imageio.ImageIO;

import com.siliconroute.studio.StudioProjectCatalog.Catalog;
import com.siliconroute.studio.StudioProjectCatalog.DesignSummary;
import com.siliconroute.studio.ReleasePackager.PackageResult;
import com.siliconroute.closure.RoutingClosureValidator;

public final class ReleaseTest {

    private static int passedTests = 0;

    private static final String LINE =
            "==========================================";

    private static final List<String> DESIGNS =
            List.of(
                    "simple_and",
                    "half_adder",
                    "full_adder",
                    "ripple_carry_adder",
                    "alu_4bit"
            );

    private record HardwareReference(
            String module,
            int gates,
            int nets,
            int pins,
            int sinks,
            double delay,
            double power
    ) {
    }

    private static final List<HardwareReference> REFERENCES =
            List.of(
                    new HardwareReference(
                            "simple_and",
                            1, 3, 6, 3,
                            24.12, 1.64
                    ),

                    new HardwareReference(
                            "half_adder",
                            2, 4, 10, 6,
                            37.50, 4.43
                    ),

                    new HardwareReference(
                            "full_adder",
                            5, 8, 20, 12,
                            77.12, 9.43
                    ),

                    new HardwareReference(
                            "ripple_carry_adder",
                            20, 29, 74, 45,
                            205.48, 38.46
                    ),

                    new HardwareReference(
                            "alu_4bit",
                            119, 130, 375, 245,
                            385.32, 337.27
                    )
            );

    private ReleaseTest() {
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
                    "TEST FAILED | " + name
            );
        }

        passedTests++;

        System.out.printf(
                Locale.US,
                "TEST %02d PASSED | %s%n",
                passedTests,
                name
        );
    }

    private static boolean close(
            double actual,
            double expected,
            double tolerance
    ) {

        return Double.isFinite(actual)
                && Math.abs(actual - expected)
                        <= tolerance;
    }

    private static double percentage(
            int connected,
            int total
    ) {

        return total == 0
                ? 0.0
                : 100.0 * connected / total;
    }

    // ==========================================
    // HARDWARE INTEGRATION VERIFICATION
    // ==========================================

    private static void verifyHardware(
            Catalog catalog
    ) {

        System.out.println();

        System.out.println(
                "PHASE 1: REAL HARDWARE VERIFICATION"
        );

        test(
                "All five hardware designs loaded",
                catalog.designs().keySet().equals(
                        Set.copyOf(DESIGNS)
                )
        );

        for (HardwareReference reference :
                REFERENCES) {

            DesignSummary actual =
                    catalog.designs().get(
                            reference.module()
                    );

            boolean valid =
                    actual != null
                    && actual.gates()
                            == reference.gates()
                    && actual.nets()
                            == reference.nets()
                    && actual.pins()
                            == reference.pins()
                    && actual.totalSinks()
                            == reference.sinks();

            test(
                    reference.module()
                            + " hardware statistics",
                    valid
            );
        }

        test(
                "Combined physical design statistics",
                catalog.totalGates() == 147
                        && catalog.totalNets() == 174
                        && catalog.totalPins() == 485
                        && catalog.totalSinks() == 311
                        && catalog.totalCellArea() == 1290
        );

        boolean timingAndPowerMatch = true;

        for (HardwareReference reference :
                REFERENCES) {

            DesignSummary actual =
                    catalog.designs().get(
                            reference.module()
                    );

            timingAndPowerMatch &=
                    close(
                            actual.logicalDelayPs(),
                            reference.delay(),
                            0.011
                    );

            timingAndPowerMatch &=
                    close(
                            actual.logicalPowerUw(),
                            reference.power(),
                            0.011
                    );
        }

        test(
                "All five V18 modeled timing "
                + "and power references",
                timingAndPowerMatch
        );

        DesignSummary alu =
                catalog.designs().get("alu_4bit");

        test(
                "Actual ALU 79.5918 percent reference",
                alu.connectedSinks() == 195
                        && alu.totalSinks() == 245
                        && close(
                                alu.actualRoutingPercent(),
                                79.5918,
                                0.0001
                        )
        );
    }

    // ==========================================
    // INDEPENDENT ROUTING VALIDATION
    // ==========================================

    private static void verifyRouting()
            throws Exception {

        System.out.println();

        System.out.println(
                "PHASE 2: INDEPENDENT ROUTING VALIDATION"
        );

        var data =
                RoutingClosureValidator.loadData();

        var result =
                RoutingClosureValidator.validate(
                        data.access(),
                        data.finalPaths(),
                        true
                );

        test(
                "Independent V17 routing integrity",
                result.integrityPassed()
        );

        test(
                "195 of 245 ALU sinks connected",
                result.connectedSinks() == 195
                        && result.totalSinks() == 245
        );

        test(
                "96 complete nets and 34 open nets",
                result.completeNets() == 96
                        && result.openNets() == 34
        );

        test(
                "Incomplete routing status preserved",
                result.totalSinks()
                        - result.connectedSinks() == 50
                        && result.openNets() > 0
        );
    }

    // ==========================================
    // TIMING AND POWER VALIDATION
    // ==========================================

    private static void verifyTimingAndPower(
            Catalog catalog
    ) {

        System.out.println();

        System.out.println(
                "PHASE 3: TIMING AND POWER VERIFICATION"
        );

        var logical =
                catalog.timingData()
                        .logicalResults()
                        .get("alu_4bit");

        test(
                "All seven logical output endpoints modeled",
                logical.timing()
                        .availableEndpointCount() == 7
                        && logical.timing()
                                .unavailableEndpointCount()
                                == 0
        );

        var routed =
                catalog.timingData()
                        .routedAlu();

        test(
                "Incomplete routed PPA not presented "
                + "as complete",
                !routed.hasCompletePpa()
        );
    }

    // ==========================================
    // PNG IMAGE VERIFICATION
    // ==========================================

    private static boolean verifyImage(
            Path image
    ) throws IOException {

        if (!Files.isRegularFile(image)) {
            return false;
        }

        BufferedImage loaded =
                ImageIO.read(image.toFile());

        return loaded != null
                && loaded.getWidth() == 2400
                && loaded.getHeight() == 1800;
    }

    // ==========================================
    // ORIGINAL NETLIST VERIFICATION
    // ==========================================

    private static boolean verifyOriginalNetlists(
            Catalog catalog,
            Path release
    ) throws IOException {

        for (String module : DESIGNS) {

            Path original =
                    catalog.root().resolve(
                            module + ".json"
                    );

            Path packaged =
                    release.resolve(
                            "SiliconRoute_EDA"
                    ).resolve(
                            module + ".json"
                    );

            if (!Files.isRegularFile(original)
                    || !Files.isRegularFile(packaged)) {

                return false;
            }

            if (!ReleasePackager.sha256(original)
                    .equals(
                            ReleasePackager.sha256(
                                    packaged
                            )
                    )) {

                return false;
            }
        }

        return true;
    }

    // ==========================================
    // EXPORTED EVIDENCE VERIFICATION
    // ==========================================

    private static boolean verifyOriginalEvidence(
            Catalog catalog,
            Path release
    ) throws IOException {

        Path root =
                catalog.root().toRealPath();

        Path packagedRoot =
                release.resolve("SiliconRoute_EDA");

        int verified = 0;

        for (var entry :
                ReleasePackager.manifest(release)) {

            Path relative =
                    Path.of(entry.relativePath());

            if (!relative.startsWith(
                    Path.of("SiliconRoute_EDA")
            )) {

                continue;
            }

            if (relative.getNameCount() < 2) {
                return false;
            }

            Path dataRelative =
                    relative.subpath(
                            1,
                            relative.getNameCount()
                    );

            Path original =
                    root.resolve(dataRelative)
                            .normalize();

            Path packaged =
                    packagedRoot.resolve(dataRelative)
                            .normalize();

            if (!original.startsWith(root)
                    || !packaged.startsWith(
                            packagedRoot
                    )) {

                return false;
            }

            if (!Files.isRegularFile(original)
                    || !Files.isRegularFile(packaged)) {

                return false;
            }

            if (!original.toRealPath()
                    .startsWith(root)) {

                return false;
            }

            if (Files.size(original)
                    != entry.bytes()) {

                return false;
            }

            if (!ReleasePackager.sha256(original)
                    .equals(entry.sha256())) {

                return false;
            }

            if (!ReleasePackager.sha256(packaged)
                    .equals(entry.sha256())) {

                return false;
            }

            verified++;
        }

        System.out.println(
                "Original data files matched: "
                + verified
        );

        return verified >= 5;
    }

    // ==========================================
    // CHECKSUM TAMPER DETECTION TEST
    // ==========================================

    private static boolean verifyTamperDetection()
            throws IOException {

        Path temporary =
                Files.createTempDirectory(
                        "siliconroute_integrity_test_"
                );

        Path sample =
                temporary.resolve("test.txt");

        Path manifest =
                temporary.resolve("manifest.tsv");

        try {

            Files.writeString(
                    sample,
                    "SiliconRoute integrity test",
                    StandardCharsets.UTF_8
            );

            String hash =
                    ReleasePackager.sha256(sample);

            String content =
                    "Relative_Path\tBytes\tSHA256\n"
                    + "test.txt\t"
                    + Files.size(sample)
                    + "\t"
                    + hash
                    + "\n";

            Files.writeString(
                    manifest,
                    content,
                    StandardCharsets.UTF_8
            );

            boolean originalValid =
                    ReleasePackager.verifyManifest(
                            temporary
                    );

            Files.writeString(
                    sample,
                    "Modified SiliconRoute file",
                    StandardCharsets.UTF_8
            );

            boolean modificationDetected =
                    !ReleasePackager.verifyManifest(
                            temporary
                    );

            return originalValid
                    && modificationDetected;

        } finally {

            Files.deleteIfExists(sample);

            Files.deleteIfExists(manifest);

            Files.deleteIfExists(temporary);
        }
    }

    // ==========================================
    // DOCUMENTATION VERIFICATION
    // ==========================================

    private static boolean verifyDocumentation(
            Path release
    ) throws IOException {

        List<String> documents =
                List.of(
                        "README.md",
                        "PROJECT_RESULTS.md",
                        "ARCHITECTURE.md",
                        "RESUME_SUMMARY.md"
                );

        for (String name : documents) {

            Path file =
                    release.resolve(name);

            if (!Files.isRegularFile(file)
                    || Files.size(file) == 0) {

                return false;
            }
        }

        String readme =
                Files.readString(
                        release.resolve("README.md")
                );

        String results =
                Files.readString(
                        release.resolve(
                                "PROJECT_RESULTS.md"
                        )
                );

        return readme.contains(
                "ALU routing is incomplete"
        )
                && readme.contains(
                        "manufacturing sign-off"
                )
                && results.contains(
                        "79.5918%"
                );
    }

    // ==========================================
    // FINAL RELEASE VERIFICATION
    // ==========================================

    private static PackageResult verifyRelease(
            Catalog catalog
    ) throws Exception {

        System.out.println();

        System.out.println(
                "PHASE 4: PREVIOUS RELEASE VERIFICATION"
        );

        Path previous =
                ReleasePackager.findLatestRelease();

        Path previousZip =
                ReleasePackager.archiveFor(previous);

        test(
                "Previous release manifest verified",
                ReleasePackager.verifyManifest(
                        previous
                )
        );

        test(
                "Previous release ZIP verified",
                ReleasePackager.verifyZip(
                        previous,
                        previousZip
                )
        );

        String previousZipHash =
                ReleasePackager.sha256(
                        previousZip
                );

        System.out.println();

        System.out.println(
                "PHASE 5: FINAL RELEASE GENERATION"
        );

        PackageResult result =
                ReleasePackager.createRelease();

        Path release =
                result.releaseDirectory();

        Path data =
                release.resolve("SiliconRoute_EDA");

        test(
                "New final release snapshot created",
                !release.equals(previous)
        );

        test(
                "Final verification Java source included",
                Files.isRegularFile(
                        release.resolve(
                                "src/com/siliconroute/"
                                + "studio/ReleaseTest.java"
                        )
                )
        );

        test(
                "All five original netlist checksums match",
                verifyOriginalNetlists(
                        catalog,
                        release
                )
        );

        test(
                "Packaged evidence matches original files",
                verifyOriginalEvidence(
                        catalog,
                        release
                )
        );

        test(
                "V18 and V19 PNG exports 2400 x 1800",
                verifyImage(
                        data.resolve(
                                "timing_power_visuals/"
                                + "alu_timing_power_dashboard.png"
                        )
                )
                && verifyImage(
                        data.resolve(
                                "studio_visuals/"
                                + "siliconroute_v19_studio_overview.png"
                        )
                )
        );

        test(
                "Project documentation verified",
                verifyDocumentation(release)
        );

        test(
                "Final SHA-256 manifest verified",
                ReleasePackager.verifyManifest(
                        release
                )
        );

        test(
                "Final ZIP content independently verified",
                ReleasePackager.verifyZip(
                        release,
                        result.zipFile()
                )
        );

        test(
                "Checksum detects file modification",
                verifyTamperDetection()
        );

        test(
                "Previous release remains unchanged",
                previousZipHash.equals(
                        ReleasePackager.sha256(
                                previousZip
                        )
                )
                && ReleasePackager.verifyManifest(
                        previous
                )
                && ReleasePackager.verifyZip(
                        previous,
                        previousZip
                )
        );

        test(
                "Latest pointer selects final release",
                ReleasePackager.findLatestRelease()
                        .equals(release)
        );

        return result;
    }

    // ==========================================
    // HISTORICAL BENCHMARK COMPARISON
    // ==========================================

    private static String historyReport() {

        StringBuilder text =
                new StringBuilder();

        text.append(
                "\nHISTORICAL ALU CONNECTIVITY\n"
        );

        text.append(
                "------------------------------------------\n"
        );

        text.append(
                "V13 two-layer routing:       32.6531%\n"
        );

        text.append(
                "V13 four-layer routing:      40.0000%\n"
        );

        text.append(
                "V14 negotiated routing:      46.1224%\n"
        );

        text.append(
                "V15 joint optimization:      55.9184%\n"
        );

        text.append(
                "V16 access-aware routing:    60.0000%\n"
        );

        text.append(
                "V16 resource optimization:   74.2857%\n"
        );

        text.append(
                "V17 negotiated closure:      75.5102%\n"
        );

        text.append(
                "V17 final routing closure:   79.5918%\n"
        );

        text.append(
                "V18 timing and power:        79.5918%\n"
        );

        text.append(
                "V19 unified EDA studio:      79.5918%\n"
        );

        double absoluteGain =
                percentage(195 - 80, 245);

        double relativeGain =
                100.0 * (195 - 80) / 80.0;

        text.append(
                String.format(
                        Locale.US,
                        "%nConnected sink gain: %d%n",
                        195 - 80
                )
        );

        text.append(
                String.format(
                        Locale.US,
                        "Absolute connectivity gain: "
                        + "%.4f percentage points%n",
                        absoluteGain
                )
        );

        text.append(
                String.format(
                        Locale.US,
                        "Relative connectivity gain: "
                        + "%.2f%%%n",
                        relativeGain
                )
        );

        text.append(
                "Historical configurations use "
                + "different routing optimizations.\n"
        );

        return text.toString();
    }

    // ==========================================
    // FINAL PROJECT REPORT
    // ==========================================

    private static String createFinalReport(
            Catalog catalog,
            PackageResult release,
            double seconds
    ) {

        StringBuilder text =
                new StringBuilder();

        DesignSummary alu =
                catalog.designs().get(
                        "alu_4bit"
                );

        text.append(LINE).append('\n');

        text.append(
                "SILICONROUTE V19 - FINAL PROJECT REPORT\n"
        );

        text.append(LINE).append('\n');

        text.append(
                "Created: "
                + LocalDateTime.now()
                + "\n"
        );

        text.append(
                "\nREAL HARDWARE DESIGN RESULTS\n"
        );

        text.append(
                "------------------------------------------\n"
        );

        text.append(
                String.format(
                        Locale.US,
                        "%-23s %5s %5s %5s %9s %9s%n",
                        "Module",
                        "Gates",
                        "Nets",
                        "Pins",
                        "Delay ps",
                        "Power uW"
                )
        );

        for (String module : DESIGNS) {

            DesignSummary design =
                    catalog.designs().get(module);

            text.append(
                    String.format(
                            Locale.US,
                            "%-23s %5d %5d %5d %9.2f %9.2f%n",
                            module,
                            design.gates(),
                            design.nets(),
                            design.pins(),
                            design.logicalDelayPs(),
                            design.logicalPowerUw()
                    )
            );
        }

        text.append(
                "\nCOMBINED HARDWARE STATISTICS\n"
        );

        text.append(
                "Hardware designs: "
                + catalog.designs().size()
                + "\n"
        );

        text.append(
                "Physical gates: "
                + catalog.totalGates()
                + "\n"
        );

        text.append(
                "Electrical nets: "
                + catalog.totalNets()
                + "\n"
        );

        text.append(
                "Physical pins: "
                + catalog.totalPins()
                + "\n"
        );

        text.append(
                "Sink endpoints: "
                + catalog.totalSinks()
                + "\n"
        );

        text.append(
                "Total cell area: "
                + catalog.totalCellArea()
                + "\n"
        );

        text.append(historyReport());

        text.append(
                "\nFINAL ALU RESULT\n"
        );

        text.append(
                "------------------------------------------\n"
        );

        text.append(
                "Module: alu_4bit\n"
        );

        text.append(
                "Connected sinks: "
                + alu.connectedSinks()
                + " / "
                + alu.totalSinks()
                + "\n"
        );

        text.append(
                "Disconnected sinks: "
                + (alu.totalSinks()
                        - alu.connectedSinks())
                + "\n"
        );

        text.append(
                String.format(
                        Locale.US,
                        "Actual routing connectivity: %.4f%%%n",
                        alu.actualRoutingPercent()
                )
        );

        text.append(
                "Fully routed nets: 96 / 130\n"
        );

        text.append(
                "Open nets: 34\n"
        );

        text.append(
                String.format(
                        Locale.US,
                        "Modeled critical delay: %.2f ps%n",
                        alu.logicalDelayPs()
                )
        );

        text.append(
                String.format(
                        Locale.US,
                        "Modeled power subtotal: %.2f uW%n",
                        alu.logicalPowerUw()
                )
        );

        text.append(
                "Independent routing integrity: PASSED\n"
        );

        text.append(
                "Routing completion: INCOMPLETE\n"
        );

        text.append(
                "Technology model: ABSTRACT\n"
        );

        text.append(
                "Manufacturing sign-off: NOT PERFORMED\n"
        );

        text.append(
                "\nFINAL RELEASE STATISTICS\n"
        );

        text.append(
                "------------------------------------------\n"
        );

        text.append(
                "Java source files: "
                + release.sourceFiles()
                + "\n"
        );

        text.append(
                "Hardware netlists: "
                + release.netlists()
                + "\n"
        );

        text.append(
                "Available Verilog files: "
                + release.verilogFiles()
                + "\n"
        );

        text.append(
                "Report artifacts: "
                + release.artifactFiles()
                + "\n"
        );

        text.append(
                "Documentation files: 4\n"
        );

        text.append(
                "Manifest entries: "
                + release.manifestEntries()
                + "\n"
        );

        text.append(
                "ZIP checksum: VERIFIED\n"
        );

        text.append(
                "Previous release: PRESERVED\n"
        );

        text.append(
                "Final release directory: "
                + release.releaseDirectory()
                + "\n"
        );

        text.append(
                "Final ZIP archive: "
                + release.zipFile()
                + "\n"
        );

        text.append(
                String.format(
                        Locale.US,
                        "ZIP size: %.3f MiB%n",
                        release.zipMegabytes()
                )
        );

        text.append(
                String.format(
                        Locale.US,
                        "Total execution time: %.4f seconds%n",
                        seconds
                )
        );

        text.append('\n');

        text.append(LINE).append('\n');

        text.append(
                "FINAL PROJECT VERIFICATION\n"
        );

        text.append(LINE).append('\n');

        text.append(
                "Tests passed: "
                + passedTests
                + "\n"
        );

        text.append(
                "Tests failed: 0\n"
        );

        text.append(
                "Final release: VERIFIED\n"
        );

        text.append(
                "Academic development scope: COMPLETE\n"
        );

        text.append(
                "Standalone clean-machine installation: "
                + "NOT VERIFIED\n"
        );

        text.append(
                "Manufacturing readiness: NOT ESTABLISHED\n"
        );

        text.append('\n');

        text.append(
                "ALL "
                + passedTests
                + " FINAL RELEASE TESTS PASSED!\n"
        );

        text.append(
                "DAY 20 - ALL 4 STEPS COMPLETE!\n"
        );

        text.append(
                "SILICONROUTE V19 COMPLETED!\n"
        );

        text.append(
                "20-DAY ACADEMIC EDA PROJECT COMPLETE!\n"
        );

        text.append(LINE).append('\n');

        return text.toString();
    }

    // ==========================================
    // MAIN METHOD
    // ==========================================

    public static void main(String[] args)
            throws Exception {

        passedTests = 0;

        long started =
                System.nanoTime();

        System.out.println(LINE);

        System.out.println(
                "SILICONROUTE V19 - FINAL RELEASE TEST"
        );

        System.out.println(
                "DAY 20 - STEP 4"
        );

        System.out.println(LINE);

        Catalog catalog =
                StudioProjectCatalog.load();

        verifyHardware(catalog);

        verifyRouting();

        verifyTimingAndPower(catalog);

        PackageResult release =
                verifyRelease(catalog);

        double elapsed =
                (System.nanoTime() - started)
                        / 1_000_000_000.0;

        String report =
                createFinalReport(
                        catalog,
                        release,
                        elapsed
                );

        Path reportFile =
                release.releaseDirectory()
                        .resolveSibling(
                                release.releaseDirectory()
                                        .getFileName()
                                + "_verification.txt"
                        );

        Files.writeString(
                reportFile,
                report,
                StandardCharsets.UTF_8,
                StandardOpenOption.CREATE_NEW,
                StandardOpenOption.WRITE
        );

        System.out.println();

        System.out.println(report);

        System.out.println(
                "FINAL VERIFICATION REPORT EXPORTED:"
        );

        System.out.println(reportFile);

        System.out.println(LINE);
    }
}