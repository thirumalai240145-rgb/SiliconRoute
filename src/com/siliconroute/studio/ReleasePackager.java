package com.siliconroute.studio;

import java.awt.image.BufferedImage;
import java.io.BufferedInputStream;
import java.io.InputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.LinkOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

import javax.imageio.ImageIO;
import javax.swing.JFileChooser;
import javax.swing.SwingUtilities;

import com.siliconroute.studio.StudioProjectCatalog.Catalog;
import com.siliconroute.studio.StudioProjectCatalog.Artifact;
import com.siliconroute.studio.StudioProjectCatalog.DesignSummary;

public final class ReleasePackager {

    private static final String VERSION = "V19";

    private static final String MANIFEST =
            "manifest.tsv";

    private static final List<String> DESIGNS =
            List.of(
                    "simple_and",
                    "half_adder",
                    "full_adder",
                    "ripple_carry_adder",
                    "alu_4bit"
            );

    public static final Path RELEASES_DIRECTORY =
            Path.of(
                    System.getProperty("user.home"),
                    "Documents",
                    "SiliconRoute_EDA",
                    "releases"
            );

    private static int passedTests;

    private ReleasePackager() {
    }

    // ==========================================
    // IMMUTABLE RELEASE RESULT
    // ==========================================

    public record PackageResult(
            Path releaseDirectory,
            Path zipFile,
            int sourceFiles,
            int netlists,
            int verilogFiles,
            int artifactFiles,
            int manifestEntries,
            long zipBytes,
            double elapsedMilliseconds
    ) {
        public double zipMegabytes() {
            return zipBytes / 1_048_576.0;
        }
    }

    public record ManifestEntry(
            String relativePath,
            long bytes,
            String sha256
    ) {
    }

    // ==========================================
    // SOURCE PROJECT DISCOVERY
    // ==========================================

    private static boolean isProjectDirectory(
            Path directory
    ) {

        return Files.isRegularFile(
                directory.resolve(
                        "src/com/siliconroute/studio/"
                        + "SiliconRouteStudio.java"
                )
        );
    }

    public static Path locateProjectDirectory()
            throws Exception {

        Path current = Path.of(
                System.getProperty("user.dir")
        ).toAbsolutePath().normalize();

        if (isProjectDirectory(current)) {
            return current.toRealPath();
        }

        System.out.println(
                "Select your javarevision project folder."
        );

        Path[] selected = new Path[1];

        Runnable choose = () -> {

            JFileChooser chooser =
                    new JFileChooser();

            chooser.setDialogTitle(
                    "Select Eclipse javarevision Project"
            );

            chooser.setFileSelectionMode(
                    JFileChooser.DIRECTORIES_ONLY
            );

            chooser.setCurrentDirectory(
                    current.toFile()
            );

            int result =
                    chooser.showOpenDialog(null);

            if (result == JFileChooser.APPROVE_OPTION) {

                selected[0] =
                        chooser.getSelectedFile()
                                .toPath();
            }
        };

        if (SwingUtilities.isEventDispatchThread()) {
            choose.run();
        } else {
            SwingUtilities.invokeAndWait(choose);
        }

        if (selected[0] == null) {

            throw new IOException(
                    "Project folder selection cancelled"
            );
        }

        Path project = selected[0]
                .toAbsolutePath()
                .normalize();

        if (!isProjectDirectory(project)) {

            throw new IOException(
                    "Select javarevision, not src "
                    + "or an individual package"
            );
        }

        return project.toRealPath();
    }

    // ==========================================
    // SHA-256 FILE CHECKSUM
    // ==========================================

    private static String sha256(
            InputStream input
    ) throws IOException {

        try {

            MessageDigest digest =
                    MessageDigest.getInstance("SHA-256");

            byte[] buffer = new byte[8192];

            int count;

            while ((count = input.read(buffer)) != -1) {

                digest.update(buffer, 0, count);
            }

            return HexFormat.of().formatHex(
                    digest.digest()
            );

        } catch (
                java.security.NoSuchAlgorithmException e
        ) {

            throw new IllegalStateException(e);
        }
    }

