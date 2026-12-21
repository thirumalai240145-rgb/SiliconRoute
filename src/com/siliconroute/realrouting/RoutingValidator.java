package com.siliconroute.realrouting;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.charset.StandardCharsets;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import com.siliconroute.eda.YosysCell.BitRef;
import com.siliconroute.eda.YosysDesign;
import com.siliconroute.eda.YosysNetlistImporter;

import com.siliconroute.realrouting.RoutingPin.GridPoint;

import com.siliconroute.realrouting.MultiLayerRouter.DesignRoutingResult;
import com.siliconroute.realrouting.MultiLayerRouter.NetRouteResult;
import com.siliconroute.realrouting.MultiLayerRouter.RoutingEdge;
import com.siliconroute.realrouting.MultiLayerRouter.RouteStatus;

public final class RoutingValidator {

    public static final String VERSION = "V13";

    private RoutingValidator() {
    }

    // =========================================
    // VALIDATION STATUS
    // =========================================

    public enum ValidationStatus {

        VALID,

        VALID_WITH_WARNINGS,

        INVALID
    }

    public enum Severity {

        ERROR,

        WARNING
    }

    public enum ViolationType {

        SHORT_CIRCUIT,

        OPEN_NET,

        OUT_OF_BOUNDS,

        ILLEGAL_WIRE,

        ILLEGAL_VIA,

        OBSTACLE_VIOLATION,

        FOREIGN_PIN_ACCESS,

        OWNERSHIP_MISMATCH,

        MISSING_WIRE,

        ORPHAN_WIRE,

        DISCONNECTED_FRAGMENT,

        DUPLICATE_NET,

        MISSING_NET,

        UNKNOWN_NET,

        PIN_MISMATCH,

        CONNECTIVITY_MISMATCH,

        STATUS_MISMATCH,

        WIRE_LENGTH_MISMATCH,

        VIA_COUNT_MISMATCH,

        GRID_INTEGRITY_ERROR,

        INVALID_PHYSICAL_NETLIST,

        UNSUPPORTED_NET
    }

    // =========================================
    // VALIDATION ISSUE
    // =========================================

    public record ValidationIssue(

            Severity severity,

            ViolationType type,

            String netName,

            GridPoint location,

            String message

    ) {

        public ValidationIssue {

            Objects.requireNonNull(severity);

            Objects.requireNonNull(type);

            Objects.requireNonNull(netName);

            Objects.requireNonNull(message);
        }

        public boolean isError() {

            return severity == Severity.ERROR;
        }

        public boolean isWarning() {

            return severity == Severity.WARNING;
        }

        @Override
        public String toString() {

            return severity

                    + " | " + type

                    + " | " + netName

                    + (location == null
                            ? ""
                            : " | " + location)

                    + " | " + message;
        }
    }

    // =========================================
    // INDEPENDENT NET VALIDATION
    // =========================================

    public record NetValidation(

            String netName,

            BitRef bit,

            boolean routable,

            int expectedSinks,

            int connectedSinks,

            int disconnectedSinks,

            int graphNodes,

            long wireLength,

            int viaCount,

            int disconnectedNodes

    ) {

        public boolean isFullyConnected() {

            return routable

                    && disconnectedSinks == 0;
        }

        public double getConnectivityPercentage() {

            return expectedSinks == 0

                    ? 0.0

                    : connectedSinks * 100.0
                            / expectedSinks;
        }
    }

    // =========================================
    // INDEPENDENT ROUTING EDGE
    // =========================================

    private record Edge(

            GridPoint first,

            GridPoint second

    ) {

        private Edge {

            Objects.requireNonNull(first);

            Objects.requireNonNull(second);

            if (comparePoints(first, second) > 0) {

                GridPoint temporary = first;

                first = second;

                second = temporary;
            }
        }

        public boolean isVia() {

            return first.layer() != second.layer();
        }
    }

    private static int comparePoints(

            GridPoint first,

            GridPoint second

    ) {

        int result = Integer.compare(

                first.layer(),

                second.layer()
        );

        if (result != 0) {

            return result;
        }

        result = Integer.compare(

                first.y(),

                second.y()
        );

        if (result != 0) {

            return result;
        }

        return Integer.compare(

                first.x(),

                second.x()
        );
    }

    // =========================================
    // IMMUTABLE VALIDATION REPORT
    // =========================================

    public static final class ValidationReport {

        private final String moduleName;

        private final int physicalPins;

        private final int electricalNets;

        private final List<ValidationIssue> issues;

        private final List<NetValidation> netResults;

        private final double elapsedMilliseconds;

        private ValidationReport(

                String moduleName,

                int physicalPins,

                int electricalNets,

                List<ValidationIssue> issues,

                List<NetValidation> netResults,

                double elapsedMilliseconds

        ) {

            this.moduleName = moduleName;

            this.physicalPins = physicalPins;

            this.electricalNets = electricalNets;

            this.issues = List.copyOf(issues);

            this.netResults = List.copyOf(netResults);

            this.elapsedMilliseconds =
                    elapsedMilliseconds;
        }

        public String getModuleName() {

            return moduleName;
        }

        public int getPhysicalPinCount() {

            return physicalPins;
        }

        public int getElectricalNetCount() {

            return electricalNets;
        }

        public List<ValidationIssue> getIssues() {

            return issues;
        }

        public List<NetValidation> getNetResults() {

            return netResults;
        }

        public List<ValidationIssue> getErrors() {

            return issues.stream()

                    .filter(ValidationIssue::isError)

                    .toList();
        }

        public List<ValidationIssue> getWarnings() {

            return issues.stream()

                    .filter(ValidationIssue::isWarning)

                    .toList();
        }

        public int getErrorCount() {

            return getErrors().size();
        }

        public int getWarningCount() {

            return getWarnings().size();
        }

        public int getViolationCount(

                ViolationType type

        ) {

            return (int) issues.stream()

                    .filter(issue -> issue.type() == type)

                    .count();
        }

        public Map<ViolationType, Integer>
                getViolationDistribution() {

            Map<ViolationType, Integer> result =
                    new EnumMap<>(ViolationType.class);

            for (ViolationType type
                    : ViolationType.values()) {

                result.put(type, 0);
            }

            for (ValidationIssue issue : issues) {

                result.merge(

                        issue.type(),

                        1,

                        Integer::sum
                );
            }

            return Collections.unmodifiableMap(result);
        }

        public int getShortCircuitCount() {

            return getViolationCount(

                    ViolationType.SHORT_CIRCUIT
            );
        }

        public int getOpenNetCount() {

            return (int) netResults.stream()

                    .filter(NetValidation::routable)

                    .filter(net ->
                            net.disconnectedSinks() > 0)

                    .count();
        }

