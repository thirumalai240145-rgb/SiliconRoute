package com.siliconroute.placementopt;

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
import java.util.Objects;
import java.util.Set;

import com.siliconroute.eda.YosysDesign;
import com.siliconroute.eda.YosysNetlistImporter;
import com.siliconroute.eda.YosysCell.BitRef;

import com.siliconroute.floorplan.RealGatePlacer.PlacedGate;

import com.siliconroute.realrouting.MultiLayerRouter;
import com.siliconroute.realrouting.MultiLayerRouter.DesignRoutingResult;
import com.siliconroute.realrouting.MultiLayerRouter.NetRouteResult;
import com.siliconroute.realrouting.MultiLayerRouter.RouterOptions;

import com.siliconroute.realrouting.PhysicalNetlistBuilder;
import com.siliconroute.realrouting.PhysicalNetlistBuilder.PhysicalNetlist;

import com.siliconroute.realrouting.RoutingConfig;
import com.siliconroute.realrouting.RoutingGrid;
import com.siliconroute.realrouting.RoutingNet;
import com.siliconroute.realrouting.RoutingPin;
import com.siliconroute.realrouting.RoutingPin.GridPoint;
import com.siliconroute.realrouting.RoutingPin.PinKey;
import com.siliconroute.realrouting.RoutingValidator;

import com.siliconroute.optimization.RipUpRerouteEngine;
import com.siliconroute.optimization.RipUpRerouteEngine.RoutingState;
import com.siliconroute.optimization.RipUpRerouteEngine.RoutingMetrics;
import com.siliconroute.optimization.RipUpRerouteEngine.IntegrityReport;

public final class PlacementRoutingBridge {

    public static final String VERSION = "V15";

    private static final Path EDA_DIRECTORY = Path.of(
            System.getProperty("user.home"),
            "Documents",
            "SiliconRoute_EDA"
    );

    private static final Path OUTPUT_DIRECTORY =
            EDA_DIRECTORY.resolve(
                    "placement_routing_reports"
            );

    private static int passedTests = 0;

    // ==================================================
    // ROUTING BENCHMARK RESULT
    // ==================================================

    public record RoutingRun(
            String name,
            DesignRoutingResult routing,
            RoutingMetrics metrics,
            IntegrityReport integrity,
            Set<PinKey> connectedPins,
            long shortCircuits,
            boolean replayOwnershipMatches,
            double elapsedMilliseconds
    ) {

        public RoutingRun {

            connectedPins =
                    Set.copyOf(connectedPins);
        }

        public boolean isIntegrityValid() {

            return integrity.isIntegrityValid()

                    && shortCircuits == 0

                    && replayOwnershipMatches

                    && routing.getGrid().isValid();
        }

        public double connectivity() {

            return metrics.getConnectivityPercentage();
        }
    }

    // ==================================================
    // BEFORE-AND-AFTER COMPARISON
    // ==================================================

    public record Comparison(
            PhysicalNetlist original,
            PhysicalNetlist optimized,
            RoutingRun originalRun,
            RoutingRun optimizedRun,
            int movedGates,
            int movedPins,
            Set<PinKey> gainedSinks,
            Set<PinKey> lostSinks,
            int addedObstacles,
            int removedObstacles
    ) {

        public Comparison {

            gainedSinks =
                    Set.copyOf(gainedSinks);

            lostSinks =
                    Set.copyOf(lostSinks);
        }

        public int netSinkGain() {

            return optimizedRun.metrics()
                    .connectedSinks()

                    - originalRun.metrics()
                    .connectedSinks();
        }

        public double connectivityGain() {

            return optimizedRun.connectivity()

                    - originalRun.connectivity();
        }

        public long hpwlReduction() {

            return original.getTotalHPWL()

                    - optimized.getTotalHPWL();
        }

        public double hpwlReductionPercentage() {

            if (original.getTotalHPWL() == 0) {

                return 0.0;
            }

            return hpwlReduction()
                    * 100.0
                    / original.getTotalHPWL();
        }

        public String assessment() {

            if (!optimizedRun.isIntegrityValid()) {

                return "INTEGRITY_FAILURE";
            }

            if (netSinkGain() > 0) {

                return "CONNECTIVITY_IMPROVED";
            }

            if (netSinkGain() < 0) {

                return "CONNECTIVITY_REGRESSED";
            }

            return "CONNECTIVITY_UNCHANGED";
        }
    }

    // ==================================================
    // DEFAULT CONTROLLED ROUTER SETTINGS
    // ==================================================

    public static RouterOptions routingOptions() {

        return new RouterOptions(
                250000,
                4,
                1,
                8,
                3,
                2,
                5
        );
    }

    // ==================================================
    // REBUILD PHYSICAL NETLIST
    // ==================================================

    public PhysicalNetlist rebuild(
            YosysDesign design,
            PhysicalNetlist reference,
            List<PlacedGate> requestedPlacement
    ) {

        Objects.requireNonNull(design);
        Objects.requireNonNull(reference);
        Objects.requireNonNull(requestedPlacement);

        PhysicalNetlist rebuilt =
                PhysicalNetlistBuilder.rebuildFromPlacement(
                        design,
                        reference,
                        requestedPlacement
                );

        if (!rebuilt.isReadyForRouting()) {

            throw new IllegalStateException(
                    "Rebuilt physical netlist is invalid: "
                    + rebuilt.getErrors()
            );
        }

        if (!indexPlacement(
                requestedPlacement
        ).equals(
                indexPlacement(
                        rebuilt.getPlacedGates()
                )
        )) {

            throw new IllegalStateException(
                    "Requested gate coordinates "
                    + "were not preserved"
            );
        }

        if (!samePinIdentities(
                reference,
                rebuilt)) {

            throw new IllegalStateException(
                    "Physical pin identities changed"
            );
        }

        if (!sameElectricalNets(
                reference,
                rebuilt)) {

            throw new IllegalStateException(
                    "Electrical connectivity changed"
            );
        }

        if (!sameExternalTerminals(
                reference,
                rebuilt)) {

            throw new IllegalStateException(
                    "External terminal positions changed"
            );
        }

        return rebuilt;
    }