    public static String sha256(Path file)
            throws IOException {

        try (
                InputStream input =
                        new BufferedInputStream(
                                Files.newInputStream(file)
                        )
        ) {

            return sha256(input);
        }
    }

    // ==========================================
    // SAFE FILE HANDLING
    // ==========================================

    private static Path safeResolve(
            Path root,
            Path relative
    ) throws IOException {

        if (relative.isAbsolute()) {

            throw new IOException(
                    "Absolute relative path rejected"
            );
        }

        Path normalizedRoot =
                root.toAbsolutePath().normalize();

        Path result =
                normalizedRoot.resolve(relative)
                        .normalize();

        if (!result.startsWith(normalizedRoot)) {

            throw new IOException(
                    "Unsafe path: " + relative
            );
        }

        return result;
    }

    private static String portablePath(
            Path relative
    ) {

        return relative.toString()
                .replace('\\', '/');
    }

    private static void copyChecked(
            Path source,
            Path destination,
            Path allowedRoot
    ) throws IOException {

        if (!Files.isRegularFile(
                source,
                LinkOption.NOFOLLOW_LINKS
        )) {

            throw new IOException(
                    "Invalid source file: " + source
            );
        }

        if (!source.toRealPath().startsWith(
                allowedRoot.toRealPath()
        )) {

            throw new IOException(
                    "Source outside permitted directory: "
                    + source
            );
        }

        String originalHash = sha256(source);

        Files.createDirectories(
                destination.getParent()
        );

        Files.copy(source, destination);

        if (!originalHash.equals(
                sha256(destination)
        )) {

            throw new IOException(
                    "Copied file checksum mismatch: "
                    + destination
            );
        }

        if (!originalHash.equals(
                sha256(source)
        )) {

            throw new IOException(
                    "Source changed during packaging: "
                    + source
            );
        }
    }

    private static List<Path> regularFiles(
            Path directory
    ) throws IOException {

        if (!Files.isDirectory(
                directory,
                LinkOption.NOFOLLOW_LINKS
        )) {

            return List.of();
        }

        try (
                Stream<Path> stream =
                        Files.walk(directory)
        ) {

            return stream
                    .filter(path ->
                            Files.isRegularFile(
                                    path,
                                    LinkOption.NOFOLLOW_LINKS
                            )
                    )
                    .sorted(
                            Comparator.comparing(
                                    Path::toString
                            )
                    )
                    .toList();
        }
    }

    // ==========================================
    // JAVA SOURCE COLLECTION
    // ==========================================

    private static int copyJavaSources(
            Path project,
            Path release
    ) throws IOException {

        Path sourceRoot =
                project.resolve("src");

        Path siliconRoute =
                sourceRoot.resolve("com/siliconroute");

        int count = 0;

        for (Path source : regularFiles(siliconRoute)) {

            if (!source.getFileName()
                    .toString()
                    .endsWith(".java")) {

                continue;
            }

            Path relative =
                    sourceRoot.relativize(source);

            Path destination = safeResolve(
                    release.resolve("src"),
                    relative
            );

            copyChecked(
                    source,
                    destination,
                    project
            );

            count++;
        }

        if (count == 0) {

            throw new IOException(
                    "No SiliconRoute Java sources found"
            );
        }

        return count;
    }

    // ==========================================
    // DATA AND REPORT COLLECTION
    // ==========================================

    private static boolean copyDataFile(
            Path sourceRoot,
            Path destinationRoot,
            Path relative,
            Set<Path> copied
    ) throws IOException {

        Path normalized =
                relative.normalize();

        if (copied.contains(normalized)) {
            return false;
        }

        Path source = safeResolve(
                sourceRoot,
                normalized
        );

        if (!Files.isRegularFile(
                source,
                LinkOption.NOFOLLOW_LINKS
        )) {

            return false;
        }

        Path destination = safeResolve(
                destinationRoot,
                normalized
        );

        copyChecked(
                source,
                destination,
                sourceRoot
        );

        copied.add(normalized);

        return true;
    }

    private static int copyNetlists(
            Path root,
            Path data,
            Set<Path> copied
    ) throws IOException {

        int count = 0;

        for (String design : DESIGNS) {

            Path relative =
                    Path.of(design + ".json");

            if (!copyDataFile(
                    root,
                    data,
                    relative,
                    copied
            )) {

                throw new IOException(
                        "Required netlist missing: "
                        + relative
                );
            }

            count++;
        }

        return count;
    }