        public int getIllegalWireCount() {

            return getViolationCount(

                    ViolationType.ILLEGAL_WIRE
            );
        }

        public int getIllegalViaCount() {

            return getViolationCount(

                    ViolationType.ILLEGAL_VIA
            );
        }

        public int getObstacleViolationCount() {

            return getViolationCount(

                    ViolationType.OBSTACLE_VIOLATION
            );
        }

        public int getRoutableNetCount() {

            return (int) netResults.stream()

                    .filter(NetValidation::routable)

                    .count();
        }

        public int getFullyConnectedNetCount() {

            return (int) netResults.stream()

                    .filter(NetValidation::isFullyConnected)

                    .count();
        }

        public int getExpectedSinkCount() {

            return netResults.stream()

                    .mapToInt(NetValidation::expectedSinks)

                    .sum();
        }

        public int getConnectedSinkCount() {

            return netResults.stream()

                    .mapToInt(NetValidation::connectedSinks)

                    .sum();
        }

        public int getDisconnectedSinkCount() {

            return netResults.stream()

                    .mapToInt(
                            NetValidation::disconnectedSinks
                    )

                    .sum();
        }

        public long getVerifiedWireLength() {

            return netResults.stream()

                    .mapToLong(NetValidation::wireLength)

                    .sum();
        }

        public long getVerifiedViaCount() {

            return netResults.stream()

                    .mapToLong(NetValidation::viaCount)

                    .sum();
        }

        public double getConnectivityPercentage() {

            return getExpectedSinkCount() == 0

                    ? 0.0

                    : getConnectedSinkCount() * 100.0
                            / getExpectedSinkCount();
        }

        public double getElapsedMilliseconds() {

            return elapsedMilliseconds;
        }

        public boolean isValid() {

            return getErrorCount() == 0;
        }

        public boolean isFullyConnected() {

            return isValid()

                    && getRoutableNetCount() > 0

                    && getOpenNetCount() == 0

                    && getFullyConnectedNetCount()
                            == getRoutableNetCount();
        }

        public ValidationStatus getStatus() {

            if (!isValid()) {

                return ValidationStatus.INVALID;
            }

            if (getWarningCount() > 0) {

                return ValidationStatus.VALID_WITH_WARNINGS;
            }

            return ValidationStatus.VALID;
        }

        public String createTextReport() {

            StringBuilder output = new StringBuilder();

            output.append(
                    "==========================================\n"
            );

            output.append(
                    "SILICONROUTE V13 - ROUTING VALIDATION\n"
            );

            output.append(
                    "==========================================\n"
            );

            output.append("Hardware: ")
                    .append(moduleName).append("\n");

            output.append("Validation status: ")
                    .append(getStatus()).append("\n");

            output.append("Physical pins: ")
                    .append(physicalPins).append("\n");

            output.append("Electrical nets: ")
                    .append(electricalNets).append("\n");

            output.append("Routable nets: ")
                    .append(getRoutableNetCount())
                    .append("\n");

            output.append("Fully connected nets: ")
                    .append(getFullyConnectedNetCount())
                    .append("\n");

            output.append("Expected sinks: ")
                    .append(getExpectedSinkCount())
                    .append("\n");

            output.append("Connected sinks: ")
                    .append(getConnectedSinkCount())
                    .append("\n");

            output.append("Disconnected sinks: ")
                    .append(getDisconnectedSinkCount())
                    .append("\n");

            output.append("Connectivity: ")
                    .append(String.format(

                            Locale.US,

                            "%.2f%%",

                            getConnectivityPercentage()
                    ))

                    .append("\n\n");

            output.append("GEOMETRY AND ELECTRICAL CHECKS\n");

            output.append(
                    "------------------------------------------\n"
            );

            output.append("Short circuits: ")
                    .append(getShortCircuitCount())
                    .append("\n");

            output.append("Open nets: ")
                    .append(getOpenNetCount())
                    .append("\n");

            output.append("Illegal wires: ")
                    .append(getIllegalWireCount())
                    .append("\n");

            output.append("Illegal vias: ")
                    .append(getIllegalViaCount())
                    .append("\n");

            output.append("Obstacle violations: ")
                    .append(getObstacleViolationCount())
                    .append("\n");

            output.append("Verified wire length: ")
                    .append(getVerifiedWireLength())
                    .append("\n");

            output.append("Verified vias: ")
                    .append(getVerifiedViaCount())
                    .append("\n");

            output.append("Errors: ")
                    .append(getErrorCount())
                    .append("\n");

            output.append("Warnings: ")
                    .append(getWarningCount())
                    .append("\n");

            output.append("Validation time: ")
                    .append(String.format(

                            Locale.US,

                            "%.3f ms",

                            elapsedMilliseconds
                    ))

                    .append("\n\n");

            output.append("VIOLATION DISTRIBUTION\n");

            output.append(
                    "------------------------------------------\n"
            );

            for (var entry
                    : getViolationDistribution().entrySet()) {

                output.append(entry.getKey())

                        .append(": ")

                        .append(entry.getValue())

                        .append("\n");
            }

            output.append("\nDETAILED ISSUES\n");

            output.append(
                    "------------------------------------------\n"
            );

            if (issues.isEmpty()) {

                output.append("No violations detected\n");

            } else {

                for (ValidationIssue issue : issues) {

                    output.append(issue).append("\n");
                }
            }

            output.append("\n");

            output.append(
                    "Independent graph validation: PERFORMED\n"
            );

            output.append(
                    "Manufacturing DRC sign-off: NOT PERFORMED\n"
            );

            output.append(
                    "Timing sign-off: NOT PERFORMED\n"
            );

            return output.toString();
        }

        public void displaySummary() {

            System.out.println(createTextReport());
        }

        public Path exportReport(Path path)
                throws IOException {

            Path absolute = path.toAbsolutePath();

            Files.createDirectories(absolute.getParent());

            Files.writeString(

                    absolute,

                    createTextReport(),

                    StandardCharsets.UTF_8
            );

            return absolute;
        }
    }

    // =========================================
    // ISSUE CREATION
    // =========================================

    private static void error(

            List<ValidationIssue> issues,

            ViolationType type,

            String netName,

            GridPoint location,

            String message

    ) {

        issues.add(

                new ValidationIssue(

                        Severity.ERROR,

                        type,

                        netName,

                        location,

                        message
                )
        );
    }

    private static void warning(

            List<ValidationIssue> issues,

            ViolationType type,

            String netName,

            String message

    ) {

        issues.add(

                new ValidationIssue(

                        Severity.WARNING,

                        type,

                        netName,

                        null,

                        message
                )
        );
    }

    // =========================================
    // INDEPENDENT MOVEMENT VALIDATION
    // =========================================