    // ==================================================
    // PERFORM ACTUAL ROUTING
    // ==================================================

    public RoutingRun route(
            String name,
            PhysicalNetlist netlist,
            RouterOptions options
    ) {

        if (!netlist.isReadyForRouting()) {

            throw new IllegalArgumentException(
                    "Physical netlist is not ready for routing"
            );
        }

        long start = System.nanoTime();

        DesignRoutingResult routing =
                new MultiLayerRouter(
                        options
                ).route(netlist);

        double routingTime =
                elapsed(start);

        // Reconstruct the routing state independently.

        RoutingState replay =
                RoutingState.from(routing);

        RoutingMetrics metrics =
                replay.getMetrics();

        IntegrityReport integrity =
                RipUpRerouteEngine.validateState(
                        replay
                );

        var standardValidation =
                RoutingValidator.validate(
                        routing
                );

        boolean ownershipMatches =
                replay.getWireOwners().equals(
                        routing.getGrid()
                                .getWireOwners()
                );

        return new RoutingRun(
                name,
                routing,
                metrics,
                integrity,
                replay.getConnectedPins(),
                standardValidation
                        .getShortCircuitCount(),
                ownershipMatches,
                routingTime
        );
    }

    // ==================================================
    // COMPARE PLACEMENT ROUTING RESULTS
    // ==================================================

    public Comparison compare(
            PhysicalNetlist original,
            PhysicalNetlist optimized,
            RouterOptions options
    ) {

        if (!sameElectricalNets(
                original,
                optimized)) {

            throw new IllegalArgumentException(
                    "Cannot compare different electrical designs"
            );
        }

        if (!sameExternalTerminals(
                original,
                optimized)) {

            throw new IllegalArgumentException(
                    "External terminals differ"
            );
        }

        System.out.println(
                "Routing original placement..."
        );

        RoutingRun originalRun =
                route(
                        "ORIGINAL_PLACEMENT",
                        original,
                        options
                );

        System.out.println(
                "Routing optimized placement..."
        );

        RoutingRun optimizedRun =
                route(
                        "OPTIMIZED_PLACEMENT",
                        optimized,
                        options
                );

        Set<PinKey> gained =
                new HashSet<>(
                        optimizedRun.connectedPins()
                );

        gained.removeAll(
                originalRun.connectedPins()
        );

        Set<PinKey> lost =
                new HashSet<>(
                        originalRun.connectedPins()
                );

        lost.removeAll(
                optimizedRun.connectedPins()
        );

        RoutingGrid originalGrid =
                RoutingGrid.fromPhysicalNetlist(
                        original
                );

        RoutingGrid optimizedGrid =
                RoutingGrid.fromPhysicalNetlist(
                        optimized
                );

        Set<GridPoint> added =
                new HashSet<>(
                        optimizedGrid.getObstacles()
                );

        added.removeAll(
                originalGrid.getObstacles()
        );

        Set<GridPoint> removed =
                new HashSet<>(
                        originalGrid.getObstacles()
                );

        removed.removeAll(
                optimizedGrid.getObstacles()
        );

        return new Comparison(
                original,
                optimized,
                originalRun,
                optimizedRun,
                countMovedGates(
                        original,
                        optimized
                ),
                countMovedPins(
                        original,
                        optimized
                ),
                gained,
                lost,
                added.size(),
                removed.size()
        );
    }

    // ==================================================
    // GATE INDEX
    // ==================================================

    private static Map<String, PlacedGate> indexPlacement(
            List<PlacedGate> placement
    ) {

        Map<String, PlacedGate> index =
                new LinkedHashMap<>();

        for (PlacedGate gate : placement) {

            if (index.putIfAbsent(
                    gate.instanceName(),
                    gate
            ) != null) {

                throw new IllegalArgumentException(
                        "Duplicate physical gate: "
                        + gate.instanceName()
                );
            }
        }

        return index;
    }

    // ==================================================
    // CHECK EXACT PIN IDENTITIES
    // ==================================================

    private static boolean samePinIdentities(
            PhysicalNetlist first,
            PhysicalNetlist second
    ) {

        if (!first.getPinIndex().keySet().equals(
                second.getPinIndex().keySet())) {

            return false;
        }

        for (PinKey key :
                first.getPinIndex().keySet()) {

            RoutingPin a =
                    first.getPinIndex().get(key);

            RoutingPin b =
                    second.getPinIndex().get(key);

            if (!a.getBit().equals(b.getBit())

                    || a.isExternal() != b.isExternal()

                    || a.isSink() != b.isSink()) {

                return false;
            }
        }

        return true;
    }

    // ==================================================
    // CHECK COMPLETE ELECTRICAL CONNECTIVITY
    // ==================================================

    private static boolean sameElectricalNets(
            PhysicalNetlist first,
            PhysicalNetlist second
    ) {

        if (!samePinIdentities(
                first,
                second)) {

            return false;
        }

        if (!first.getNetIndex().keySet().equals(
                second.getNetIndex().keySet())) {

            return false;
        }

        for (BitRef bit :
                first.getNetIndex().keySet()) {

            RoutingNet a =
                    first.getNetIndex().get(bit);

            RoutingNet b =
                    second.getNetIndex().get(bit);

            if (!a.getName().equals(b.getName())

                    || a.getStatus() != b.getStatus()

                    || a.getDriverCount()
                    != b.getDriverCount()

                    || a.getSinkCount()
                    != b.getSinkCount()

                    || a.getBidirectionalCount()
                    != b.getBidirectionalCount()) {

                return false;
            }

            if (!new HashSet<>(
                    a.getAliases()
            ).equals(
                    new HashSet<>(
                            b.getAliases()
                    )
            )) {

                return false;
            }

            Set<PinKey> firstPins =
                    new HashSet<>();

            Set<PinKey> secondPins =
                    new HashSet<>();

            for (RoutingPin pin : a.getPins()) {

                firstPins.add(pin.getKey());
            }

            for (RoutingPin pin : b.getPins()) {

                secondPins.add(pin.getKey());
            }

            if (!firstPins.equals(secondPins)) {

                return false;
            }
        }

        return true;
    }