    private static int copyVerilog(
            Path root,
            Path data,
            Set<Path> copied
    ) throws IOException {

        int count = 0;

        for (String design : DESIGNS) {

            if (copyDataFile(
                    root,
                    data,
                    Path.of(design + ".v"),
                    copied
            )) {

                count++;
            }
        }

        return count;
    }

    private static boolean supportedArtifact(
            Path file
    ) {

        String name =
                file.getFileName()
                        .toString()
                        .toLowerCase(Locale.ROOT);

        return name.endsWith(".csv")
                || name.endsWith(".txt")
                || name.endsWith(".png")
                || name.endsWith(".json");
    }

    private static int copyReportDirectory(
            Path root,
            Path data,
            String directory,
            Set<Path> copied
    ) throws IOException {

        int count = 0;

        Path sourceDirectory =
                root.resolve(directory);

        for (Path file :
                regularFiles(sourceDirectory)) {

            if (!supportedArtifact(file)) {
                continue;
            }

            Path relative =
                    root.relativize(file);

            if (copyDataFile(
                    root,
                    data,
                    relative,
                    copied
            )) {

                count++;
            }
        }

        return count;
    }

    private static int copyArtifacts(
            Catalog catalog,
            Path root,
            Path data,
            Set<Path> copied
    ) throws IOException {

        int count = 0;

        for (Artifact artifact :
                catalog.artifacts()) {

            Path relative =
                    artifact.relativePath();

            if (!supportedArtifact(relative)) {
                continue;
            }

            if (relative.normalize().startsWith(
                    Path.of("releases")
            )) {

                continue;
            }

            if (copyDataFile(
                    root,
                    data,
                    relative,
                    copied
            )) {

                count++;
            }
        }

        count += copyReportDirectory(
                root,
                data,
                "studio_catalog_reports",
                copied
        );

        count += copyReportDirectory(
                root,
                data,
                "studio_visuals",
                copied
        );

        return count;
    }

    // ==========================================
    // DOCUMENTATION GENERATION
    // ==========================================

    private static void writeDocument(
            Path directory,
            String name,
            String content
    ) throws IOException {

        Files.writeString(
                directory.resolve(name),
                content,
                StandardCharsets.UTF_8,
                StandardOpenOption.CREATE_NEW,
                StandardOpenOption.WRITE
        );
    }

    private static void writeReadme(
            Path release,
            int sources,
            int artifacts,
            int verilog
    ) throws IOException {

        String content = """
                # SiliconRoute V19

                Unified Java Electronic Design Automation Studio

                ## Project scope

                Academic VLSI physical design and analysis
                platform using real Yosys-generated netlists.

                ## Release contents

                - SiliconRoute Java source files: %d
                - Hardware netlists: 5
                - Available Verilog source files: %d
                - Collected reports and visualizations: %d
                - Project results and architecture documentation
                - SHA-256 integrity manifest

                ## Requirements

                - Java Development Kit 21
                - Eclipse IDE for Java Developers
                - Gson Java library
                - Yosys for rebuilding hardware netlists

                ## Running the project

                1. Create or open an Eclipse Java project.
                2. Copy the supplied src/com/siliconroute tree
                   into the project's source folder.
                3. Add a compatible Gson JAR to the Java build path.
                4. The existing engines expect project data under
                   Documents/SiliconRoute_EDA in the user home folder.
                5. Use the supplied SiliconRoute_EDA data directory.
                   Back up existing data and do not overwrite
                   an existing project with this snapshot.
                6. Run the following Java application:

                   com.siliconroute.studio.SiliconRouteStudio

                ## Verification

                manifest.tsv records file paths, byte counts,
                and SHA-256 checksums for all packaged files
                except the manifest itself.

                ## Important limitations

                This is an academic research prototype.
                The routing model uses abstract layout units.
                Timing and power use simplified technology models.
                ALU routing is incomplete.
                Technology-specific DRC and manufacturing sign-off
                have not been performed.

                This is a source and evidence distribution,
                not a standalone executable installer.
                External dependencies are not bundled.
                Clean-machine portability has not been established.
                """.formatted(
                        sources,
                        verilog,
                        artifacts
                );

        writeDocument(
                release,
                "README.md",
                content
        );
    }