    public static boolean isLegalStep(

            GridPoint first,

            GridPoint second,

            RoutingConfig config

    ) {

        Objects.requireNonNull(first);

        Objects.requireNonNull(second);

        Objects.requireNonNull(config);

        if (!first.isValid(config)

                || !second.isValid(config)) {

            return false;
        }

        long dx = Math.abs(

                (long) first.x() - second.x()
        );

        long dy = Math.abs(

                (long) first.y() - second.y()
        );

        long dl = Math.abs(

                (long) first.layer() - second.layer()
        );

        if (dl > 0) {

            return dx == 0

                    && dy == 0

                    && dl == 1

                    && config.isViaAllowed();
        }

        if (dx + dy != 1) {

            return false;
        }

        if (config.isNonPreferredDirectionAllowed()) {

            return true;
        }

        boolean horizontal = dx == 1;

        return config.getLayer(first.layer())
                .isHorizontalPreferred()

                == horizontal;
    }

    // =========================================
    // INDEPENDENT GRAPH CONSTRUCTION
    // =========================================

    private static Map<GridPoint, Set<GridPoint>>
            createGraph(Set<Edge> edges) {

        Map<GridPoint, Set<GridPoint>> graph =
                new LinkedHashMap<>();

        for (Edge edge : edges) {

            graph.computeIfAbsent(

                    edge.first(),

                    point -> new LinkedHashSet<>()

            ).add(edge.second());

            graph.computeIfAbsent(

                    edge.second(),

                    point -> new LinkedHashSet<>()

            ).add(edge.first());
        }

        return graph;
    }

    // =========================================
    // BREADTH-FIRST SEARCH
    // =========================================

    private static Set<GridPoint> reachablePoints(

            Map<GridPoint, Set<GridPoint>> graph,

            GridPoint start

    ) {

        Set<GridPoint> visited = new HashSet<>();

        ArrayDeque<GridPoint> queue =
                new ArrayDeque<>();

        visited.add(start);

        queue.add(start);

        while (!queue.isEmpty()) {

            GridPoint current = queue.removeFirst();

            for (GridPoint neighbor
                    : graph.getOrDefault(

                            current,

                            Set.of()
                    )) {

                if (visited.add(neighbor)) {

                    queue.addLast(neighbor);
                }
            }
        }

        return visited;
    }

    // =========================================
    // SINGLE NET VALIDATION
    // =========================================

    private static NetValidation validateNet(

            RoutingNet net,

            NetRouteResult result,

            RoutingConfig config,

            RoutingGrid grid,

            Map<GridPoint, RoutingPin> pinIndex,

            Map<GridPoint, BitRef> globalOwners,

            List<ValidationIssue> issues

    ) {

        String name = net.getName();

        BitRef bit = net.getBit();

        Set<Edge> validEdges = new LinkedHashSet<>();

        Set<Edge> allEdges = new LinkedHashSet<>();

        Set<GridPoint> routePoints =
                new LinkedHashSet<>(
                        result.getUniquePoints()
                );

        Map<GridPoint, BitRef> wireOwners =
                grid.getWireOwners();

        // Independently check every routing edge.

        for (RoutingEdge reportedEdge
                : result.getUniqueEdges()) {

            GridPoint first = reportedEdge.first();

            GridPoint second = reportedEdge.second();

            Edge edge = new Edge(first, second);

            allEdges.add(edge);

            routePoints.add(first);

            routePoints.add(second);

            if (!isLegalStep(first, second, config)) {

                error(

                        issues,

                        edge.isVia()
                                ? ViolationType.ILLEGAL_VIA
                                : ViolationType.ILLEGAL_WIRE,

                        name,

                        first,

                        "Illegal movement to " + second
                );

                continue;
            }

            validEdges.add(edge);
        }

        Set<GridPoint> invalidPoints = new HashSet<>();

        // Check bounds, ownership and gate obstacles.

        for (GridPoint point : routePoints) {

            if (!point.isValid(config)) {

                error(

                        issues,

                        ViolationType.OUT_OF_BOUNDS,

                        name,

                        point,

                        "Routing point outside the grid"
                );

                invalidPoints.add(point);

                continue;
            }

            BitRef previous = globalOwners.putIfAbsent(

                    point,

                    bit
            );

            if (previous != null

                    && !previous.equals(bit)) {

                error(

                        issues,

                        ViolationType.SHORT_CIRCUIT,

                        name,

                        point,

                        "Different electrical nets share a node"
                );

                invalidPoints.add(point);
            }

            RoutingPin fixedPin = pinIndex.get(point);

            boolean ownPin = fixedPin != null

                    && fixedPin.getBit().equals(bit);

            if (fixedPin != null && !ownPin) {

                error(

                        issues,

                        ViolationType.FOREIGN_PIN_ACCESS,

                        name,

                        point,

                        "Route touches another net's pin"
                );

                invalidPoints.add(point);
            }

            if (grid.isBlocked(point) && !ownPin) {

                error(

                        issues,

                        ViolationType.OBSTACLE_VIOLATION,

                        name,

                        point,

                        "Route enters a blocked grid node"
                );

                invalidPoints.add(point);
            }

            BitRef owner = wireOwners.get(point);

            if (owner == null) {

                error(

                        issues,

                        ViolationType.MISSING_WIRE,

                        name,

                        point,

                        "Reported route is absent from grid"
                );

                invalidPoints.add(point);

            } else if (!owner.equals(bit)) {

                error(

                        issues,

                        ViolationType.OWNERSHIP_MISMATCH,

                        name,

                        point,

                        "Grid owner differs from route owner"
                );

                invalidPoints.add(point);
            }
        }

        // Remove illegal nodes from the electrical graph.

        validEdges.removeIf(edge ->

                invalidPoints.contains(edge.first())

                || invalidPoints.contains(edge.second())
        );

        Map<GridPoint, Set<GridPoint>> graph =
                createGraph(validEdges);

        long wireLength = allEdges.stream()

                .filter(edge -> !edge.isVia())

                .count();

        int viaCount = (int) allEdges.stream()

                .filter(Edge::isVia)

                .count();

        if (wireLength != result.getWireLength()) {

            error(

                    issues,

                    ViolationType.WIRE_LENGTH_MISMATCH,

                    name,

                    null,

                    "Reported wire length differs from edge count"
            );
        }

        if (viaCount != result.getViaCount()) {

            error(

                    issues,

                    ViolationType.VIA_COUNT_MISMATCH,

                    name,

                    null,

                    "Reported via count differs from edge count"
            );
        }

        if (!net.isRoutable()) {

            warning(

                    issues,

                    ViolationType.UNSUPPORTED_NET,

                    name,

                    "Net excluded from supported routing"
            );

            if (!routePoints.isEmpty()

                    || result.status() != RouteStatus.SKIPPED) {

                error(

                        issues,

                        ViolationType.STATUS_MISMATCH,

                        name,

                        null,

                        "Unsupported net was not correctly skipped"
                );
            }

            return new NetValidation(

                    name, bit, false,

                    0, 0, 0,

                    graph.size(),

                    wireLength,

                    viaCount,

                    routePoints.size()
            );
        }

        // Find the real driver from the physical netlist.

        RoutingPin driver = net.getPrimaryDriver()
                .orElseThrow();

        Set<GridPoint> reachable = reachablePoints(

                graph,

                driver.getLocation()
        );

        int connected = 0;

        int disconnected = 0;

        // Independently verify every sink.

        for (RoutingPin sink : net.getSinks()) {

            if (reachable.contains(sink.getLocation())

                    && !invalidPoints.contains(
                            sink.getLocation()
                    )) {

                connected++;

            } else {

                disconnected++;

                error(

                        issues,

                        ViolationType.OPEN_NET,

                        name,

                        sink.getLocation(),

                        "No legal electrical path from driver to "

                                + sink.getDisplayName()
                );
            }
        }

        int disconnectedNodes = 0;

        for (GridPoint point : routePoints) {

            if (!reachable.contains(point)) {

                disconnectedNodes++;

                error(

                        issues,

                        ViolationType.DISCONNECTED_FRAGMENT,

                        name,

                        point,

                        "Routing node disconnected from driver"
                );
            }
        }

        if (connected != result.getConnectedSinkCount()

                || disconnected
                        != result.getFailedSinkCount()) {

            error(

                    issues,

                    ViolationType.CONNECTIVITY_MISMATCH,

                    name,

                    null,

                    "Independent BFS differs from router report"
            );
        }

        boolean reportedComplete =

                result.status() == RouteStatus.ROUTED;

        if (reportedComplete != (disconnected == 0)) {

            error(

                    issues,

                    ViolationType.STATUS_MISMATCH,

                    name,

                    null,

                    "Routing completion status is inconsistent"
            );
        }

        return new NetValidation(

                name,

                bit,

                true,

                net.getSinkCount(),

                connected,

                disconnected,

                graph.size(),

                wireLength,

                viaCount,

                disconnectedNodes
        );
    }