    // ==================================================
    // CHECK EXTERNAL TERMINAL PRESERVATION
    // ==================================================

    private static boolean sameExternalTerminals(
            PhysicalNetlist first,
            PhysicalNetlist second
    ) {

        if (first.getExternalPinCount()
                != second.getExternalPinCount()) {

            return false;
        }

        for (RoutingPin pin : first.getPins()) {

            if (!pin.isExternal()) {

                continue;
            }

            RoutingPin other =
                    second.getPinIndex()
                            .get(pin.getKey());

            if (other == null

                    || !other.isExternal()

                    || !pin.getLocation().equals(
                            other.getLocation()
                    )

                    || !pin.getBit().equals(
                            other.getBit()
                    )) {

                return false;
            }
        }

        return true;
    }

    // ==================================================
    // CHECK LOCAL GATE PIN OFFSETS
    // ==================================================

    private static boolean sameGatePinOffsets(
            PhysicalNetlist first,
            PhysicalNetlist second
    ) {

        Map<String, PlacedGate> firstGates =
                indexPlacement(
                        first.getPlacedGates()
                );

        Map<String, PlacedGate> secondGates =
                indexPlacement(
                        second.getPlacedGates()
                );

        for (RoutingPin pin : first.getPins()) {

            if (!pin.isGatePin()) {

                continue;
            }

            RoutingPin other =
                    second.getPinIndex()
                            .get(pin.getKey());

            if (other == null) {

                return false;
            }

            PlacedGate a =
                    firstGates.get(
                            pin.getOwnerName()
                    );

            PlacedGate b =
                    secondGates.get(
                            other.getOwnerName()
                    );

            if (a == null || b == null) {

                return false;
            }

            int firstOffsetX =
                    pin.getX() - a.x();

            int firstOffsetY =
                    pin.getY() - a.y();

            int secondOffsetX =
                    other.getX() - b.x();

            int secondOffsetY =
                    other.getY() - b.y();

            if (firstOffsetX != secondOffsetX

                    || firstOffsetY != secondOffsetY

                    || pin.getLayer()
                    != other.getLayer()) {

                return false;
            }
        }

        return true;
    }

    // ==================================================
    // COUNT MOVED PHYSICAL GATES
    // ==================================================

    private static int countMovedGates(
            PhysicalNetlist first,
            PhysicalNetlist second
    ) {

        Map<String, PlacedGate> index =
                indexPlacement(
                        first.getPlacedGates()
                );

        int count = 0;

        for (PlacedGate gate :
                second.getPlacedGates()) {

            PlacedGate original =
                    index.get(
                            gate.instanceName()
                    );

            if (original == null) {

                throw new IllegalStateException(
                        "Unknown optimized gate"
                );
            }

            if (original.x() != gate.x()

                    || original.y() != gate.y()

                    || original.rowIndex()
                    != gate.rowIndex()) {

                count++;
            }
        }

        return count;
    }

    // ==================================================
    // COUNT MOVED PHYSICAL PINS
    // ==================================================

    private static int countMovedPins(
            PhysicalNetlist first,
            PhysicalNetlist second
    ) {

        int count = 0;

        for (RoutingPin pin : first.getPins()) {

            RoutingPin other =
                    second.getPinIndex()
                            .get(pin.getKey());

            if (other == null) {

                throw new IllegalStateException(
                        "Missing physical pin"
                );
            }

            if (!pin.getLocation().equals(
                    other.getLocation())) {

                count++;
            }
        }

        return count;
    }

    // ==================================================
    // PHYSICAL PIN LOCATION SNAPSHOT
    // ==================================================

    private static Map<PinKey, GridPoint> pinSnapshot(
            PhysicalNetlist netlist
    ) {

        Map<PinKey, GridPoint> result =
                new LinkedHashMap<>();

        for (RoutingPin pin : netlist.getPins()) {

            result.put(
                    pin.getKey(),
                    pin.getLocation()
            );
        }

        return Map.copyOf(result);
    }

    // ==================================================
    // VERIFY GRID PIN REGISTRATION
    // ==================================================

    private static boolean verifyGridPins(
            PhysicalNetlist netlist,
            RoutingGrid grid
    ) {

        for (RoutingPin pin : netlist.getPins()) {

            var registered =
                    grid.getPin(
                            pin.getLocation()
                    );

            if (registered.isEmpty()) {

                return false;
            }

            RoutingPin actual =
                    registered.get();

            if (!actual.getKey().equals(
                    pin.getKey()
            )

                    || !actual.getBit().equals(
                            pin.getBit()
                    )) {

                return false;
            }
        }

        return true;
    }

    // ==================================================
    // VERIFY OBSTACLE COORDINATES
    // ==================================================

    private static boolean validObstacles(
            RoutingGrid grid,
            RoutingConfig config
    ) {

        for (GridPoint point :
                grid.getObstacles()) {

            if (!config.isValidNode(
                    point.x(),
                    point.y(),
                    point.layer()
            )) {

                return false;
            }
        }

        return true;
    }

    // ==================================================
    // ROUTING RESULT INDEX
    // ==================================================

    private static Map<BitRef, NetRouteResult> routeIndex(
            DesignRoutingResult routing
    ) {

        Map<BitRef, NetRouteResult> result =
                new LinkedHashMap<>();

        for (NetRouteResult route :
                routing.getResults()) {

            if (result.putIfAbsent(
                    route.net().getBit(),
                    route
            ) != null) {

                throw new IllegalStateException(
                        "Duplicate routing result"
                );
            }
        }

        return result;
    }

    private static double elapsed(long start) {

        return (System.nanoTime() - start)
                / 1_000_000.0;
    }