    private static void writeResults(
            Path release,
            Catalog catalog
    ) throws IOException {

        StringBuilder text =
                new StringBuilder();

        text.append(
                "# SiliconRoute V19 - Project Results\n\n"
        );

        text.append(
                "| Design | Gates | Nets | Pins "
                + "| Modeled delay (ps) "
                + "| Modeled power (uW) |\n"
        );

        text.append(
                "|---|---:|---:|---:|---:|---:|\n"
        );

        for (String module : DESIGNS) {

            DesignSummary design =
                    catalog.designs().get(module);

            text.append(
                    String.format(
                            Locale.US,
                            "| %s | %d | %d | %d "
                            + "| %.2f | %.2f |%n",
                            module,
                            design.gates(),
                            design.nets(),
                            design.pins(),
                            design.logicalDelayPs(),
                            design.logicalPowerUw()
                    )
            );
        }

        text.append("\n## Combined statistics\n\n");

        text.append(
                "- Physical gates: "
                + catalog.totalGates() + "\n"
        );

        text.append(
                "- Electrical nets: "
                + catalog.totalNets() + "\n"
        );

        text.append(
                "- Physical pins: "
                + catalog.totalPins() + "\n"
        );

        text.append(
                "- Sink endpoints: "
                + catalog.totalSinks() + "\n"
        );

        text.append(
                "- Physical cell area: "
                + catalog.totalCellArea()
                + " abstract units\n"
        );

        DesignSummary alu =
                catalog.designs().get("alu_4bit");

        text.append("\n## ALU routing reference\n\n");

        text.append(
                String.format(
                        Locale.US,
                        "- Connected sinks: %d / %d%n",
                        alu.connectedSinks(),
                        alu.totalSinks()
                )
        );

        text.append(
                String.format(
                        Locale.US,
                        "- Actual routing connectivity: %.4f%%%n",
                        alu.actualRoutingPercent()
                )
        );

        text.append("""

                ## Historical measured ALU progression

                | Version | Connected sink percentage |
                |---|---:|
                | V13 two-layer routing | 32.6531% |
                | V13 four-layer routing | 40.0000% |
                | V14 negotiated routing | 46.1224% |
                | V15 joint optimization | 55.9184% |
                | V16 resource optimization | 74.2857% |
                | V17 routing closure | 79.5918% |

                Routing connectivity is not manufacturing yield.

                The best recorded V17 ALU result retains
                50 disconnected sinks and 34 open nets.
                Route integrity passed within the abstract model.

                V18 timing and power values are modeled estimates,
                not technology-characterized sign-off measurements.
                """);

        writeDocument(
                release,
                "PROJECT_RESULTS.md",
                text.toString()
        );
    }

    private static void writeArchitecture(
            Path release
    ) throws IOException {

        String content = """
                # SiliconRoute Architecture

                ## Hardware-to-analysis pipeline

                1. Verilog hardware descriptions
                2. Yosys logic synthesis
                3. Gson JSON netlist ingestion
                4. Logical and physical cell mapping
                5. Dynamic floorplanning
                6. Gate placement and legalization
                7. External port placement
                8. Physical netlist construction
                9. Multilayer grid routing
                10. Routing conflict analysis
                11. Congestion history and priority optimization
                12. Transactional rip-up and reroute
                13. Negotiated congestion routing
                14. Congestion-aware placement optimization
                15. Pin access and escape planning
                16. Routing resource optimization
                17. Routing closure and independent validation
                18. Static timing estimation
                19. Wire delay and power estimation
                20. PPA analysis
                21. Unified Swing visualization studio
                22. Reproducible evidence packaging

                ## Design principles

                - Separate logical and physical representations
                - Preserve previous optimization results
                - Independently validate routing integrity
                - Distinguish incomplete routing from valid routing
                - Use repeatable benchmark scenarios
                - Export machine-readable CSV evidence
                - Provide interactive desktop visualizations
                - Verify release files using SHA-256

                ## Validation scope

                Abstract physical design and timing models.
                No manufacturing sign-off or fabrication readiness
                is claimed.
                """;

        writeDocument(
                release,
                "ARCHITECTURE.md",
                content
        );
    }