    // =========================================
    // COMPLETE DESIGN VALIDATION
    // =========================================

    public static ValidationReport validate(

            DesignRoutingResult source

    ) {

        Objects.requireNonNull(source);

        long start = System.nanoTime();

        var netlist = source.getNetlist();

        RoutingConfig config = netlist.getConfig();

        RoutingGrid grid = source.getGrid();

        List<ValidationIssue> issues =
                new ArrayList<>();

        List<NetValidation> results =
                new ArrayList<>();

        Map<GridPoint, RoutingPin> pinIndex =
                new HashMap<>();

        Map<GridPoint, BitRef> globalOwners =
                new LinkedHashMap<>();

        Map<BitRef, RoutingNet> expectedNets =
                new LinkedHashMap<>();

        Set<BitRef> processedNets =
                new HashSet<>();

        if (!netlist.isValid()) {

            error(

                    issues,

                    ViolationType.INVALID_PHYSICAL_NETLIST,

                    source.getModuleName(),

                    null,

                    "Physical netlist failed validation"
            );
        }

        // Rebuild pin ownership independently.

        for (RoutingPin pin : netlist.getPins()) {

            RoutingPin previous = pinIndex.putIfAbsent(

                    pin.getLocation(),

                    pin
            );

            if (previous != null) {

                error(

                        issues,

                        ViolationType.PIN_MISMATCH,

                        pin.getElectricalName(),

                        pin.getLocation(),

                        "Duplicate physical pin location"
                );
            }

            if (!pin.isValidPhysicalLocation(config)) {

                error(

                        issues,

                        ViolationType.PIN_MISMATCH,

                        pin.getElectricalName(),

                        pin.getLocation(),

                        "Invalid physical pin location"
                );
            }

            if (!grid.isPin(pin.getLocation())) {

                error(

                        issues,

                        ViolationType.PIN_MISMATCH,

                        pin.getElectricalName(),

                        pin.getLocation(),

                        "Physical pin missing from routing grid"
                );
            }
        }

        for (RoutingNet net : netlist.getNets()) {

            expectedNets.put(net.getBit(), net);
        }

        // Validate every reported net.

        for (NetRouteResult result : source.getResults()) {

            BitRef bit = result.net().getBit();

            RoutingNet expected = expectedNets.get(bit);

            if (expected == null) {

                error(

                        issues,

                        ViolationType.UNKNOWN_NET,

                        result.net().getName(),

                        null,

                        "Routing result has no physical net"
                );

                continue;
            }

            if (!processedNets.add(bit)) {

                error(

                        issues,

                        ViolationType.DUPLICATE_NET,

                        expected.getName(),

                        null,

                        "Multiple results for one electrical net"
                );

                continue;
            }

            if (!new HashSet<>(expected.getPins()).equals(

                    new HashSet<>(result.net().getPins())
            )) {

                error(

                        issues,

                        ViolationType.PIN_MISMATCH,

                        expected.getName(),

                        null,

                        "Router changed physical pin assignments"
                );
            }

            results.add(

                    validateNet(

                            expected,

                            result,

                            config,

                            grid,

                            pinIndex,

                            globalOwners,

                            issues
                    )
            );
        }

        // Detect missing net results.

        for (RoutingNet net : expectedNets.values()) {

            if (!processedNets.contains(net.getBit())) {

                error(

                        issues,

                        ViolationType.MISSING_NET,

                        net.getName(),

                        null,

                        "No routing result for physical net"
                );

                int sinks = net.isRoutable()

                        ? net.getSinkCount()

                        : 0;

                results.add(

                        new NetValidation(

                                net.getName(),

                                net.getBit(),

                                net.isRoutable(),

                                sinks,

                                0,

                                sinks,

                                0, 0, 0, 0
                        )
                );
            }
        }

        // Detect orphan wires and ownership mismatches.

        for (var entry : grid.getWireOwners().entrySet()) {

            GridPoint point = entry.getKey();

            BitRef owner = entry.getValue();

            BitRef expectedOwner = globalOwners.get(point);

            if (expectedOwner == null) {

                error(

                        issues,

                        ViolationType.ORPHAN_WIRE,

                        owner.toString(),

                        point,

                        "Grid wire has no reported routing path"
                );

            } else if (!expectedOwner.equals(owner)) {

                error(

                        issues,

                        ViolationType.OWNERSHIP_MISMATCH,

                        owner.toString(),

                        point,

                        "Independent ownership map disagrees"
                );
            }
        }

        // Supplement independent checks with grid checks.

        for (String message : grid.validateGrid()) {

            error(

                    issues,

                    ViolationType.GRID_INTEGRITY_ERROR,

                    source.getModuleName(),

                    null,

                    message
            );
        }

        long totalWire = results.stream()

                .mapToLong(NetValidation::wireLength)

                .sum();

        long totalVias = results.stream()

                .mapToLong(NetValidation::viaCount)

                .sum();

        if (totalWire != source.getTotalWireLength()) {

            error(

                    issues,

                    ViolationType.WIRE_LENGTH_MISMATCH,

                    source.getModuleName(),

                    null,

                    "Design wire length mismatch"
            );
        }

        if (totalVias != grid.getViaCount()) {

            error(

                    issues,

                    ViolationType.VIA_COUNT_MISMATCH,

                    source.getModuleName(),

                    null,

                    "Design via count mismatch"
            );
        }

        double elapsed =

                (System.nanoTime() - start) / 1_000_000.0;

        return new ValidationReport(

                source.getModuleName(),

                netlist.getPinCount(),

                netlist.getNetCount(),

                issues,

                results,

                elapsed
        );
    }