    // ==================================================
    // SUMMARY REPORT
    // ==================================================

    public String createReport(
            Comparison comparison,
            PlacementCongestionAnalyzer.Result historical
    ) {

        StringBuilder output =
                new StringBuilder();

        PhysicalNetlist original =
                comparison.original();

        PhysicalNetlist optimized =
                comparison.optimized();

        RoutingRun before =
                comparison.originalRun();

        RoutingRun after =
                comparison.optimizedRun();

        output.append(
                "==========================================\n"
        );

        output.append(
                "SILICONROUTE V15 - PLACEMENT ROUTING BRIDGE\n"
        );

        output.append(
                "==========================================\n\n"
        );

        output.append("Module: ")
                .append(original.getModuleName())
                .append('\n');

        output.append("Die: ")
                .append(
                        original.getConfig().getGridWidth()
                )
                .append(" x ")
                .append(
                        original.getConfig().getGridHeight()
                )
                .append('\n');

        output.append("Metal layers: ")
                .append(
                        original.getConfig().getLayerCount()
                )
                .append('\n');

        output.append("Physical gates: ")
                .append(original.getGateCount())
                .append('\n');

        output.append("Electrical nets: ")
                .append(original.getNetCount())
                .append('\n');

        output.append("Physical pins: ")
                .append(original.getPinCount())
                .append('\n');

        output.append("External terminals: ")
                .append(original.getTerminalCount())
                .append('\n');

        output.append("Moved gates: ")
                .append(comparison.movedGates())
                .append('\n');

        output.append("Moved physical pins: ")
                .append(comparison.movedPins())
                .append('\n');

        output.append("Added obstacle nodes: ")
                .append(comparison.addedObstacles())
                .append('\n');

        output.append("Removed obstacle nodes: ")
                .append(comparison.removedObstacles())
                .append('\n');

        output.append(
                "\nHISTORICAL V14 REFERENCE\n"
        );

        output.append(
                "------------------------------------------\n"
        );

        output.append(
                String.format(
                        Locale.US,
                        "Negotiated connectivity: %.4f%%%n",
                        historical.connectivityPercentage()
                )
        );

        output.append("Connected sinks: ")
                .append(historical.connectedSinks())
                .append('\n');

        output.append("Failed sinks: ")
                .append(historical.failedSinks())
                .append('\n');

        output.append(
                "Historical optimizer: "
                + "NegotiatedCongestionRouter\n"
        );

        output.append(
                "\nCONTROLLED ROUTING BENCHMARK\n"
        );

        output.append(
                "------------------------------------------\n"
        );

        output.append(
                String.format(
                        Locale.US,
                        "%-28s %13s %13s%n",
                        "Metric",
                        "Original",
                        "Optimized"
                )
        );

        metric(
                output,
                "HPWL",
                original.getTotalHPWL(),
                optimized.getTotalHPWL()
        );

        metric(
                output,
                "Manhattan MST",
                original.getTotalMSTLength(),
                optimized.getTotalMSTLength()
        );

        metric(
                output,
                "Connected sinks",
                before.metrics().connectedSinks(),
                after.metrics().connectedSinks()
        );

        metric(
                output,
                "Failed sinks",
                before.metrics().failedSinks(),
                after.metrics().failedSinks()
        );

        metric(
                output,
                "Fully routed nets",
                before.metrics().fullyRoutedNets(),
                after.metrics().fullyRoutedNets()
        );

        metric(
                output,
                "Open nets",
                before.metrics().getOpenNetCount(),
                after.metrics().getOpenNetCount()
        );

        metric(
                output,
                "Connectivity percent",
                before.connectivity(),
                after.connectivity()
        );

        metric(
                output,
                "Wire length",
                before.metrics().wireLength(),
                after.metrics().wireLength()
        );

        metric(
                output,
                "Vias",
                before.metrics().viaCount(),
                after.metrics().viaCount()
        );

        metric(
                output,
                "Short circuits",
                before.shortCircuits(),
                after.shortCircuits()
        );

        metric(
                output,
                "Elapsed milliseconds",
                before.elapsedMilliseconds(),
                after.elapsedMilliseconds()
        );

        output.append(
                "\nIMPROVEMENT ANALYSIS\n"
        );

        output.append(
                "------------------------------------------\n"
        );

        output.append("HPWL reduction: ")
                .append(comparison.hpwlReduction())
                .append('\n');

        output.append(
                String.format(
                        Locale.US,
                        "HPWL reduction percent: %.4f%%%n",
                        comparison.hpwlReductionPercentage()
                )
        );

        output.append("Newly connected sink identities: ")
                .append(comparison.gainedSinks().size())
                .append('\n');

        output.append("Lost sink identities: ")
                .append(comparison.lostSinks().size())
                .append('\n');

        output.append("Net connected sink gain: ")
                .append(comparison.netSinkGain())
                .append('\n');

        output.append(
                String.format(
                        Locale.US,
                        "Connectivity gain: %.4f "
                        + "percentage points%n",
                        comparison.connectivityGain()
                )
        );

        output.append(
                String.format(
                        Locale.US,
                        "Difference from V14 negotiated result: "
                        + "%.4f percentage points%n",
                        after.connectivity()
                        - historical.connectivityPercentage()
                )
        );

        output.append(
                "\nVALIDATION\n"
        );

        output.append(
                "------------------------------------------\n"
        );

        output.append("Original integrity: ")
                .append(
                        before.isIntegrityValid()
                                ? "PASSED"
                                : "FAILED"
                )
                .append('\n');

        output.append("Optimized integrity: ")
                .append(
                        after.isIntegrityValid()
                                ? "PASSED"
                                : "FAILED"
                )
                .append('\n');

        output.append("Original routing status: ")
                .append(
                        before.integrity().getStatus()
                )
                .append('\n');

        output.append("Optimized routing status: ")
                .append(
                        after.integrity().getStatus()
                )
                .append('\n');

        output.append("Placement assessment: ")
                .append(comparison.assessment())
                .append('\n');

        output.append(
                "\nSame router settings: VERIFIED\n"
        );

        output.append(
                "New routing performed: YES\n"
        );

        output.append(
                "V14 reports overwritten: NO\n"
        );

        output.append(
                "Further negotiated optimization: PENDING\n"
        );

        output.append(
                "Manufacturing sign-off: NOT PERFORMED\n"
        );

        output.append(
                "Timing values: SINGLE RUN\n"
        );

        output.append(
                "Historical V14 result uses "
                + "a different optimization algorithm.\n"
        );

        return output.toString();
    }