    private static void writeResumeSummary(
            Path release,
            Catalog catalog
    ) throws IOException {

        DesignSummary alu =
                catalog.designs().get("alu_4bit");

        double gain =
                100.0 * (alu.connectedSinks() - 80)
                / alu.totalSinks();

        String content = """
                # Resume Project Description

                SiliconRoute - Java-Based VLSI EDA Studio

                Developed an academic electronic design automation
                platform integrating real Yosys netlists with
                floorplanning, placement, multilayer routing,
                congestion optimization, timing and power modeling,
                independent validation and Swing visualization.

                - Evaluated five synthesized hardware designs
                  containing %d physical gates and %d electrical nets.

                - Improved measured ALU sink connectivity from
                  32.6531%% to %.4f%% across successive routing
                  configurations and optimization algorithms,
                  a gain of %.4f percentage points.

                - Produced benchmark CSV reports and interactive
                  multilayer physical design dashboards.

                - Generated checksum-verified project releases.

                Technologies:
                Java 21, Eclipse, Java Swing, Gson, Verilog,
                Yosys, graph search and optimization algorithms.

                Project scope:
                Academic EDA prototype using abstract technology
                models. Complete routing and manufacturing
                sign-off have not been achieved.
                """.formatted(
                        catalog.totalGates(),
                        catalog.totalNets(),
                        alu.actualRoutingPercent(),
                        gain
                );

        writeDocument(
                release,
                "RESUME_SUMMARY.md",
                content
        );
    }

    // ==========================================
    // RELEASE MANIFEST
    // ==========================================

    public static List<ManifestEntry> manifest(
            Path release
    ) throws IOException {

        List<ManifestEntry> entries =
                new ArrayList<>();

        for (Path file : regularFiles(release)) {

            String relative = portablePath(
                    release.relativize(file)
            );

            if (relative.equals(MANIFEST)) {
                continue;
            }

            if (relative.contains("\t")
                    || relative.contains("\n")
                    || relative.contains("\r")) {

                throw new IOException(
                        "Unsupported manifest filename"
                );
            }

            entries.add(
                    new ManifestEntry(
                            relative,
                            Files.size(file),
                            sha256(file)
                    )
            );
        }

        entries.sort(
                Comparator.comparing(
                        ManifestEntry::relativePath
                )
        );

        return List.copyOf(entries);
    }

    private static String manifestContent(
            List<ManifestEntry> entries
    ) {

        StringBuilder text =
                new StringBuilder();

        text.append(
                "Relative_Path\tBytes\tSHA256\n"
        );

        for (ManifestEntry entry : entries) {

            text.append(entry.relativePath())
                    .append('\t')
                    .append(entry.bytes())
                    .append('\t')
                    .append(entry.sha256())
                    .append('\n');
        }

        return text.toString();
    }

    private static int writeManifest(
            Path release
    ) throws IOException {

        List<ManifestEntry> entries =
                manifest(release);

        writeDocument(
                release,
                MANIFEST,
                manifestContent(entries)
        );

        return entries.size();
    }

    public static boolean verifyManifest(
            Path release
    ) throws IOException {

        Path file =
                release.resolve(MANIFEST);

        if (!Files.isRegularFile(
                file,
                LinkOption.NOFOLLOW_LINKS
        )) {

            return false;
        }

        String stored =
                Files.readString(
                        file,
                        StandardCharsets.UTF_8
                );

        String calculated =
                manifestContent(
                        manifest(release)
                );

        return stored.equals(calculated);
    }

    // ==========================================
    // ZIP ARCHIVE
    // ==========================================

    public static Path archiveFor(
            Path release
    ) {

        return release.resolveSibling(
                release.getFileName() + ".zip"
        );
    }