    // =========================================
    // ROUTE AND VALIDATE
    // =========================================

    public static ValidationReport routeAndValidate(

            YosysDesign design

    ) {

        MultiLayerRouter router =
                new MultiLayerRouter();

        return validate(router.route(design));
    }

    // =========================================
    // COMBINED VALIDATION REPORT
    // =========================================

    public static void displayCombinedSummary(

            List<ValidationReport> reports

    ) {

        System.out.println();

        System.out.println(
                "=============================================================="
        );

        System.out.println(
                "COMBINED HARDWARE ROUTING VALIDATION"
        );

        System.out.println(
                "=============================================================="
        );

        System.out.printf(

                "%-22s %6s %6s %6s %6s%n",

                "Hardware",

                "Nets",

                "Open",

                "Short",

                "Errors"
        );

        for (ValidationReport report : reports) {

            System.out.printf(

                    "%-22s %6d %6d %6d %6d%n",

                    report.getModuleName(),

                    report.getElectricalNetCount(),

                    report.getOpenNetCount(),

                    report.getShortCircuitCount(),

                    report.getErrorCount()
            );
        }

        System.out.println();

        System.out.println(

                "Hardware designs: " + reports.size()
        );

        System.out.println(

                "Physical pins: "

                        + reports.stream()

                        .mapToInt(
                                ValidationReport::getPhysicalPinCount
                        )

                        .sum()
        );

        System.out.println(

                "Electrical nets: "

                        + reports.stream()

                        .mapToInt(
                                ValidationReport::getElectricalNetCount
                        )

                        .sum()
        );

        System.out.println(

                "Total short circuits: "

                        + reports.stream()

                        .mapToInt(
                                ValidationReport::getShortCircuitCount
                        )

                        .sum()
        );

        System.out.println(

                "Total open nets: "

                        + reports.stream()

                        .mapToInt(
                                ValidationReport::getOpenNetCount
                        )

                        .sum()
        );

        System.out.println(

                "Total validation errors: "

                        + reports.stream()

                        .mapToInt(
                                ValidationReport::getErrorCount
                        )

                        .sum()
        );

        System.out.println(

                "Total validation warnings: "

                        + reports.stream()

                        .mapToInt(
                                ValidationReport::getWarningCount
                        )

                        .sum()
        );
    }

    // =========================================
    // CSV EXPORT
    // =========================================

    public static Path exportCombinedCSV(

            List<ValidationReport> reports,

            Path path

    ) throws IOException {

        StringBuilder output = new StringBuilder();

        output.append(

                "Module,Status,Pins,Nets,Routable,"

                + "Fully_Connected,Expected_Sinks,"

                + "Connected_Sinks,Disconnected_Sinks,"

                + "Short_Circuits,Open_Nets,Illegal_Wires,"

                + "Illegal_Vias,Obstacle_Violations,"

                + "Wire_Length,Vias,Errors,Warnings,"

                + "Validation_ms\n"
        );

        for (ValidationReport report : reports) {

            output.append("\"")

                    .append(report.getModuleName()
                            .replace("\"", "\"\""))

                    .append("\",")

                    .append(report.getStatus()).append(",")

                    .append(report.getPhysicalPinCount())
                    .append(",")

                    .append(report.getElectricalNetCount())
                    .append(",")

                    .append(report.getRoutableNetCount())
                    .append(",")

                    .append(report.getFullyConnectedNetCount())
                    .append(",")

                    .append(report.getExpectedSinkCount())
                    .append(",")

                    .append(report.getConnectedSinkCount())
                    .append(",")

                    .append(report.getDisconnectedSinkCount())
                    .append(",")

                    .append(report.getShortCircuitCount())
                    .append(",")

                    .append(report.getOpenNetCount())
                    .append(",")

                    .append(report.getIllegalWireCount())
                    .append(",")

                    .append(report.getIllegalViaCount())
                    .append(",")

                    .append(report.getObstacleViolationCount())
                    .append(",")

                    .append(report.getVerifiedWireLength())
                    .append(",")

                    .append(report.getVerifiedViaCount())
                    .append(",")

                    .append(report.getErrorCount())
                    .append(",")

                    .append(report.getWarningCount())
                    .append(",")

                    .append(String.format(

                            Locale.US,

                            "%.3f",

                            report.getElapsedMilliseconds()
                    ))

                    .append("\n");
        }

        Path absolute = path.toAbsolutePath();

        Files.createDirectories(absolute.getParent());

        Files.writeString(

                absolute,

                output.toString(),

                StandardCharsets.UTF_8
        );

        return absolute;
    }

    // =========================================
    // TEST UTILITIES
    // =========================================

    private static int passedTests;

    private static int failedTests;

    private static void require(

            boolean condition,

            String message

    ) {

        if (!condition) {

            throw new AssertionError(message);
        }
    }

    private static void runTest(

            String name,

            Runnable action

    ) {

        int number = passedTests + failedTests + 1;

        try {

            action.run();

            passedTests++;

            System.out.printf(

                    "TEST %02d PASSED | %s%n",

                    number,

                    name
            );

        } catch (Exception | AssertionError exception) {

            failedTests++;

            System.out.printf(

                    "TEST %02d FAILED | %s%n",

                    number,

                    name
            );

            System.out.println(

                    "Reason: " + exception.getMessage()
            );
        }
    }

    private static void expectImmutable(

            Runnable action

    ) {

        boolean rejected = false;

        try {

            action.run();

        } catch (UnsupportedOperationException exception) {

            rejected = true;
        }

        require(rejected, "Mutable validation report");
    }