    private static void metric(
            StringBuilder output,
            String name,
            double before,
            double after
    ) {

        output.append(
                String.format(
                        Locale.US,
                        "%-28s %13.4f %13.4f%n",
                        name,
                        before,
                        after
                )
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
            Path directory,
            String filename,
            String content
    ) throws IOException {

        Path file =
                directory.resolve(filename);

        Files.writeString(
                file,
                content,
                StandardCharsets.UTF_8
        );

        return file;
    }

    // ==================================================
    // ROUTING PATH CSV
    // ==================================================

    private static String createPathsCsv(
            RoutingRun run
    ) {

        StringBuilder output =
                new StringBuilder();

        row(
                output,
                "Scenario",
                "Net",
                "Electrical_Bit",
                "Path_Index",
                "Point_Index",
                "X",
                "Y",
                "Layer"
        );

        for (NetRouteResult route :
                run.routing().getResults()) {

            int pathIndex = 0;

            for (List<GridPoint> path :
                    route.paths()) {

                int pointIndex = 0;

                for (GridPoint point : path) {

                    row(
                            output,
                            run.name(),
                            route.net().getName(),
                            route.net().getBit(),
                            pathIndex,
                            pointIndex,
                            point.x(),
                            point.y(),
                            point.layer()
                    );

                    pointIndex++;
                }

                pathIndex++;
            }
        }

        return output.toString();
    }

    // ==================================================
    // EXPORT ALL EIGHT REPORTS
    // ==================================================

    public List<Path> export(
            Comparison comparison,
            PlacementCongestionAnalyzer.Result historical,
            Path directory
    ) throws IOException {

        Files.createDirectories(directory);

        List<Path> files =
                new ArrayList<>();

        PhysicalNetlist original =
                comparison.original();

        PhysicalNetlist optimized =
                comparison.optimized();

        RoutingRun before =
                comparison.originalRun();

        RoutingRun after =
                comparison.optimizedRun();

        // ==============================================
        // FILE 1: SUMMARY
        // ==============================================

        files.add(
                write(
                        directory,
                        "alu_placement_routing_summary.txt",
                        createReport(
                                comparison,
                                historical
                        )
                )
        );

        // ==============================================
        // FILE 2: BENCHMARK
        // ==============================================

        StringBuilder benchmark =
                new StringBuilder();

        row(
                benchmark,
                "Scenario",
                "Gates",
                "Nets",
                "Pins",
                "Layers",
                "HPWL",
                "MST",
                "Connected_Sinks",
                "Failed_Sinks",
                "Fully_Routed_Nets",
                "Open_Nets",
                "Connectivity_Percent",
                "Wire_Length",
                "Vias",
                "Short_Circuits",
                "Integrity_Valid",
                "Routing_Status",
                "Elapsed_ms"
        );

        for (RoutingRun run :
                List.of(before, after)) {

            PhysicalNetlist netlist =
                    run.routing().getNetlist();

            row(
                    benchmark,
                    run.name(),
                    netlist.getGateCount(),
                    netlist.getNetCount(),
                    netlist.getPinCount(),
                    netlist.getConfig()
                            .getLayerCount(),
                    netlist.getTotalHPWL(),
                    netlist.getTotalMSTLength(),
                    run.metrics().connectedSinks(),
                    run.metrics().failedSinks(),
                    run.metrics().fullyRoutedNets(),
                    run.metrics().getOpenNetCount(),
                    run.connectivity(),
                    run.metrics().wireLength(),
                    run.metrics().viaCount(),
                    run.shortCircuits(),
                    run.isIntegrityValid(),
                    run.integrity().getStatus(),
                    run.elapsedMilliseconds()
            );
        }

        files.add(
                write(
                        directory,
                        "alu_placement_routing_benchmark.csv",
                        benchmark.toString()
                )
        );

        // ==============================================
        // FILE 3: PIN COMPARISON
        // ==============================================

        StringBuilder pins =
                new StringBuilder();

        row(
                pins,
                "Pin_Key",
                "Owner",
                "Electrical_Bit",
                "External",
                "Original_X",
                "Original_Y",
                "Original_Layer",
                "Optimized_X",
                "Optimized_Y",
                "Optimized_Layer",
                "Changed"
        );

        for (RoutingPin pin :
                original.getPins()) {

            RoutingPin other =
                    optimized.getPinIndex()
                            .get(pin.getKey());

            row(
                    pins,
                    pin.getKey(),
                    pin.getOwnerName(),
                    pin.getBit(),
                    pin.isExternal(),
                    pin.getX(),
                    pin.getY(),
                    pin.getLayer(),
                    other.getX(),
                    other.getY(),
                    other.getLayer(),
                    !pin.getLocation().equals(
                            other.getLocation()
                    )
            );
        }

        files.add(
                write(
                        directory,
                        "alu_placement_routing_pin_comparison.csv",
                        pins.toString()
                )
        );

        // ==============================================
        // FILE 4: NET COMPARISON
        // ==============================================

        StringBuilder nets =
                new StringBuilder();

        row(
                nets,
                "Net",
                "Electrical_Bit",
                "Sinks",
                "Original_HPWL",
                "Optimized_HPWL",
                "Original_Connected",
                "Optimized_Connected",
                "Original_Failed",
                "Optimized_Failed",
                "Original_Fully_Routed",
                "Optimized_Fully_Routed",
                "Original_Wire_Length",
                "Optimized_Wire_Length",
                "Original_Vias",
                "Optimized_Vias"
        );

        Map<BitRef, NetRouteResult> originalRoutes =
                routeIndex(before.routing());

        Map<BitRef, NetRouteResult> optimizedRoutes =
                routeIndex(after.routing());

        for (RoutingNet net :
                original.getNets()) {

            BitRef bit =
                    net.getBit();

            NetRouteResult a =
                    originalRoutes.get(bit);

            NetRouteResult b =
                    optimizedRoutes.get(bit);

            RoutingNet newNet =
                    optimized.getNetIndex().get(bit);

            row(
                    nets,
                    net.getName(),
                    bit,
                    net.getSinkCount(),
                    net.calculateHPWL(),
                    newNet.calculateHPWL(),
                    a.getConnectedSinkCount(),
                    b.getConnectedSinkCount(),
                    a.getFailedSinkCount(),
                    b.getFailedSinkCount(),
                    a.isFullyRouted(),
                    b.isFullyRouted(),
                    a.getWireLength(),
                    b.getWireLength(),
                    a.getViaCount(),
                    b.getViaCount()
            );
        }

        files.add(
                write(
                        directory,
                        "alu_placement_routing_net_comparison.csv",
                        nets.toString()
                )
        );

        // ==============================================
        // FILE 5: INDIVIDUAL SINK COMPARISON
        // ==============================================

        StringBuilder sinks =
                new StringBuilder();

        row(
                sinks,
                "Net",
                "Electrical_Bit",
                "Sink",
                "Pin_Key",
                "Originally_Connected",
                "Optimized_Connected",
                "Change"
        );

        for (RoutingNet net :
                original.getRoutableNets()) {

            for (RoutingPin sink :
                    net.getSinks()) {

                boolean oldConnected =
                        before.connectedPins()
                                .contains(
                                        sink.getKey()
                                );

                boolean newConnected =
                        after.connectedPins()
                                .contains(
                                        sink.getKey()
                                );

                String change;

                if (!oldConnected
                        && newConnected) {

                    change = "GAINED";

                } else if (oldConnected
                        && !newConnected) {

                    change = "LOST";

                } else if (oldConnected) {

                    change = "RETAINED";

                } else {

                    change = "STILL_DISCONNECTED";
                }

                row(
                        sinks,
                        net.getName(),
                        net.getBit(),
                        sink.getDisplayName(),
                        sink.getKey(),
                        oldConnected,
                        newConnected,
                        change
                );
            }
        }

        files.add(
                write(
                        directory,
                        "alu_placement_routing_sink_comparison.csv",
                        sinks.toString()
                )
        );

        // ==============================================
        // FILE 6: ORIGINAL ROUTING PATHS
        // ==============================================

        files.add(
                write(
                        directory,
                        "alu_placement_routing_original_paths.csv",
                        createPathsCsv(before)
                )
        );

        // ==============================================
        // FILE 7: OPTIMIZED ROUTING PATHS
        // ==============================================

        files.add(
                write(
                        directory,
                        "alu_placement_routing_optimized_paths.csv",
                        createPathsCsv(after)
                )
        );

        // ==============================================
        // FILE 8: OBSTACLE COMPARISON
        // ==============================================

        RoutingGrid originalGrid =
                RoutingGrid.fromPhysicalNetlist(
                        original
                );

        RoutingGrid optimizedGrid =
                RoutingGrid.fromPhysicalNetlist(
                        optimized
                );

        Set<GridPoint> originalObstacles =
                originalGrid.getObstacles();

        Set<GridPoint> optimizedObstacles =
                optimizedGrid.getObstacles();

        Set<GridPoint> union =
                new HashSet<>(originalObstacles);

        union.addAll(optimizedObstacles);

        List<GridPoint> ordered =
                new ArrayList<>(union);

        ordered.sort(
                Comparator.comparingInt(
                        GridPoint::layer
                )
                .thenComparingInt(
                        GridPoint::y
                )
                .thenComparingInt(
                        GridPoint::x
                )
        );

        StringBuilder obstacles =
                new StringBuilder();

        row(
                obstacles,
                "X",
                "Y",
                "Layer",
                "Original_Blocked",
                "Optimized_Blocked",
                "Changed"
        );

        for (GridPoint point : ordered) {

            boolean a =
                    originalObstacles.contains(point);

            boolean b =
                    optimizedObstacles.contains(point);

            row(
                    obstacles,
                    point.x(),
                    point.y(),
                    point.layer(),
                    a,
                    b,
                    a != b
            );
        }

        files.add(
                write(
                        directory,
                        "alu_placement_routing_obstacle_comparison.csv",
                        obstacles.toString()
                )
        );

        return List.copyOf(files);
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
                    "TEST FAILED | " + description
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

    private static boolean rejects(
            Runnable operation
    ) {

        try {

            operation.run();

            return false;

        } catch (
                IllegalArgumentException exception
        ) {

            return true;
        }
    }

    private static boolean verifyExports(
            List<Path> files
    ) throws IOException {

        if (files.size() != 8) {

            return false;
        }

        if (new HashSet<>(files).size() != 8) {

            return false;
        }

        for (Path file : files) {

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

        long start = System.nanoTime();

        System.out.println(
                "=========================================="
        );

        System.out.println(
                "SILICONROUTE V15 - PLACEMENT ROUTING BRIDGE"
        );

        System.out.println(
                "DAY 16 - STEP 5"
        );

        System.out.println(
                "=========================================="
        );

        // ==============================================
        // PHASE 1: LOAD ACTUAL ALU
        // ==============================================

        System.out.println(
                "\nPHASE 1: REAL HARDWARE IMPORT"
        );

        Path previousPlacement =
                EDA_DIRECTORY.resolve(
                        "placement_optimization_reports"
                ).resolve(
                        "alu_congestion_aware_placement.csv"
                );

        Path legalizedFile =
                EDA_DIRECTORY.resolve(
                        "placement_legalization_reports"
                ).resolve(
                        "alu_legalized_placement.csv"
                );

        Path negotiatedSummary =
                EDA_DIRECTORY.resolve(
                        "negotiated_reports"
                ).resolve(
                        "alu_negotiated_summary.txt"
                );

        Path negotiatedRoutes =
                EDA_DIRECTORY.resolve(
                        "negotiated_reports"
                ).resolve(
                        "alu_negotiated_final_routes.csv"
                );

        byte[] previousPlacementSnapshot =
                Files.readAllBytes(
                        previousPlacement
                );

        byte[] legalizedSnapshot =
                Files.readAllBytes(
                        legalizedFile
                );

        byte[] historicalSummarySnapshot =
                Files.readAllBytes(
                        negotiatedSummary
                );

        byte[] historicalRoutesSnapshot =
                Files.readAllBytes(
                        negotiatedRoutes
                );

        YosysDesign alu =
                new YosysNetlistImporter()
                        .importNetlist(
                                EDA_DIRECTORY.resolve(
                                        "alu_4bit.json"
                                )
                        );

        PhysicalNetlist automatic =
                PhysicalNetlistBuilder.build(alu);

        RoutingConfig config =
                automatic.getConfig()
                        .withLayerCount(4)
                        .withSearchLimits(
                                250000,
                                4
                        );

        PhysicalNetlist original =
                PhysicalNetlistBuilder.build(
                        alu,
                        config
                );

        PlacementCongestionAnalyzer.Result historical =
                new PlacementCongestionAnalyzer()
                        .analyze(
                                original,
                                EDA_DIRECTORY.resolve(
                                        "negotiated_reports"
                                )
                        );

        List<PlacedGate> originalSnapshot =
                List.copyOf(
                        original.getPlacedGates()
                );

        Map<PinKey, GridPoint> originalPins =
                pinSnapshot(original);

        test(
                historical.connectedSinks() == 113

                && historical.failedSinks() == 132

                && historical.electricalNets() == 130,

                "Actual V14 46.1224% ALU reference"
        );

        test(
                config.getGridWidth() == 64

                && config.getGridHeight() == 45

                && config.getLayerCount() == 4,

                "Original 64x45 four-layer configuration"
        );

        List<PlacedGate> step3 =
                PlacementLegalizer.loadPlacement(
                        previousPlacement,
                        originalSnapshot
                );

        List<PlacedGate> legalized =
                PlacementLegalizer.loadPlacement(
                        legalizedFile,
                        originalSnapshot
                );

        test(
                legalized.size() == 119

                && indexPlacement(step3).equals(
                        indexPlacement(legalized)
                ),

                "Actual optimized and legalized "
                + "placements match"
        );

        test(
                original.isReadyForRouting(),

                "Original physical netlist ready"
        );

        // ==============================================
        // PHASE 2: REBUILD PHYSICAL CONNECTIVITY
        // ==============================================

        System.out.println(
                "\nPHASE 2: CUSTOM PLACEMENT REBUILD"
        );

        PlacementRoutingBridge bridge =
                new PlacementRoutingBridge();

        List<PlacedGate> invalid =
                new ArrayList<>(
                        originalSnapshot
                );

        invalid.remove(0);

        test(
                rejects(() ->
                        bridge.rebuild(
                                alu,
                                original,
                                invalid
                        )
                ),

                "Incomplete custom placement rejected"
        );

        PhysicalNetlist unchanged =
                bridge.rebuild(
                        alu,
                        original,
                        originalSnapshot
                );

        test(
                unchanged.getPlacedGates().equals(
                        originalSnapshot
                )

                && pinSnapshot(unchanged).equals(
                        originalPins
                ),

                "Identity rebuild reproduces original layout"
        );

        PhysicalNetlist optimized =
                bridge.rebuild(
                        alu,
                        original,
                        legalized
                );

        test(
                indexPlacement(
                        optimized.getPlacedGates()
                ).equals(
                        indexPlacement(legalized)
                ),

                "Optimized gate coordinates applied exactly"
        );

        test(
                optimized.isReadyForRouting(),

                "Rebuilt physical netlist is valid"
        );

        test(
                optimized.getGateCount() == 119

                && optimized.getNetCount() == 130

                && optimized.getPinCount() == 375

                && optimized.getGatePinCount() == 357

                && optimized.getExternalPinCount() == 18,

                "ALU hardware statistics preserved"
        );

        test(
                samePinIdentities(
                        original,
                        optimized
                ),

                "All physical pin identities preserved"
        );

        test(
                sameExternalTerminals(
                        original,
                        optimized
                ),

                "All external terminal coordinates preserved"
        );

        test(
                sameGatePinOffsets(
                        original,
                        optimized
                ),

                "Gate-relative pin offsets preserved"
        );

        test(
                sameElectricalNets(
                        original,
                        optimized
                ),

                "Net identities, aliases and endpoints preserved"
        );

        test(
                original.getPinCollisionCount() == 0

                && optimized.getPinCollisionCount() == 0,

                "No physical pin collisions"
        );

        // ==============================================
        // PHASE 3: ROUTING GRID RECONSTRUCTION
        // ==============================================

        System.out.println(
                "\nPHASE 3: ROUTING GRID RECONSTRUCTION"
        );

        RoutingGrid originalGrid =
                RoutingGrid.fromPhysicalNetlist(
                        original
                );

        RoutingGrid optimizedGrid =
                RoutingGrid.fromPhysicalNetlist(
                        optimized
                );

        test(
                originalGrid.isValid()

                && optimizedGrid.isValid()

                && originalGrid.getRoutedBits().isEmpty()

                && optimizedGrid.getRoutedBits().isEmpty(),

                "Both fresh routing grids valid and unrouted"
        );

        test(
                verifyGridPins(
                        original,
                        originalGrid
                )

                && verifyGridPins(
                        optimized,
                        optimizedGrid
                ),

                "All grid pin registrations independently verified"
        );

        test(
                validObstacles(
                        originalGrid,
                        config
                )

                && validObstacles(
                        optimizedGrid,
                        config
                ),

                "Reconstructed obstacle coordinates valid"
        );

        // ==============================================
        // PHASE 4: REAL MULTILAYER ROUTING
        // ==============================================

        System.out.println(
                "\nPHASE 4: CONTROLLED ROUTING BENCHMARK"
        );

        Comparison result =
                bridge.compare(
                        original,
                        optimized,
                        routingOptions()
                );

        RoutingRun baseline =
                result.originalRun();

        RoutingRun improved =
                result.optimizedRun();

        test(
                baseline.metrics().connectedSinks() == 98

                && baseline.metrics().failedSinks() == 147

                && baseline.metrics().fullyRoutedNets() == 36,

                "Original four-layer routing reference reproduced"
        );

        test(
                improved.metrics().getTotalSinks() == 245

                && improved.metrics().totalNets() == 130

                && improved.metrics().routableNets() == 130,

                "Optimized routing sink and net accounting"
        );

        test(
                baseline.isIntegrityValid()

                && improved.isIntegrityValid(),

                "Independent routing integrity validation"
        );

        test(
                baseline.shortCircuits() == 0

                && improved.shortCircuits() == 0,

                "Both physical routes contain zero short circuits"
        );

        test(
                baseline.replayOwnershipMatches()

                && improved.replayOwnershipMatches(),

                "Routing ownership replay matches actual grids"
        );

        test(
                result.gainedSinks().size()

                - result.lostSinks().size()

                == result.netSinkGain()

                && baseline.connectedPins().size()
                == baseline.metrics().connectedSinks()

                && improved.connectedPins().size()
                == improved.metrics().connectedSinks(),

                "Gained and lost sink identities accounted for"
        );

        test(
                originalSnapshot.equals(
                        original.getPlacedGates()
                )

                && originalPins.equals(
                        pinSnapshot(original)
                ),

                "Original physical layout remains unchanged"
        );

        // ==============================================
        // PHASE 5: REPORT EXPORT
        // ==============================================

        System.out.println(
                "\nPHASE 5: REPORT EXPORT"
        );

        List<Path> exported =
                bridge.export(
                        result,
                        historical,
                        OUTPUT_DIRECTORY
                );

        test(
                verifyExports(exported),

                "Eight routing bridge reports exported"
        );

        test(
                Arrays.equals(
                        previousPlacementSnapshot,
                        Files.readAllBytes(
                                previousPlacement
                        )
                )

                && Arrays.equals(
                        legalizedSnapshot,
                        Files.readAllBytes(
                                legalizedFile
                        )
                )

                && Arrays.equals(
                        historicalSummarySnapshot,
                        Files.readAllBytes(
                                negotiatedSummary
                        )
                )

                && Arrays.equals(
                        historicalRoutesSnapshot,
                        Files.readAllBytes(
                                negotiatedRoutes
                        )
                ),

                "Previous V14 and V15 reports preserved"
        );

        // ==============================================
        // FINAL SUMMARY
        // ==============================================

        System.out.println(
                "\n"
                + bridge.createReport(
                        result,
                        historical
                )
        );

        System.out.println(
                "=========================================="
        );

        System.out.println(
                "ALL " + passedTests
                + " PLACEMENT ROUTING BRIDGE TESTS PASSED!"
        );

        System.out.println(
                "=========================================="
        );

        System.out.println(
                "ALU PHYSICAL GATES: 119"
        );

        System.out.println(
                "ALU ELECTRICAL NETS: 130"
        );

        System.out.println(
                "PHYSICAL PIN ACCESS POINTS: 375"
        );

        System.out.println(
                "METAL LAYERS: 4"
        );

        System.out.printf(
                Locale.US,
                "V14 NEGOTIATED REFERENCE: %.4f%%%n",
                historical.connectivityPercentage()
        );

        System.out.printf(
                Locale.US,
                "ORIGINAL PLACEMENT ROUTING: %.4f%%%n",
                baseline.connectivity()
        );

        System.out.printf(
                Locale.US,
                "OPTIMIZED PLACEMENT ROUTING: %.4f%%%n",
                improved.connectivity()
        );

        System.out.printf(
                Locale.US,
                "CONTROLLED CONNECTIVITY GAIN: %.4f "
                + "percentage points%n",
                result.connectivityGain()
        );

        System.out.println(
                "MOVED PHYSICAL GATES: "
                + result.movedGates()
        );

        System.out.println(
                "MOVED PHYSICAL PINS: "
                + result.movedPins()
        );

        System.out.println(
                "NEWLY CONNECTED SINKS: "
                + result.gainedSinks().size()
        );

        System.out.println(
                "LOST SINK CONNECTIONS: "
                + result.lostSinks().size()
        );

        System.out.println(
                "NET ADDITIONAL CONNECTED SINKS: "
                + result.netSinkGain()
        );

        System.out.println(
                "OPTIMIZED FULLY ROUTED NETS: "
                + improved.metrics().fullyRoutedNets()
        );

        System.out.println(
                "OPTIMIZED OPEN NETS: "
                + improved.metrics().getOpenNetCount()
        );

        System.out.println(
                "SHORT CIRCUITS: "
                + improved.shortCircuits()
        );

        System.out.println(
                "INDEPENDENT INTEGRITY VALIDATION: PASSED"
        );

        System.out.println(
                "ROUTING COMPLETION: "
                + improved.integrity().getStatus()
        );

        System.out.println(
                "PLACEMENT ASSESSMENT: "
                + result.assessment()
        );

        System.out.println(
                "ACTUAL PHYSICAL ROUTING: PERFORMED"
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
                "\nPLACEMENT ROUTING BRIDGE READY!"
        );

        System.out.println(
                "DAY 16 STEP 5 COMPLETE!"
        );

        System.out.println(
                "NEXT: PlacementOptimizationEngine.java"
        );

        System.out.println(
                "=========================================="
        );
    }
}