    private static Path createZip(
            Path release
    ) throws IOException {

        Path zip = archiveFor(release);

        try (
                ZipOutputStream output =
                        new ZipOutputStream(
                                Files.newOutputStream(
                                        zip,
                                        StandardOpenOption.CREATE_NEW,
                                        StandardOpenOption.WRITE
                                )
                        )
        ) {

            output.setLevel(9);

            for (Path file :
                    regularFiles(release)) {

                String name = portablePath(
                        release.relativize(file)
                );

                ZipEntry entry =
                        new ZipEntry(name);

                output.putNextEntry(entry);

                Files.copy(file, output);

                output.closeEntry();
            }
        }

        return zip;
    }

    // ==========================================
    // INDEPENDENT ZIP VERIFICATION
    // ==========================================

    public static boolean verifyZip(
            Path release,
            Path zip
    ) throws IOException {

        if (!Files.isRegularFile(zip)) {
            return false;
        }

        Set<String> expected =
                new HashSet<>();

        for (Path file :
                regularFiles(release)) {

            expected.add(
                    portablePath(
                            release.relativize(file)
                    )
            );
        }

        Set<String> visited =
                new HashSet<>();

        try (
                ZipFile archive =
                        new ZipFile(zip.toFile())
        ) {

            var entries = archive.entries();

            while (entries.hasMoreElements()) {

                ZipEntry entry =
                        entries.nextElement();

                String name =
                        entry.getName();

                if (entry.isDirectory()) {
                    return false;
                }

                if (!expected.contains(name)) {
                    return false;
                }

                if (!visited.add(name)) {
                    return false;
                }

                Path original = safeResolve(
                        release,
                        Path.of(name)
                );

                if (entry.getSize()
                        != Files.size(original)) {

                    return false;
                }

                try (
                        InputStream input =
                                archive.getInputStream(
                                        entry
                                )
                ) {

                    if (!sha256(input).equals(
                            sha256(original)
                    )) {

                        return false;
                    }
                }
            }
        }

        return visited.equals(expected);
    }

    // ==========================================
    // RELEASE DIRECTORY MANAGEMENT
    // ==========================================

    private static Path createReleaseDirectory()
            throws IOException {

        Files.createDirectories(
                RELEASES_DIRECTORY
        );

        String timestamp =
                LocalDateTime.now().format(
                        DateTimeFormatter.ofPattern(
                                "yyyyMMdd_HHmmss"
                        )
                );

        return Files.createTempDirectory(
                RELEASES_DIRECTORY,
                "SiliconRoute_" + VERSION
                        + "_" + timestamp + "_"
        );
    }

    public static Path findLatestRelease()
            throws IOException {

        Path pointer =
                RELEASES_DIRECTORY.resolve(
                        "latest_release.txt"
                );

        String name = Files.readString(pointer)
                .strip();

        if (!name.startsWith(
                "SiliconRoute_" + VERSION + "_"
        )
                || name.contains("/")
                || name.contains("\\")) {

            throw new IOException(
                    "Invalid latest release pointer"
            );
        }

        Path directory = safeResolve(
                RELEASES_DIRECTORY,
                Path.of(name)
        );

        if (!Files.isDirectory(
                directory,
                LinkOption.NOFOLLOW_LINKS
        )) {

            throw new IOException(
                    "Latest release directory missing"
            );
        }

        return directory;
    }

    // ==========================================
    // MAIN RELEASE PACKAGING PIPELINE
    // ==========================================