    private static YosysDesign loadDesign(

            String module

    ) throws IOException {

        Path path = Path.of(

                System.getProperty("user.home"),

                "Documents",

                "SiliconRoute_EDA",

                module + ".json"
        );

        return new YosysNetlistImporter()

                .importNetlist(path);
    }

    // =========================================
    // MAIN TEST PROGRAM
    // =========================================

    public static void main(String[] args)
            throws IOException {

        passedTests = 0;

        failedTests = 0;

        System.out.println(
                "=========================================="
        );

        System.out.println(
                "SILICONROUTE V13 - ROUTING VALIDATOR"
        );

        System.out.println(
                "Development: Day 14 - Step 8"
        );

        System.out.println(
                "=========================================="
        );

        String[] modules = {

                "simple_and",

                "half_adder",

                "full_adder",

                "ripple_carry_adder",

                "alu_4bit"
        };

        int[] expectedPins = {

                6, 10, 20, 74, 375
        };

        int[] expectedNets = {

                3, 4, 8, 29, 130
        };

        Map<String, DesignRoutingResult> rawResults =
                new LinkedHashMap<>();

        Map<String, ValidationReport> reports =
                new LinkedHashMap<>();

        MultiLayerRouter router =
                new MultiLayerRouter();

        for (String module : modules) {

            System.out.println();

            System.out.println(

                    "Routing and validating: " + module
            );

            DesignRoutingResult raw =

                    router.route(loadDesign(module));

            ValidationReport report = validate(raw);

            rawResults.put(module, raw);

            reports.put(module, report);

            report.displaySummary();
        }

        List<ValidationReport> allReports =

                List.copyOf(reports.values());

        ValidationReport and = reports.get("simple_and");

        ValidationReport alu = reports.get("alu_4bit");

        RoutingConfig config =

                rawResults.get("alu_4bit")

                .getNetlist()

                .getConfig();

        GridPoint a = new GridPoint(1, 1, 0);

        GridPoint b = new GridPoint(2, 1, 0);

        GridPoint c = new GridPoint(1, 2, 0);

        GridPoint via = new GridPoint(1, 1, 1);

        // =====================================
        // TESTS 1-5
        // =====================================

        for (int i = 0; i < modules.length; i++) {

            final int index = i;

            runTest(

                    modules[index]
                            + " validation integration",

                    () -> {

                ValidationReport report =

                        reports.get(modules[index]);

                require(

                        report.getPhysicalPinCount()
                                == expectedPins[index],

                        "Physical pin count mismatch"
                );

                require(

                        report.getElectricalNetCount()
                                == expectedNets[index],

                        "Electrical net count mismatch"
                );

                require(

                        report.getNetResults().size()
                                == expectedNets[index],

                        "Net validation count mismatch"
                );
            });
        }

        // =====================================
        // TEST 6
        // =====================================

        runTest("Legal horizontal wire", () -> {

            require(

                    isLegalStep(a, b, config),

                    "Horizontal wire rejected"
            );
        });

        // =====================================
        // TEST 7
        // =====================================

        runTest("Legal vertical wire", () -> {

            require(

                    isLegalStep(a, c, config),

                    "Vertical wire rejected"
            );
        });

        // =====================================
        // TEST 8
        // =====================================

        runTest("Diagonal wire rejection", () -> {

            require(

                    !isLegalStep(

                            a,

                            new GridPoint(2, 2, 0),

                            config
                    ),

                    "Diagonal wire accepted"
            );
        });

        // =====================================
        // TEST 9
        // =====================================

        runTest("Non-adjacent wire rejection", () -> {

            require(

                    !isLegalStep(

                            a,

                            new GridPoint(4, 1, 0),

                            config
                    ),

                    "Non-adjacent wire accepted"
            );
        });

        // =====================================
        // TEST 10
        // =====================================

        runTest("Zero-length movement rejection", () -> {

            require(

                    !isLegalStep(a, a, config),

                    "Zero-length movement accepted"
            );
        });

        // =====================================
        // TEST 11
        // =====================================

        runTest("Legal adjacent-layer via", () -> {

            require(

                    isLegalStep(a, via, config),

                    "Legal via rejected"
            );
        });

        // =====================================
        // TEST 12
        // =====================================

        runTest("Via coordinate mismatch rejection", () -> {

            require(

                    !isLegalStep(

                            a,

                            new GridPoint(2, 1, 1),

                            config
                    ),

                    "Misaligned via accepted"
            );
        });

        // =====================================
        // TEST 13
        // =====================================

        runTest("Disabled via rejection", () -> {

            require(

                    !isLegalStep(

                            a,

                            via,

                            config.withViaAllowed(false)
                    ),

                    "Disabled via accepted"
            );
        });

        // =====================================
        // TEST 14
        // =====================================

        runTest("Out-of-bounds rejection", () -> {

            require(

                    !isLegalStep(

                            a,

                            new GridPoint(

                                    config.getGridWidth(),

                                    1,

                                    0
                            ),

                            config
                    ),

                    "Out-of-bounds point accepted"
            );
        });

        // =====================================
        // TEST 15
        // =====================================

        runTest("Invalid layer rejection", () -> {

            require(

                    !isLegalStep(

                            a,

                            new GridPoint(

                                    1,

                                    1,

                                    config.getLayerCount()
                            ),

                            config
                    ),

                    "Invalid layer accepted"
            );
        });

        // =====================================
        // TEST 16
        // =====================================

        runTest("Preferred-direction enforcement", () -> {

            RoutingConfig strict =

                    config.withNonPreferredDirectionAllowed(
                            false
                    );

            require(

                    isLegalStep(a, b, strict),

                    "Preferred wire rejected"
            );

            require(

                    !isLegalStep(a, c, strict),

                    "Non-preferred wire accepted"
            );
        });

        // =====================================
        // TEST 17
        // =====================================

        runTest("Independent graph connectivity", () -> {

            Set<Edge> edges = Set.of(

                    new Edge(a, b),

                    new Edge(a, c),

                    new Edge(a, via)
            );

            Set<GridPoint> reached = reachablePoints(

                    createGraph(edges),

                    a
            );

            require(

                    reached.size() == 4,

                    "Graph connectivity mismatch"
            );
        });

        // =====================================
        // TEST 18
        // =====================================

        runTest("Disconnected graph detection", () -> {

            GridPoint d = new GridPoint(5, 5, 0);

            GridPoint e = new GridPoint(6, 5, 0);

            Set<Edge> edges = Set.of(

                    new Edge(a, b),

                    new Edge(d, e)
            );

            Set<GridPoint> reached = reachablePoints(

                    createGraph(edges),

                    a
            );

            require(

                    !reached.contains(d)

                            && !reached.contains(e),

                    "Disconnected fragment not detected"
            );
        });

        // =====================================
        // TEST 19
        // =====================================

        runTest("Undirected edge deduplication", () -> {

            Set<Edge> edges = new HashSet<>();

            edges.add(new Edge(a, b));

            edges.add(new Edge(b, a));

            require(

                    edges.size() == 1,

                    "Duplicate wire counted twice"
            );
        });

        // =====================================
        // TEST 20
        // =====================================

        runTest("Different-layer crossing isolation", () -> {

            GridPoint upperA =

                    new GridPoint(a.x(), a.y(), 1);

            require(

                    !a.equals(upperA),

                    "Different layers incorrectly merged"
            );

            Map<GridPoint, BitRef> owners =
                    new HashMap<>();

            owners.put(a, BitRef.signal(100));

            owners.put(upperA, BitRef.signal(200));

            require(

                    owners.size() == 2,

                    "Different-layer ownership collision"
            );
        });

        // =====================================
        // TEST 21
        // =====================================

        runTest("Same-layer ownership collision", () -> {

            Map<GridPoint, BitRef> owners =
                    new HashMap<>();

            owners.put(a, BitRef.signal(100));

            BitRef previous = owners.putIfAbsent(

                    a,

                    BitRef.signal(200)
            );

            require(

                    previous != null

                            && !previous.equals(
                                    BitRef.signal(200)
                            ),

                    "Cross-net ownership conflict missed"
            );
        });

        // =====================================
        // TEST 22
        // =====================================

        runTest("Simple AND complete validation", () -> {

            require(

                    and.isFullyConnected(),

                    "Simple AND validation failed: "

                            + and.getErrors()
            );

            require(

                    and.getShortCircuitCount() == 0,

                    "Simple AND short circuit detected"
            );
        });

        // =====================================
        // TEST 23
        // =====================================

        runTest("Sink accounting consistency", () -> {

            for (ValidationReport report : allReports) {

                require(

                        report.getExpectedSinkCount()

                                == report.getConnectedSinkCount()

                                + report.getDisconnectedSinkCount(),

                        "Sink accounting mismatch"
                );
            }
        });

        // =====================================
        // TEST 24
        // =====================================

        runTest("Independent wire length accounting", () -> {

            for (ValidationReport report : allReports) {

                require(

                        report.getVerifiedWireLength()

                                == rawResults.get(

                                        report.getModuleName()

                                ).getTotalWireLength(),

                        "Wire length mismatch"
                );
            }
        });

        // =====================================
        // TEST 25
        // =====================================

        runTest("Independent via accounting", () -> {

            for (ValidationReport report : allReports) {

                require(

                        report.getVerifiedViaCount()

                                == rawResults.get(

                                        report.getModuleName()

                                ).getGrid().getViaCount(),

                        "Via count mismatch"
                );
            }
        });

        // =====================================
        // TEST 26
        // =====================================

        runTest("Short-circuit-free routing", () -> {

            for (ValidationReport report : allReports) {

                require(

                        report.getShortCircuitCount() == 0,

                        "Short circuit detected"
                );
            }
        });

        // =====================================
        // TEST 27
        // =====================================

        runTest("Legal routing geometry", () -> {

            for (ValidationReport report : allReports) {

                require(

                        report.getIllegalWireCount() == 0,

                        "Illegal wire detected"
                );

                require(

                        report.getIllegalViaCount() == 0,

                        "Illegal via detected"
                );

                require(

                        report.getObstacleViolationCount() == 0,

                        "Obstacle violation detected"
                );
            }
        });

        // =====================================
        // TEST 28
        // =====================================

        runTest("Foreign pin access prevention", () -> {

            for (ValidationReport report : allReports) {

                require(

                        report.getViolationCount(

                                ViolationType.FOREIGN_PIN_ACCESS

                        ) == 0,

                        "Foreign pin access detected"
                );
            }
        });

        // =====================================
        // TEST 29
        // =====================================

        runTest("Open-net reporting consistency", () -> {

            for (ValidationReport report : allReports) {

                int expected = (int) report.getNetResults()

                        .stream()

                        .filter(NetValidation::routable)

                        .filter(net ->
                                net.disconnectedSinks() > 0)

                        .count();

                require(

                        expected == report.getOpenNetCount(),

                        "Open-net accounting mismatch"
                );

                if (expected > 0) {

                    require(

                            !report.isFullyConnected(),

                            "Incomplete routing marked complete"
                    );
                }
            }
        });

        // =====================================
        // TEST 30
        // =====================================

        runTest("Immutable validation reports", () -> {

            expectImmutable(() -> alu.getIssues().clear());

            expectImmutable(() -> alu.getErrors().clear());

            expectImmutable(() -> alu.getWarnings().clear());

            expectImmutable(() -> alu.getNetResults().clear());

            expectImmutable(() ->

                    alu.getViolationDistribution().clear()
            );
        });

        // =====================================
        // TEST 31
        // =====================================

        runTest("Combined physical design preservation", () -> {

            int pins = allReports.stream()

                    .mapToInt(
                            ValidationReport::getPhysicalPinCount
                    )

                    .sum();

            int nets = allReports.stream()

                    .mapToInt(
                            ValidationReport::getElectricalNetCount
                    )

                    .sum();

            require(pins == 485, "Physical pins changed");

            require(nets == 174, "Electrical nets changed");
        });

        // =====================================
        // FAULT INJECTION TESTS
        // =====================================

        DesignRoutingResult damaged =

                router.route(loadDesign("simple_and"));

        ValidationReport original = validate(damaged);

        // Remove routing from this temporary design only.

        damaged.getGrid().clearRouting();

        ValidationReport damagedReport = validate(damaged);

        // =====================================
        // TEST 32
        // =====================================

        runTest("Missing wire fault detection", () -> {

            require(

                    damagedReport.getViolationCount(

                            ViolationType.MISSING_WIRE

                    ) > 0,

                    "Deleted routing was not detected"
            );

            require(

                    !damagedReport.isValid(),

                    "Damaged design incorrectly marked valid"
            );
        });

        // =====================================
        // TEST 33
        // =====================================

        runTest("Injected open-net detection", () -> {

            require(

                    damagedReport.getOpenNetCount() > 0,

                    "Deleted routes did not produce open nets"
            );

            require(

                    damagedReport.getDisconnectedSinkCount() > 0,

                    "Disconnected sinks not detected"
            );
        });

        // =====================================
        // TEST 34
        // =====================================

        runTest("False completion status detection", () -> {

            require(

                    damagedReport.getViolationCount(

                            ViolationType.CONNECTIVITY_MISMATCH

                    ) > 0,

                    "False connectivity report not detected"
            );

            require(

                    damagedReport.getViolationCount(

                            ViolationType.STATUS_MISMATCH

                    ) > 0,

                    "False completion status not detected"
            );
        });

        // =====================================
        // TEST 35
        // =====================================

        runTest("Original snapshot preservation", () -> {

            require(

                    original.isFullyConnected(),

                    "Original validation snapshot changed"
            );

            require(

                    original.getOpenNetCount() == 0,

                    "Original snapshot was modified"
            );
        });

        // =====================================
        // EXPORT VALIDATION REPORTS
        // =====================================

        Path directory = Path.of(

                System.getProperty("user.home"),

                "Documents",

                "SiliconRoute_EDA",

                "validation_reports"
        );

        List<Path> exported = new ArrayList<>();

        for (ValidationReport report : allReports) {

            exported.add(

                    report.exportReport(

                            directory.resolve(

                                    report.getModuleName()

                                    + "_validation_report.txt"
                            )
                    )
            );
        }

        exported.add(

                exportCombinedCSV(

                        allReports,

                        directory.resolve(

                                "combined_validation_summary.csv"
                        )
                )
        );

        exported.add(

                damagedReport.exportReport(

                        directory.resolve(

                                "fault_injection_report.txt"
                        )
                )
        );

        // =====================================
        // TEST 36
        // =====================================

        runTest("Validation report export", () -> {

            require(

                    exported.size() == 7,

                    "Export count mismatch"
            );

            for (Path path : exported) {

                require(

                        Files.isRegularFile(path),

                        "Missing file: " + path
                );

                try {

                    require(

                            Files.size(path) > 0,

                            "Empty report"
                    );

                } catch (IOException exception) {

                    throw new AssertionError(exception);
                }
            }
        });

        // =====================================
        // TEST 37
        // =====================================

        runTest("Previous routing analysis preserved", () -> {

            for (DesignRoutingResult raw
                    : rawResults.values()) {

                RoutingResult analysis =

                        RoutingResult.analyze(raw);

                require(

                        analysis.isValid(),

                        analysis.getErrors().toString()
                );
            }
        });

        // =====================================
        // TEST 38
        // =====================================

        runTest("Validation does not mutate routing", () -> {

            for (DesignRoutingResult raw
                    : rawResults.values()) {

                long wireBefore = raw.getTotalWireLength();

                long occupiedBefore =

                        raw.getGrid().getOccupiedNodeCount();

                Map<GridPoint, BitRef> ownersBefore =

                        new HashMap<>(
                                raw.getGrid().getWireOwners()
                        );

                validate(raw);

                require(

                        raw.getTotalWireLength() == wireBefore,

                        "Wire length modified"
                );

                require(

                        raw.getGrid().getOccupiedNodeCount()

                                == occupiedBefore,

                        "Grid occupancy modified"
                );

                require(

                        ownersBefore.equals(

                                raw.getGrid().getWireOwners()
                        ),

                        "Grid ownership modified"
                );
            }
        });

        // =====================================
        // FINAL HARDWARE SUMMARY
        // =====================================

        displayCombinedSummary(allReports);

        System.out.println();

        System.out.println(
                "=========================================="
        );

        System.out.println(
                "FAULT INJECTION RESULTS"
        );

        System.out.println(
                "=========================================="
        );

        System.out.println(

                "Original design: " + original.getStatus()
        );

        System.out.println(

                "Damaged design: " + damagedReport.getStatus()
        );

        System.out.println(

                "Detected open nets: "

                        + damagedReport.getOpenNetCount()
        );

        System.out.println(

                "Detected missing wires: "

                        + damagedReport.getViolationCount(

                                ViolationType.MISSING_WIRE
                        )
        );

        System.out.println(

                "Detected errors: "

                        + damagedReport.getErrorCount()
        );

        System.out.println();

        System.out.println(
                "=========================================="
        );

        System.out.println(
                "VALIDATION REPORT EXPORT"
        );

        System.out.println(
                "=========================================="
        );

        System.out.println(

                "Directory: " + directory
        );

        System.out.println(

                "Exported files: " + exported.size()
        );

        for (Path path : exported) {

            System.out.println(

                    "EXPORTED: " + path.getFileName()
            );
        }

        // =====================================
        // FINAL TEST REPORT
        // =====================================

        System.out.println();

        System.out.println(
                "=========================================="
        );

        System.out.println(
                "FINAL ROUTING VALIDATOR TEST REPORT"
        );

        System.out.println(
                "=========================================="
        );

        int totalTests = passedTests + failedTests;

        System.out.println("Total tests: " + totalTests);

        System.out.println("Passed tests: " + passedTests);

        System.out.println("Failed tests: " + failedTests);

        System.out.printf(

                Locale.US,

                "Pass rate: %.2f%%%n",

                passedTests * 100.0 / totalTests
        );

        if (failedTests == 0) {

            System.out.println();

            System.out.println(
                    "ALL 38 ROUTING VALIDATOR TESTS PASSED!"
            );

            System.out.println(
                    "INDEPENDENT BFS CONNECTIVITY: VERIFIED"
            );

            System.out.println(
                    "SHORT-CIRCUIT CHECKING: VERIFIED"
            );

            System.out.println(
                    "OPEN-NET DETECTION: VERIFIED"
            );

            System.out.println(
                    "WIRE GEOMETRY CHECKING: VERIFIED"
            );

            System.out.println(
                    "VIA LEGALITY CHECKING: VERIFIED"
            );

            System.out.println(
                    "OBSTACLE CHECKING: VERIFIED"
            );

            System.out.println(
                    "FAULT INJECTION: VERIFIED"
            );

            System.out.println(
                    "IMMUTABLE VALIDATION REPORTS: VERIFIED"
            );

            System.out.println(
                    "ALL FIVE HARDWARE DESIGNS: CHECKED"
            );

            System.out.println(
                    "174 ELECTRICAL NETS: PRESERVED"
            );

            System.out.println(
                    "485 PHYSICAL PINS: PRESERVED"
            );

            System.out.println(
                    "7 VALIDATION REPORT FILES: EXPORTED"
            );

            System.out.println(
                    "PREVIOUS ROUTING FUNCTIONALITY: PRESERVED"
            );

            System.out.println(
                    "MANUFACTURING SIGN-OFF: NOT PERFORMED"
            );

            System.out.println();

            System.out.println(
                    "DAY 14 STEP 8 COMPLETE!"
            );

            System.out.println();

            System.out.println(
                    "NEXT: RoutingVisualizer.java"
            );

        } else {

            throw new AssertionError(

                    "Routing validator tests failed"
            );
        }

        System.out.println(
                "=========================================="
        );
    }
}