    public static PackageResult createRelease()
            throws Exception {

        long started =
                System.nanoTime();

        Catalog catalog =
                StudioProjectCatalog.load();

        Path project =
                locateProjectDirectory();

        Path root =
                catalog.root().toRealPath();

        Path release =
                createReleaseDirectory();

        Path data =
                release.resolve("SiliconRoute_EDA");

        Files.createDirectories(data);

        Set<Path> copied =
                new HashSet<>();

        System.out.println(
                "Source project: " + project
        );

        System.out.println(
                "Collecting SiliconRoute Java sources..."
        );

        int sources =
                copyJavaSources(project, release);

        System.out.println(
                "Collecting real hardware netlists..."
        );

        int netlists = copyNetlists(
                root,
                data,
                copied
        );

        int verilog = copyVerilog(
                root,
                data,
                copied
        );

        System.out.println(
                "Collecting benchmark reports "
                + "and visualizations..."
        );

        int artifacts = copyArtifacts(
                catalog,
                root,
                data,
                copied
        );

        requireReleaseEvidence(data);

        System.out.println(
                "Generating project documentation..."
        );

        writeReadme(
                release,
                sources,
                artifacts,
                verilog
        );

        writeResults(
                release,
                catalog
        );

        writeArchitecture(release);

        writeResumeSummary(
                release,
                catalog
        );

        System.out.println(
                "Generating SHA-256 manifest..."
        );

        int manifestEntries =
                writeManifest(release);

        if (!verifyManifest(release)) {

            throw new IOException(
                    "Release manifest validation failed"
            );
        }

        System.out.println(
                "Creating compressed ZIP archive..."
        );

        Path zip = createZip(release);

        System.out.println(
                "Independently verifying ZIP content..."
        );

        if (!verifyZip(release, zip)) {

            throw new IOException(
                    "ZIP verification failed"
            );
        }

        Files.writeString(
                RELEASES_DIRECTORY.resolve(
                        "latest_release.txt"
                ),
                release.getFileName().toString()
                        + System.lineSeparator(),
                StandardCharsets.UTF_8,
                StandardOpenOption.CREATE,
                StandardOpenOption.TRUNCATE_EXISTING,
                StandardOpenOption.WRITE
        );

        return new PackageResult(
                release,
                zip,
                sources,
                netlists,
                verilog,
                artifacts,
                manifestEntries,
                Files.size(zip),
                (System.nanoTime() - started)
                        / 1_000_000.0
        );
    }

    // ==========================================
    // REQUIRED RELEASE EVIDENCE
    // ==========================================

    private static void requireReleaseEvidence(
            Path data
    ) throws IOException {

        List<String> required = List.of(
                "v18_final_reports/"
                + "v18_final_test_summary.txt",

                "timing_power_visuals/"
                + "alu_timing_power_dashboard.png",

                "studio_catalog_reports/"
                + "studio_design_catalog.csv",

                "studio_visuals/"
                + "siliconroute_v19_studio_overview.png"
        );

        for (String relative : required) {

            Path file = data.resolve(relative);

            if (!Files.isRegularFile(file)
                    || Files.size(file) == 0) {

                throw new IOException(
                        "Required release evidence missing: "
                        + relative
                );
            }
        }

        Path image = data.resolve(
                "studio_visuals/"
                + "siliconroute_v19_studio_overview.png"
        );

        if (!isExpectedPng(image)) {

            throw new IOException(
                    "V19 studio PNG must be 2400 x 1800"
            );
        }
    }

    private static boolean isExpectedPng(
            Path file
    ) throws IOException {

        BufferedImage image =
                ImageIO.read(file.toFile());

        return image != null
                && image.getWidth() == 2400
                && image.getHeight() == 1800;
    }

    // ==========================================
    // INTEGRATION TEST SUPPORT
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

    // ==========================================
    // RELEASE INTEGRATION TESTS
    // ==========================================

    private static void runTests(
            PackageResult result
    ) throws Exception {

        Path release =
                result.releaseDirectory();

        Path data =
                release.resolve("SiliconRoute_EDA");

        test(
                "SiliconRoute Java source collection",
                result.sourceFiles() > 0
        );

        test(
                "Unified Studio source included",
                Files.isRegularFile(
                        release.resolve(
                                "src/com/siliconroute/studio/"
                                + "SiliconRouteStudio.java"
                        )
                )
        );

        test(
                "All five real hardware netlists",
                result.netlists() == 5
                        && DESIGNS.stream().allMatch(
                                design ->
                                        Files.isRegularFile(
                                                data.resolve(
                                                        design
                                                        + ".json"
                                                )
                                        )
                        )
        );

        test(
                "Previous benchmark artifacts included",
                result.artifactFiles() > 0
        );

        test(
                "V18 integration report preserved",
                Files.isRegularFile(
                        data.resolve(
                                "v18_final_reports/"
                                + "v18_final_test_summary.txt"
                        )
                )
        );

        test(
                "V19 dashboard export 2400 x 1800",
                isExpectedPng(
                        data.resolve(
                                "studio_visuals/"
                                + "siliconroute_v19_studio_overview.png"
                        )
                )
        );

        test(
                "All four documentation files generated",
                List.of(
                        "README.md",
                        "PROJECT_RESULTS.md",
                        "ARCHITECTURE.md",
                        "RESUME_SUMMARY.md"
                ).stream().allMatch(
                        name -> Files.isRegularFile(
                                release.resolve(name)
                        )
                )
        );

        test(
                "Manifest file accounting",
                manifest(release).size()
                        == result.manifestEntries()
        );

        test(
                "SHA-256 manifest integrity verified",
                verifyManifest(release)
        );

        test(
                "ZIP archive generated",
                result.zipBytes() > 0
                        && Files.isRegularFile(
                                result.zipFile()
                        )
        );

        test(
                "Every ZIP entry matches packaged content",
                verifyZip(
                        release,
                        result.zipFile()
                )
        );

        test(
                "Latest release reference verified",
                findLatestRelease().equals(
                        release
                )
        );
    }

    // ==========================================
    // FINAL RELEASE REPORT
    // ==========================================

    private static void printReport(
            PackageResult result
    ) {

        System.out.println();

        System.out.println(
                "=========================================="
        );

        System.out.println(
                "FINAL RELEASE PACKAGING REPORT"
        );

        System.out.println(
                "=========================================="
        );

        System.out.println(
                "Version: SiliconRoute V19"
        );

        System.out.println(
                "Java source files: "
                + result.sourceFiles()
        );

        System.out.println(
                "Hardware netlists: "
                + result.netlists()
        );

        System.out.println(
                "Available Verilog files: "
                + result.verilogFiles()
        );

        System.out.println(
                "Collected report artifacts: "
                + result.artifactFiles()
        );

        System.out.println(
                "Documentation files: 4"
        );

        System.out.println(
                "Manifest entries: "
                + result.manifestEntries()
        );

        System.out.println(
                "Checksum algorithm: SHA-256"
        );

        System.out.printf(
                Locale.US,
                "ZIP size: %.3f MiB%n",
                result.zipMegabytes()
        );

        System.out.println(
                "Release directory: "
                + result.releaseDirectory()
        );

        System.out.println(
                "Release ZIP: "
                + result.zipFile()
        );

        System.out.printf(
                Locale.US,
                "Execution time: %.4f seconds%n",
                result.elapsedMilliseconds() / 1000.0
        );

        System.out.println();

        System.out.println(
                "SOURCE COPY INTEGRITY: VERIFIED"
        );

        System.out.println(
                "HARDWARE NETLISTS: PRESERVED"
        );

        System.out.println(
                "PREVIOUS REPORTS: PRESERVED"
        );

        System.out.println(
                "MANIFEST VALIDATION: PASSED"
        );

        System.out.println(
                "ZIP CONTENT VERIFICATION: PASSED"
        );

        System.out.println(
                "RELEASE TYPE: SOURCE AND EVIDENCE"
        );

        System.out.println(
                "MANUFACTURING SIGN-OFF: NOT PERFORMED"
        );

        System.out.println();

        System.out.println(
                "=========================================="
        );

        System.out.println(
                "ALL " + passedTests
                + " RELEASE PACKAGING TESTS PASSED!"
        );

        System.out.println();

        System.out.println(
                "SILICONROUTE V19 RELEASE SNAPSHOT CREATED!"
        );

        System.out.println(
                "DAY 20 STEP 3 COMPLETE!"
        );

        System.out.println();

        System.out.println(
                "NEXT: ReleaseTest.java"
        );

        System.out.println(
                "=========================================="
        );
    }

    // ==========================================
    // MAIN METHOD
    // ==========================================

    public static void main(String[] args)
            throws Exception {

        passedTests = 0;

        System.out.println(
                "=========================================="
        );

        System.out.println(
                "SILICONROUTE V19 - RELEASE PACKAGER"
        );

        System.out.println(
                "DAY 20 - STEP 3"
        );

        System.out.println(
                "=========================================="
        );

        System.out.println();

        PackageResult result =
                createRelease();

        System.out.println();

        System.out.println(
                "RUNNING RELEASE PACKAGING TESTS"
        );

        System.out.println(
                "------------------------------------------"
        );

        runTests(result);

        printReport(result);
    }
}