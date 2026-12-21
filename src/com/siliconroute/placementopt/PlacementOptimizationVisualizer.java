package com.siliconroute.placementopt;

import java.awt.*;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.awt.geom.Line2D;
import java.awt.geom.Rectangle2D;
import java.awt.image.BufferedImage;

import java.io.IOException;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import java.util.*;
import java.util.List;

import javax.imageio.ImageIO;
import javax.swing.*;

public final class PlacementOptimizationVisualizer {

    public static final String VERSION = "V15";

    private static final Path EDA_DIRECTORY = Path.of(
            System.getProperty("user.home"),
            "Documents",
            "SiliconRoute_EDA"
    );

    private static final Path REPORT_DIRECTORY =
            EDA_DIRECTORY.resolve(
                    "joint_optimization_reports"
            );

    private static final Path OUTPUT_DIRECTORY =
            EDA_DIRECTORY.resolve(
                    "placement_optimization_visuals"
            );

    private static final Color BACKGROUND =
            new Color(10, 17, 28);

    private static final Color PANEL =
            new Color(17, 29, 44);

    private static final Color BORDER =
            new Color(49, 65, 83);

    private static final Color TEXT =
            new Color(232, 240, 249);

    private static final Color MUTED =
            new Color(155, 176, 198);

    private static final Color GREEN =
            new Color(52, 211, 153);

    private static final Color AMBER =
            new Color(251, 191, 36);

    private static final Color RED =
            new Color(248, 113, 113);

    private static final Color[] LAYER_COLORS = {
            new Color(56, 189, 248),
            new Color(74, 222, 128),
            new Color(192, 132, 252),
            new Color(251, 191, 36)
    };

    private static final Color[] CANDIDATE_COLORS = {
            new Color(148, 163, 184),
            new Color(52, 211, 153),
            new Color(96, 165, 250)
    };

    private static int passedTests = 0;

    // ==================================================
    // DATA MODELS
    // ==================================================

    public record Node(
            int x,
            int y,
            int layer
    ) {
    }

    public record Gate(
            String name,
            String type,
            int x,
            int y,
            int width,
            int height,
            int row
    ) {
    }

    public record Pin(
            String key,
            String owner,
            String displayName,
            String bit,
            boolean external,
            boolean sink,
            Node location
    ) {
    }

    public record RouteKey(
            String net,
            String bit,
            int pathIndex
    ) {
    }

    public record RoutePath(
            RouteKey key,
            List<Node> points
    ) {

        public RoutePath {

            points = List.copyOf(points);
        }
    }

    public record Edge(
            Node first,
            Node second
    ) {

        public static Edge of(
                Node a,
                Node b
        ) {

            Comparator<Node> order =
                    Comparator
                            .comparingInt(Node::layer)
                            .thenComparingInt(Node::x)
                            .thenComparingInt(Node::y);

            return order.compare(a, b) <= 0

                    ? new Edge(a, b)

                    : new Edge(b, a);
        }

        public boolean via() {

            return first.layer()
                    != second.layer();
        }
    }

    public record Candidate(
            String name,
            boolean selected,
            boolean eligible,
            double placementCost,
            long hpwl,
            int standard,
            int recovered,
            int connected,
            int failed,
            int complete,
            int open,
            double connectivity,
            long wireLength,
            long vias,
            int shorts,
            int integrityErrors,
            boolean valid,
            int rounds
    ) {
    }

    public record Round(
            String candidate,
            int number,
            String ordering,
            int softConnected,
            int overused,
            long excess,
            int bestConnected,
            int completeNets
    ) {
    }

    public record SinkRecord(
            String net,
            String bit,
            String key,
            boolean control,
            boolean selected,
            String change
    ) {
    }

    public record Resource(
            Node location,
            int historicalCost,
            int observations,
            int peakDemand,
            int finalSoftDemand,
            String legalOwner,
            boolean blocked
    ) {
    }

    public record Audit(
            Set<String> connectedPins,
            int completeNets,
            long wireLength,
            long vias,
            Map<Node, String> owners
    ) {

        public Audit {

            connectedPins =
                    Set.copyOf(connectedPins);

            owners =
                    Map.copyOf(owners);
        }
    }

    public record LayoutData(
            String title,
            List<Gate> gates,
            List<Pin> pins,
            List<RoutePath> paths,
            Candidate metrics,
            Audit audit
    ) {

        public LayoutData {

            gates = List.copyOf(gates);

            pins = List.copyOf(pins);

            paths = List.copyOf(paths);
        }
    }

    public record Data(
            int width,
            int height,
            int layers,
            LayoutData control,
            LayoutData selected,
            List<Candidate> candidates,
            List<Round> rounds,
            List<SinkRecord> sinks,
            List<Resource> resources,
            Set<String> movedGates
    ) {

        public Data {

            candidates = List.copyOf(candidates);

            rounds = List.copyOf(rounds);

            sinks = List.copyOf(sinks);

            resources = List.copyOf(resources);

            movedGates = Set.copyOf(movedGates);
        }
    }

    // ==================================================
    // DISPLAY OPTIONS
    // ==================================================

    public enum HeatMode {

        OFF,

        HISTORICAL_COST,

        OVERUSE_OBSERVATIONS,

        PEAK_DEMAND,

        FINAL_SOFT_DEMAND
    }

    private static final class ViewState {

        final boolean[] layers = {
                true, true, true, true
        };

        boolean showGates = true;

        boolean showRoutes = true;

        boolean showPins = false;

        boolean showMoved = true;

        HeatMode heat =
                HeatMode.HISTORICAL_COST;

        String selectedBit = "";

        boolean visible(int layer) {

            return layer >= 0

                    && layer < layers.length

                    && layers[layer];
        }
    }

    private record NetChoice(
            String bit,
            String label
    ) {

        @Override
        public String toString() {

            return label;
        }
    }

    // ==================================================
    // ROBUST CSV PARSER
    // ==================================================

    private static List<Map<String, String>> readCsv(
            Path file
    ) throws IOException {

        String input =
                Files.readString(
                        file,
                        StandardCharsets.UTF_8
                );

        List<List<String>> records =
                new ArrayList<>();

        List<String> fields =
                new ArrayList<>();

        StringBuilder current =
                new StringBuilder();

        boolean quoted = false;

        for (int i = 0;
                i < input.length();
                i++) {

            char c = input.charAt(i);

            if (c == '"') {

                if (quoted

                        && i + 1 < input.length()

                        && input.charAt(i + 1) == '"') {

                    current.append('"');

                    i++;

                } else {

                    quoted = !quoted;
                }

            } else if (c == ',' && !quoted) {

                fields.add(current.toString());

                current.setLength(0);

            } else if (
                    (c == '\n' || c == '\r')
                    && !quoted
            ) {

                fields.add(current.toString());

                records.add(
                        List.copyOf(fields)
                );

                fields.clear();

                current.setLength(0);

                if (c == '\r'

                        && i + 1 < input.length()

                        && input.charAt(i + 1) == '\n') {

                    i++;
                }

            } else {

                current.append(c);
            }
        }

        if (quoted) {

            throw new IOException(
                    "Unterminated CSV quotation: "
                    + file
            );
        }

        if (!fields.isEmpty()
                || current.length() > 0) {

            fields.add(current.toString());

            records.add(
                    List.copyOf(fields)
            );
        }

        if (records.isEmpty()) {

            throw new IOException(
                    "Empty CSV: " + file
            );
        }

        List<String> header =
                records.get(0);

        if (new HashSet<>(header).size()
                != header.size()) {

            throw new IOException(
                    "Duplicate CSV column name"
            );
        }

        List<Map<String, String>> result =
                new ArrayList<>();

        for (int i = 1;
                i < records.size();
                i++) {

            List<String> values =
                    records.get(i);

            if (values.size() == 1

                    && values.get(0).isBlank()) {

                continue;
            }

            if (values.size()
                    != header.size()) {

                throw new IOException(
                        "Invalid CSV row "
                        + (i + 1)
                        + " in " + file
                );
            }

            Map<String, String> row =
                    new LinkedHashMap<>();

            for (int j = 0;
                    j < header.size();
                    j++) {

                row.put(
                        header.get(j),
                        values.get(j)
                );
            }

            result.add(
                    Map.copyOf(row)
            );
        }

        return List.copyOf(result);
    }

    private static String value(
            Map<String, String> row,
            String key
    ) {

        String result = row.get(key);

        if (result == null) {

            throw new IllegalArgumentException(
                    "Missing CSV column: " + key
            );
        }

        return result;
    }

    private static int integer(
            Map<String, String> row,
            String key
    ) {

        return Integer.parseInt(
                value(row, key)
        );
    }

    private static long longValue(
            Map<String, String> row,
            String key
    ) {

        return Long.parseLong(
                value(row, key)
        );
    }

    private static double decimal(
            Map<String, String> row,
            String key
    ) {

        return Double.parseDouble(
                value(row, key)
        );
    }

    private static boolean bool(
            Map<String, String> row,
            String key
    ) {

        String text =
                value(row, key);

        if (!text.equalsIgnoreCase("true")

                && !text.equalsIgnoreCase("false")) {

            throw new IllegalArgumentException(
                    "Invalid boolean: " + text
            );
        }

        return Boolean.parseBoolean(text);
    }

    private static Path report(
            String filename
    ) {

        return REPORT_DIRECTORY.resolve(filename);
    }

    // ==================================================
    // LOAD ACTUAL BENCHMARK DATA
    // ==================================================

    private static List<Candidate> loadCandidates()
            throws IOException {

        List<Candidate> result =
                new ArrayList<>();

        for (var row : readCsv(
                report(
                        "alu_joint_candidate_benchmark.csv"
                )
        )) {

            result.add(
                    new Candidate(
                            value(row, "Candidate"),
                            bool(row, "Selected"),
                            bool(row, "Eligible"),
                            decimal(row, "Placement_Cost"),
                            longValue(row, "HPWL"),
                            integer(row, "Standard_Connected"),
                            integer(row, "Recovered_Connected"),
                            integer(row, "Final_Connected"),
                            integer(row, "Final_Failed"),
                            integer(row, "Complete_Nets"),
                            integer(row, "Open_Nets"),
                            decimal(row, "Connectivity_Percent"),
                            longValue(row, "Wire_Length"),
                            longValue(row, "Vias"),
                            integer(row, "Short_Circuits"),
                            integer(row, "Integrity_Errors"),
                            bool(row, "Valid"),
                            integer(row, "Negotiation_Rounds")
                    )
            );
        }

        return result;
    }

    // ==================================================
    // LOAD PHYSICAL GATES
    // ==================================================

    private static List<Gate> loadGates(
            String filename
    ) throws IOException {

        List<Gate> result =
                new ArrayList<>();

        for (var row :
                readCsv(report(filename))) {

            result.add(
                    new Gate(
                            value(row, "Instance_Name"),
                            value(row, "Gate_Type"),
                            integer(row, "X"),
                            integer(row, "Y"),
                            integer(row, "Width"),
                            integer(row, "Height"),
                            integer(row, "Row")
                    )
            );
        }

        return result;
    }

    // ==================================================
    // LOAD PHYSICAL PINS
    // ==================================================

    private static List<Pin> loadPins(
            String filename
    ) throws IOException {

        List<Pin> result =
                new ArrayList<>();

        for (var row :
                readCsv(report(filename))) {

            result.add(
                    new Pin(
                            value(row, "Pin_Key"),
                            value(row, "Owner"),
                            value(row, "Display_Name"),
                            value(row, "Electrical_Bit"),
                            bool(row, "External"),
                            bool(row, "Sink"),
                            new Node(
                                    integer(row, "X"),
                                    integer(row, "Y"),
                                    integer(row, "Layer")
                            )
                    )
            );
        }

        return result;
    }

    // ==================================================
    // LOAD MULTILAYER ROUTING PATHS
    // ==================================================

    private static List<RoutePath> loadPaths(
            String filename
    ) throws IOException {

        Map<RouteKey, TreeMap<Integer, Node>> paths =
                new LinkedHashMap<>();

        for (var row :
                readCsv(report(filename))) {

            RouteKey key =
                    new RouteKey(
                            value(row, "Net"),
                            value(row, "Electrical_Bit"),
                            integer(row, "Path_Index")
                    );

            Node point =
                    new Node(
                            integer(row, "X"),
                            integer(row, "Y"),
                            integer(row, "Layer")
                    );

            Node previous =
                    paths.computeIfAbsent(
                            key,
                            ignored -> new TreeMap<>()
                    ).putIfAbsent(
                            integer(row, "Point_Index"),
                            point
                    );

            if (previous != null) {

                throw new IOException(
                        "Duplicate path point"
                );
            }
        }

        List<RoutePath> result =
                new ArrayList<>();

        for (var entry : paths.entrySet()) {

            int expected = 0;

            for (int index :
                    entry.getValue().keySet()) {

                if (index != expected++) {

                    throw new IOException(
                            "Non-contiguous path indices"
                    );
                }
            }

            result.add(
                    new RoutePath(
                            entry.getKey(),
                            new ArrayList<>(
                                    entry.getValue()
                                            .values()
                            )
                    )
            );
        }

        return result;
    }

    // ==================================================
    // LOAD CONVERGENCE HISTORY
    // ==================================================

    private static List<Round> loadRounds()
            throws IOException {

        List<Round> result =
                new ArrayList<>();

        for (var row : readCsv(
                report("alu_joint_convergence.csv")
        )) {

            result.add(
                    new Round(
                            value(row, "Candidate"),
                            integer(row, "Round"),
                            value(row, "Ordering"),
                            integer(row, "Soft_Connected"),
                            integer(row, "Overused_Nodes"),
                            longValue(row, "Excess_Demand"),
                            integer(row, "Best_Connected"),
                            integer(row, "Best_Complete_Nets")
                    )
            );
        }

        return result;
    }

    // ==================================================
    // LOAD SINK COMPARISON
    // ==================================================

    private static List<SinkRecord> loadSinks()
            throws IOException {

        List<SinkRecord> result =
                new ArrayList<>();

        for (var row : readCsv(
                report(
                        "alu_joint_sink_comparison.csv"
                )
        )) {

            result.add(
                    new SinkRecord(
                            value(row, "Net"),
                            value(row, "Electrical_Bit"),
                            value(row, "Pin_Key"),
                            bool(row, "Control_Connected"),
                            bool(row, "Selected_Connected"),
                            value(row, "Change")
                    )
            );
        }

        return result;
    }

    // ==================================================
    // LOAD ACTUAL RESOURCE HISTORY
    // ==================================================

    private static List<Resource> loadResources()
            throws IOException {

        List<Resource> result =
                new ArrayList<>();

        for (var row : readCsv(
                report(
                        "alu_joint_selected_resource_history.csv"
                )
        )) {

            result.add(
                    new Resource(
                            new Node(
                                    integer(row, "X"),
                                    integer(row, "Y"),
                                    integer(row, "Layer")
                            ),
                            integer(row, "Historical_Cost"),
                            integer(row, "Overuse_Observations"),
                            integer(row, "Peak_Demand"),
                            integer(row, "Final_Soft_Demand"),
                            value(row, "Legal_Owner"),
                            bool(row, "Blocked")
                    )
            );
        }

        return result;
    }

    // ==================================================
    // GEOMETRY VALIDATION
    // ==================================================

    private static boolean inBounds(
            Node node,
            int width,
            int height,
            int layers
    ) {

        return node.x() >= 0

                && node.x() < width

                && node.y() >= 0

                && node.y() < height

                && node.layer() >= 0

                && node.layer() < layers;
    }

    private static Map<String, Gate> gateIndex(
            List<Gate> gates
    ) {

        Map<String, Gate> result =
                new LinkedHashMap<>();

        for (Gate gate : gates) {

            if (result.putIfAbsent(
                    gate.name(),
                    gate
            ) != null) {

                throw new IllegalArgumentException(
                        "Duplicate gate"
                );
            }
        }

        return result;
    }

    private static boolean legalGeometry(
            List<Gate> gates,
            int width,
            int height
    ) {

        for (Gate gate : gates) {

            if (gate.width() <= 0

                    || gate.height() <= 0

                    || gate.x() < 0

                    || gate.y() < 0

                    || gate.x() + gate.width() > width

                    || gate.y() + gate.height() > height) {

                return false;
            }
        }

        for (int i = 0;
                i < gates.size();
                i++) {

            Gate a = gates.get(i);

            for (int j = i + 1;
                    j < gates.size();
                    j++) {

                Gate b = gates.get(j);

                boolean overlap =
                        a.x() < b.x() + b.width()

                        && b.x() < a.x() + a.width()

                        && a.y() < b.y() + b.height()

                        && b.y() < a.y() + a.height();

                if (overlap) {

                    return false;
                }
            }
        }

        return true;
    }

    private static boolean sameInventory(
            List<Gate> first,
            List<Gate> second
    ) {

        Map<String, Gate> a =
                gateIndex(first);

        Map<String, Gate> b =
                gateIndex(second);

        if (!a.keySet().equals(b.keySet())) {

            return false;
        }

        for (String name : a.keySet()) {

            Gate ga = a.get(name);

            Gate gb = b.get(name);

            if (!ga.type().equals(gb.type())

                    || ga.width() != gb.width()

                    || ga.height() != gb.height()) {

                return false;
            }
        }

        return true;
    }

    // ==================================================
    // PIN VALIDATION
    // ==================================================

    private static boolean validPins(
            List<Pin> pins,
            List<Gate> gates,
            int width,
            int height,
            int layers
    ) {

        Map<String, Gate> gateIndex =
                gateIndex(gates);

        Set<String> identities =
                new HashSet<>();

        Set<Node> locations =
                new HashSet<>();

        for (Pin pin : pins) {

            if (!identities.add(pin.key())

                    || !locations.add(pin.location())

                    || !inBounds(
                            pin.location(),
                            width,
                            height,
                            layers
                    )) {

                return false;
            }

            if (!pin.external()) {

                Gate gate =
                        gateIndex.get(pin.owner());

                Node p = pin.location();

                if (gate == null

                        || p.x() < gate.x()

                        || p.x() >= gate.x()
                                + gate.width()

                        || p.y() < gate.y()

                        || p.y() >= gate.y()
                                + gate.height()) {

                    return false;
                }
            }
        }

        return true;
    }

    private static Map<String, Pin> pinIndex(
            List<Pin> pins
    ) {

        Map<String, Pin> result =
                new HashMap<>();

        for (Pin pin : pins) {

            result.put(pin.key(), pin);
        }

        return result;
    }

    private static boolean samePins(
            List<Pin> first,
            List<Pin> second
    ) {

        Map<String, Pin> a =
                pinIndex(first);

        Map<String, Pin> b =
                pinIndex(second);

        if (!a.keySet().equals(b.keySet())) {

            return false;
        }

        for (String key : a.keySet()) {

            Pin p = a.get(key);

            Pin q = b.get(key);

            if (!p.bit().equals(q.bit())

                    || !p.owner().equals(q.owner())

                    || p.external() != q.external()

                    || p.sink() != q.sink()) {

                return false;
            }

            if (p.external()

                    && !p.location().equals(
                            q.location()
                    )) {

                return false;
            }
        }

        return true;
    }

    private static Map<String, List<Pin>> groupPins(
            List<Pin> pins
    ) {

        Map<String, List<Pin>> result =
                new LinkedHashMap<>();

        for (Pin pin : pins) {

            result.computeIfAbsent(
                    pin.bit(),
                    ignored -> new ArrayList<>()
            ).add(pin);
        }

        return result;
    }

    // ==================================================
    // INDEPENDENT HPWL CALCULATION
    // ==================================================

    private static long calculateHPWL(
            List<Pin> pins
    ) {

        long total = 0;

        for (List<Pin> net :
                groupPins(pins).values()) {

            int minX =
                    Integer.MAX_VALUE;

            int minY =
                    Integer.MAX_VALUE;

            int maxX =
                    Integer.MIN_VALUE;

            int maxY =
                    Integer.MIN_VALUE;

            for (Pin pin : net) {

                Node p = pin.location();

                minX = Math.min(minX, p.x());

                maxX = Math.max(maxX, p.x());

                minY = Math.min(minY, p.y());

                maxY = Math.max(maxY, p.y());
            }

            total += (long) maxX - minX

                    + (long) maxY - minY;
        }

        return total;
    }

    // ==================================================
    // INDEPENDENT ROUTING GRAPH AUDIT
    // ==================================================

    private static Audit audit(
            List<Pin> pins,
            List<RoutePath> paths,
            int width,
            int height,
            int layers
    ) {

        Map<String, List<Pin>> grouped =
                groupPins(pins);

        Map<Node, String> pinOwners =
                new HashMap<>();

        for (Pin pin : pins) {

            pinOwners.put(
                    pin.location(),
                    pin.bit()
            );
        }

        Map<String, Map<Node, Set<Node>>> graphs =
                new HashMap<>();

        Map<String, Set<Edge>> edges =
                new HashMap<>();

        Map<Node, String> owners =
                new HashMap<>();

        for (RoutePath path : paths) {

            String bit =
                    path.key().bit();

            if (!grouped.containsKey(bit)) {

                throw new IllegalStateException(
                        "Unknown electrical route: " + bit
                );
            }

            Map<Node, Set<Node>> graph =
                    graphs.computeIfAbsent(
                            bit,
                            ignored -> new HashMap<>()
                    );

            Set<Edge> netEdges =
                    edges.computeIfAbsent(
                            bit,
                            ignored -> new HashSet<>()
                    );

            Node previous = null;

            for (Node point :
                    path.points()) {

                if (!inBounds(
                        point,
                        width,
                        height,
                        layers
                )) {

                    throw new IllegalStateException(
                            "Out-of-bounds routing point"
                    );
                }

                String pinOwner =
                        pinOwners.get(point);

                if (pinOwner != null

                        && !pinOwner.equals(bit)) {

                    throw new IllegalStateException(
                            "Foreign pin access"
                    );
                }

                String old =
                        owners.putIfAbsent(
                                point,
                                bit
                        );

                if (old != null

                        && !old.equals(bit)) {

                    throw new IllegalStateException(
                            "Cross-net routing collision"
                    );
                }

                graph.computeIfAbsent(
                        point,
                        ignored -> new HashSet<>()
                );

                if (previous != null) {

                    int distance =
                            Math.abs(
                                    previous.x()
                                    - point.x()
                            )

                            + Math.abs(
                                    previous.y()
                                    - point.y()
                            )

                            + Math.abs(
                                    previous.layer()
                                    - point.layer()
                            );

                    if (distance != 1) {

                        throw new IllegalStateException(
                                "Illegal path movement"
                        );
                    }

                    graph.computeIfAbsent(
                            previous,
                            ignored -> new HashSet<>()
                    ).add(point);

                    graph.get(point).add(previous);

                    netEdges.add(
                            Edge.of(previous, point)
                    );
                }

                previous = point;
            }
        }

        Set<String> connected =
                new HashSet<>();

        int complete = 0;

        for (var entry : grouped.entrySet()) {

            String bit = entry.getKey();

            List<Pin> netPins =
                    entry.getValue();

            List<Pin> drivers =
                    netPins.stream()

                            .filter(pin -> !pin.sink())

                            .toList();

            if (drivers.size() != 1) {

                throw new IllegalStateException(
                        "ALU net must have one driver: "
                        + bit
                );
            }

            Node source =
                    drivers.get(0).location();

            Map<Node, Set<Node>> graph =
                    graphs.getOrDefault(
                            bit,
                            Map.of()
                    );

            Set<Node> visited =
                    new HashSet<>();

            ArrayDeque<Node> queue =
                    new ArrayDeque<>();

            visited.add(source);

            queue.add(source);

            while (!queue.isEmpty()) {

                Node point =
                        queue.removeFirst();

                for (Node next :
                        graph.getOrDefault(
                                point,
                                Set.of()
                        )) {

                    if (visited.add(next)) {

                        queue.addLast(next);
                    }
                }
            }

            if (!visited.containsAll(
                    graph.keySet()
            )) {

                throw new IllegalStateException(
                        "Disconnected route fragment"
                );
            }

            int sinkCount = 0;

            int connectedCount = 0;

            for (Pin pin : netPins) {

                if (pin.sink()) {

                    sinkCount++;

                    if (visited.contains(
                            pin.location()
                    )) {

                        connected.add(pin.key());

                        connectedCount++;
                    }
                }
            }

            if (sinkCount > 0

                    && connectedCount == sinkCount) {

                complete++;
            }
        }

        long wire = 0;

        long vias = 0;

        for (Set<Edge> netEdges :
                edges.values()) {

            for (Edge edge : netEdges) {

                if (edge.via()) {

                    vias++;

                } else {

                    wire++;
                }
            }
        }

        return new Audit(
                connected,
                complete,
                wire,
                vias,
                owners
        );
    }

    // ==================================================
    // SINK ACCOUNTING
    // ==================================================

    private static boolean validSinkReport(
            List<SinkRecord> sinks,
            LayoutData control,
            LayoutData selected
    ) {

        Map<String, Pin> pins =
                pinIndex(control.pins());

        Set<String> seen =
                new HashSet<>();

        for (SinkRecord record : sinks) {

            Pin pin = pins.get(record.key());

            if (pin == null

                    || !pin.sink()

                    || !seen.add(record.key())

                    || !pin.bit().equals(record.bit())) {

                return false;
            }

            boolean before =
                    control.audit()
                            .connectedPins()
                            .contains(record.key());

            boolean after =
                    selected.audit()
                            .connectedPins()
                            .contains(record.key());

            String expected =
                    before && after
                            ? "RETAINED"
                            : before
                                    ? "LOST"
                                    : after
                                            ? "GAINED"
                                            : "STILL_DISCONNECTED";

            if (before != record.control()

                    || after != record.selected()

                    || !expected.equals(record.change())) {

                return false;
            }
        }

        return seen.size() == 245;
    }

    // ==================================================
    // CONVERGENCE VALIDATION
    // ==================================================

    private static boolean validConvergence(
            List<Candidate> candidates,
            List<Round> rounds
    ) {

        for (Candidate candidate :
                candidates) {

            List<Round> history =
                    rounds.stream()

                            .filter(round ->
                                    round.candidate()
                                            .equals(
                                                candidate.name()
                                            )
                            )

                            .sorted(
                                    Comparator.comparingInt(
                                            Round::number
                                    )
                            )

                            .toList();

            if (history.isEmpty()

                    || history.size()
                    != candidate.rounds()

                    || history.size() > 6) {

                return false;
            }

            int previous =
                    candidate.recovered();

            int expectedRound = 1;

            for (Round round : history) {

                if (round.number()
                        != expectedRound++

                        || round.bestConnected()
                        < previous

                        || round.bestConnected() > 245) {

                    return false;
                }

                previous = round.bestConnected();
            }

            if (previous
                    != candidate.connected()) {

                return false;
            }
        }

        return true;
    }

    // ==================================================
    // RESOURCE HISTORY VALIDATION
    // ==================================================

    private static boolean validResources(
            List<Resource> resources,
            LayoutData layout,
            int width,
            int height,
            int layers
    ) {

        Set<Node> seen =
                new HashSet<>();

        for (Resource resource :
                resources) {

            Node point =
                    resource.location();

            if (!inBounds(
                    point,
                    width,
                    height,
                    layers
            )

                    || !seen.add(point)

                    || resource.historicalCost() < 0

                    || resource.observations() < 0

                    || resource.peakDemand() < 0

                    || resource.finalSoftDemand() < 0) {

                return false;
            }

            String expected =
                    layout.audit().owners()
                            .getOrDefault(point, "");

            if (!expected.equals(
                    resource.legalOwner()
            )) {

                return false;
            }

            if (!expected.isEmpty()

                    && resource.blocked()) {

                return false;
            }
        }

        return !resources.isEmpty()

                && seen.containsAll(
                        layout.audit().owners()
                                .keySet()
                );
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

    private static String findLabel(
            List<String> lines,
            String prefix
    ) {

        for (String line : lines) {

            if (line.startsWith(prefix)) {

                return line.substring(
                        prefix.length()
                ).trim();
            }
        }

        throw new IllegalArgumentException(
                "Missing report label: " + prefix
        );
    }

    // ==================================================
    // LOAD AND VERIFY ALL REAL DATA
    // ==================================================

    public static Data loadData()
            throws IOException {

        List<String> geometry =
                Files.readAllLines(
                        EDA_DIRECTORY.resolve(
                                "placement_routing_reports"
                        ).resolve(
                                "alu_placement_routing_summary.txt"
                        )
                );

        String[] die =
                findLabel(
                        geometry,
                        "Die:"
                ).split("\\s*x\\s*");

        int width =
                Integer.parseInt(die[0]);

        int height =
                Integer.parseInt(die[1]);

        int layers =
                Integer.parseInt(
                        findLabel(
                                geometry,
                                "Metal layers:"
                        )
                );

        test(
                width == 64

                && height == 45

                && layers == 4,

                "Actual ALU die and metal-layer configuration"
        );

        List<Candidate> candidates =
                loadCandidates();

        Candidate controlMetrics =
                candidates.stream()

                        .filter(candidate ->
                                candidate.name()
                                        .equals(
                                            "ORIGINAL_PLACEMENT"
                                        )
                        )

                        .findFirst()

                        .orElseThrow();

        Candidate selectedMetrics =
                candidates.stream()

                        .filter(Candidate::selected)

                        .findFirst()

                        .orElseThrow();

        test(
                candidates.size() == 3

                && candidates.stream()
                        .filter(Candidate::selected)
                        .count() == 1

                && selectedMetrics.name()
                        .equals("OPTIMIZED_PLACEMENT")

                && candidates.stream()
                        .allMatch(Candidate::valid),

                "Actual candidate selection and validity"
        );

        test(
                controlMetrics.connected() == 113

                && controlMetrics.complete() == 39

                && selectedMetrics.connected() == 137

                && selectedMetrics.failed() == 108

                && selectedMetrics.complete() == 48

                && selectedMetrics.open() == 82

                && Math.abs(
                        selectedMetrics.connectivity()
                        - 55.9184
                ) < 0.0001,

                "Actual 55.9184% ALU result matched"
        );

        List<Gate> controlGates =
                loadGates(
                        "alu_joint_control_placement.csv"
                );

        List<Gate> selectedGates =
                loadGates(
                        "alu_joint_selected_placement.csv"
                );

        test(
                controlGates.size() == 119

                && selectedGates.size() == 119

                && sameInventory(
                        controlGates,
                        selectedGates
                ),

                "All 119 physical gates preserved"
        );

        test(
                legalGeometry(
                        controlGates,
                        width,
                        height
                )

                && legalGeometry(
                        selectedGates,
                        width,
                        height
                ),

                "Both layouts have valid non-overlapping geometry"
        );

        Set<String> moved =
                new HashSet<>();

        Map<String, Gate> oldGates =
                gateIndex(controlGates);

        for (Gate gate : selectedGates) {

            Gate old =
                    oldGates.get(gate.name());

            if (old.x() != gate.x()

                    || old.y() != gate.y()

                    || old.row() != gate.row()) {

                moved.add(gate.name());
            }
        }

        test(
                moved.size() == 82,

                "Actual 82 relocated gates verified"
        );

        List<Pin> controlPins =
                loadPins(
                        "alu_joint_control_pins.csv"
                );

        List<Pin> selectedPins =
                loadPins(
                        "alu_joint_selected_pins.csv"
                );

        test(
                controlPins.size() == 375

                && selectedPins.size() == 375

                && validPins(
                        controlPins,
                        controlGates,
                        width,
                        height,
                        layers
                )

                && validPins(
                        selectedPins,
                        selectedGates,
                        width,
                        height,
                        layers
                ),

                "375 physical pin coordinates verified"
        );

        test(
                samePins(
                        controlPins,
                        selectedPins
                )

                && selectedPins.stream()
                        .filter(Pin::external)
                        .count() == 18,

                "Logical pin identities and external terminals preserved"
        );

        test(
                groupPins(controlPins).size() == 130

                && groupPins(selectedPins).size() == 130

                && selectedPins.stream()
                        .filter(Pin::sink)
                        .count() == 245,

                "130 electrical nets and 245 sinks verified"
        );

        test(
                calculateHPWL(controlPins) == 4927

                && calculateHPWL(selectedPins) == 3762

                && selectedMetrics.hpwl() == 3762,

                "Actual HPWL reduction independently verified"
        );

        List<RoutePath> controlPaths =
                loadPaths(
                        "alu_joint_control_routes.csv"
                );

        List<RoutePath> selectedPaths =
                loadPaths(
                        "alu_joint_selected_routes.csv"
                );

        Audit controlAudit =
                audit(
                        controlPins,
                        controlPaths,
                        width,
                        height,
                        layers
                );

        Audit selectedAudit =
                audit(
                        selectedPins,
                        selectedPaths,
                        width,
                        height,
                        layers
                );

        test(
                !controlPaths.isEmpty()

                && !selectedPaths.isEmpty(),

                "Multilayer route graph and ownership audit"
        );

        test(
                controlAudit.wireLength()
                == controlMetrics.wireLength()

                && controlAudit.vias()
                == controlMetrics.vias()

                && selectedAudit.wireLength() == 3309

                && selectedAudit.vias() == 394

                && selectedAudit.wireLength()
                == selectedMetrics.wireLength()

                && selectedAudit.vias()
                == selectedMetrics.vias(),

                "Unique wire segments and vias independently counted"
        );

        test(
                controlAudit.connectedPins()
                        .size() == 113

                && selectedAudit.connectedPins()
                        .size() == 137,

                "Driver-to-sink reachability independently verified"
        );

        test(
                controlAudit.completeNets() == 39

                && selectedAudit.completeNets() == 48,

                "Fully routed electrical nets independently verified"
        );

        LayoutData control =
                new LayoutData(
                        "Original placement",
                        controlGates,
                        controlPins,
                        controlPaths,
                        controlMetrics,
                        controlAudit
                );

        LayoutData selected =
                new LayoutData(
                        "Optimized placement",
                        selectedGates,
                        selectedPins,
                        selectedPaths,
                        selectedMetrics,
                        selectedAudit
                );

        List<SinkRecord> sinks =
                loadSinks();

        test(
                validSinkReport(
                        sinks,
                        control,
                        selected
                ),

                "Individual sink connectivity report verified"
        );

        test(
                sinks.stream()
                        .filter(sink ->
                                sink.change()
                                        .equals("GAINED")
                        ).count() == 54

                && sinks.stream()
                        .filter(sink ->
                                sink.change()
                                        .equals("LOST")
                        ).count() == 30,

                "54 gained and 30 lost sink identities verified"
        );

        List<Round> rounds =
                loadRounds();

        test(
                validConvergence(
                        candidates,
                        rounds
                ),

                "Negotiation convergence verified"
        );

        List<Resource> resources =
                loadResources();

        test(
                validResources(
                        resources,
                        selected,
                        width,
                        height,
                        layers
                ),

                "Actual resource history and legal wire ownership verified"
        );

        test(
                selectedMetrics.eligible()

                && candidates.stream()
                        .filter(Candidate::eligible)
                        .noneMatch(candidate ->
                                candidate.connected()
                                > selectedMetrics.connected()

                                || (
                                    candidate.connected()
                                    == selectedMetrics.connected()

                                    && candidate.complete()
                                    > selectedMetrics.complete()
                                )
                        ),

                "Best connectivity and complete-net ranking verified"
        );

        String summary =
                Files.readString(
                        report(
                                "alu_joint_optimization_summary.txt"
                        )
                );

        test(
                summary.contains(
                        "Selected placement: OPTIMIZED_PLACEMENT"
                )

                && summary.contains(
                        "Control reproduction: MATCHED"
                )

                && selectedMetrics.shorts() == 0

                && selectedMetrics.integrityErrors() == 0,

                "Actual final validation and control reference"
        );

        return new Data(
                width,
                height,
                layers,
                control,
                selected,
                candidates,
                rounds,
                sinks,
                resources,
                moved
        );
    }

    // ==================================================
    // GRAPHICS UTILITIES
    // ==================================================

    private static void quality(
            Graphics2D g
    ) {

        g.setRenderingHint(
                RenderingHints.KEY_ANTIALIASING,
                RenderingHints.VALUE_ANTIALIAS_ON
        );

        g.setRenderingHint(
                RenderingHints.KEY_TEXT_ANTIALIASING,
                RenderingHints.VALUE_TEXT_ANTIALIAS_ON
        );
    }

    private static void text(
            Graphics2D g,
            String text,
            int x,
            int y,
            int size,
            Color color,
            boolean bold
    ) {

        g.setColor(color);

        g.setFont(
                new Font(
                        Font.SANS_SERIF,
                        bold ? Font.BOLD : Font.PLAIN,
                        size
                )
        );

        g.drawString(text, x, y);
    }

    private static String percentage(
            double value
    ) {

        return String.format(
                Locale.US,
                "%.4f%%",
                value
        );
    }

    private static Color alpha(
            Color color,
            int opacity
    ) {

        return new Color(
                color.getRed(),
                color.getGreen(),
                color.getBlue(),
                opacity
        );
    }

    private static String shortName(
            String name
    ) {

        return switch (name) {

            case "ORIGINAL_PLACEMENT" ->
                    "Original";

            case "OPTIMIZED_PLACEMENT" ->
                    "Optimized";

            case "ALTERNATIVE_SEARCH" ->
                    "Alternative";

            case "HYBRID_LEGALIZED" ->
                    "Hybrid";

            default -> name;
        };
    }

    // ==================================================
    // DASHBOARD HEADER
    // ==================================================

    private static void drawHeader(
            Graphics2D g,
            int width,
            int height,
            Data data
    ) {

        quality(g);

        g.setColor(BACKGROUND);

        g.fillRect(
                0, 0, width, height
        );

        text(
                g,
                "SiliconRoute V15",
                18, 28, 22,
                TEXT, true
        );

        text(
                g,
                "Joint placement and negotiated routing",
                18, 48, 12,
                MUTED, false
        );

        int cardWidth =
                (width - 60) / 4;

        String[] labels = {

                "Control connectivity",

                "Selected connectivity",

                "Connected sinks",

                "Fully routed nets"
        };

        String[] values = {

                percentage(
                        data.control()
                                .metrics()
                                .connectivity()
                ),

                percentage(
                        data.selected()
                                .metrics()
                                .connectivity()
                ),

                data.selected()
                        .metrics()
                        .connected()
                        + " / 245",

                data.selected()
                        .metrics()
                        .complete()
                        + " / 130"
        };

        for (int i = 0;
                i < 4;
                i++) {

            int x =
                    18 + i * (cardWidth + 8);

            g.setColor(PANEL);

            g.fillRoundRect(
                    x, 59,
                    cardWidth, 54,
                    10, 10
            );

            text(
                    g,
                    labels[i],
                    x + 10, 76,
                    11, MUTED, false
            );

            text(
                    g,
                    values[i],
                    x + 10, 100,
                    21,
                    i == 0 ? TEXT : GREEN,
                    true
            );
        }
    }

    // ==================================================
    // CHIP VIEW TRANSFORMATION
    // ==================================================

    private record ViewTransform(
            double scale,
            double x,
            double y
    ) {

        double px(int coordinate) {

            return x + coordinate * scale;
        }

        double py(int coordinate) {

            return y + coordinate * scale;
        }

        double centerX(Node point) {

            return px(point.x()) + scale / 2;
        }

        double centerY(Node point) {

            return py(point.y()) + scale / 2;
        }
    }

    private static ViewTransform transform(
            int panelWidth,
            int panelHeight,
            Data data
    ) {

        double scale =
                Math.max(
                        0.1,
                        Math.min(
                                (panelWidth - 38.0)
                                / data.width(),

                                (panelHeight - 106.0)
                                / data.height()
                        )
                );

        double plotWidth =
                data.width() * scale;

        double plotHeight =
                data.height() * scale;

        return new ViewTransform(
                scale,
                (panelWidth - plotWidth) / 2.0,
                60 + Math.max(
                        0,
                        (panelHeight - 106
                        - plotHeight) / 2.0
                )
        );
    }

    // ==================================================
    // CONGESTION HEATMAP
    // ==================================================

    private static int resourceValue(
            Resource resource,
            HeatMode mode
    ) {

        return switch (mode) {

            case OFF -> 0;

            case HISTORICAL_COST ->
                    resource.historicalCost();

            case OVERUSE_OBSERVATIONS ->
                    resource.observations();

            case PEAK_DEMAND ->
                    resource.peakDemand();

            case FINAL_SOFT_DEMAND ->
                    resource.finalSoftDemand();
        };
    }

    private static String heatLabel(
            HeatMode mode
    ) {

        return switch (mode) {

            case OFF ->
                    "Heatmap off";

            case HISTORICAL_COST ->
                    "Historical congestion cost";

            case OVERUSE_OBSERVATIONS ->
                    "Recurring overuse";

            case PEAK_DEMAND ->
                    "Peak resource demand";

            case FINAL_SOFT_DEMAND ->
                    "Temporary final demand";
        };
    }

    private static int drawHeatmap(
            Graphics2D g,
            Data data,
            ViewTransform transform,
            ViewState state
    ) {

        if (state.heat == HeatMode.OFF) {

            return 0;
        }

        int[][] values =
                new int[data.width()][data.height()];

        int maximum = 0;

        for (Resource resource :
                data.resources()) {

            Node point =
                    resource.location();

            if (!state.visible(
                    point.layer()
            )) {

                continue;
            }

            int value =
                    resourceValue(
                            resource,
                            state.heat
                    );

            values[point.x()][point.y()] =
                    Math.max(
                            values[point.x()][point.y()],
                            value
                    );

            maximum =
                    Math.max(maximum, value);
        }

        if (maximum == 0) {

            return 0;
        }

        for (int x = 0;
                x < data.width();
                x++) {

            for (int y = 0;
                    y < data.height();
                    y++) {

                if (values[x][y] == 0) {

                    continue;
                }

                float ratio =
                        (float) values[x][y]
                        / maximum;

                Color color =
                        Color.getHSBColor(
                                0.14f * (1.0f - ratio),
                                0.95f,
                                1.0f
                        );

                g.setColor(
                        alpha(
                                color,
                                45 + (int) (ratio * 130)
                        )
                );

                g.fill(
                        new Rectangle2D.Double(
                                transform.px(x),
                                transform.py(y),
                                transform.scale(),
                                transform.scale()
                        )
                );
            }
        }

        return maximum;
    }

    // ==================================================
    // GATE COLORS
    // ==================================================

    private static Color gateColor(
            String type
    ) {

        if (type.contains("XNOR")) {

            return new Color(126, 112, 206);
        }

        if (type.contains("XOR")) {

            return new Color(99, 102, 241);
        }

        if (type.contains("NAND")) {

            return new Color(52, 133, 150);
        }

        if (type.contains("NOR")) {

            return new Color(171, 108, 148);
        }

        if (type.contains("AND")) {

            return new Color(54, 130, 110);
        }

        if (type.contains("OR")) {

            return new Color(153, 102, 52);
        }

        return new Color(100, 116, 139);
    }

    // ==================================================
    // DRAW PHYSICAL CHIP LAYOUT
    // ==================================================

    private static void drawLayout(
            Graphics2D g,
            int width,
            int height,
            Data data,
            LayoutData layout,
            ViewState state,
            boolean selected
    ) {

        quality(g);

        g.setColor(PANEL);

        g.fillRoundRect(
                2, 2,
                width - 4,
                height - 4,
                12, 12
        );

        text(
                g,
                layout.title(),
                16, 25,
                17, TEXT, true
        );

        text(
                g,
                percentage(
                        layout.metrics().connectivity()
                )
                + "   |   HPWL "
                + layout.metrics().hpwl()
                + "   |   Nets "
                + layout.metrics().complete()
                + "/130",
                16, 45,
                12,
                selected ? GREEN : MUTED,
                true
        );

        ViewTransform t =
                transform(
                        width,
                        height,
                        data
                );

        Rectangle2D die =
                new Rectangle2D.Double(
                        t.x(),
                        t.y(),
                        data.width() * t.scale(),
                        data.height() * t.scale()
                );

        g.setColor(BACKGROUND);

        g.fill(die);

        int heatMaximum = 0;

        if (selected) {

            heatMaximum =
                    drawHeatmap(
                            g,
                            data,
                            t,
                            state
                    );
        }

        // Abstract grid.

        g.setColor(
                alpha(BORDER, 100)
        );

        g.setStroke(
                new BasicStroke(0.5f)
        );

        for (int x = 0;
                x <= data.width();
                x += 8) {

            g.draw(
                    new Line2D.Double(
                            t.px(x),
                            t.y(),
                            t.px(x),
                            t.py(data.height())
                    )
            );
        }

        for (int y = 0;
                y <= data.height();
                y += 8) {

            g.draw(
                    new Line2D.Double(
                            t.x(),
                            t.py(y),
                            t.px(data.width()),
                            t.py(y)
                    )
            );
        }

        // Physical standard cells.

        if (state.showGates) {

            for (Gate gate :
                    layout.gates()) {

                Rectangle2D rectangle =
                        new Rectangle2D.Double(
                                t.px(gate.x()),
                                t.py(gate.y()),
                                gate.width()
                                * t.scale(),
                                gate.height()
                                * t.scale()
                        );

                g.setColor(
                        alpha(
                                gateColor(gate.type()),
                                155
                        )
                );

                g.fill(rectangle);

                boolean moved =
                        state.showMoved

                        && data.movedGates()
                                .contains(gate.name());

                g.setColor(
                        moved
                                ? alpha(AMBER, 220)
                                : BORDER
                );

                g.setStroke(
                        new BasicStroke(
                                moved ? 1.1f : 0.5f
                        )
                );

                g.draw(rectangle);
            }
        }

        // Metal-layer routes.

        if (state.showRoutes) {

            for (RoutePath path :
                    layout.paths()) {

                boolean highlighted =
                        !state.selectedBit.isEmpty()

                        && path.key().bit()
                                .equals(
                                    state.selectedBit
                                );

                boolean dimmed =
                        !state.selectedBit.isEmpty()

                        && !highlighted;

                List<Node> points =
                        path.points();

                for (int i = 1;
                        i < points.size();
                        i++) {

                    Node a = points.get(i - 1);

                    Node b = points.get(i);

                    if (a.layer() == b.layer()) {

                        if (!state.visible(
                                a.layer()
                        )) {

                            continue;
                        }

                        Color layerColor =
                                LAYER_COLORS[a.layer()];

                        g.setColor(
                                alpha(
                                        layerColor,
                                        dimmed
                                                ? 35
                                                : highlighted
                                                        ? 255
                                                        : 175
                                )
                        );

                        g.setStroke(
                                new BasicStroke(
                                        highlighted
                                                ? 3.0f
                                                : 1.2f,
                                        BasicStroke.CAP_ROUND,
                                        BasicStroke.JOIN_ROUND
                                )
                        );

                        g.draw(
                                new Line2D.Double(
                                        t.centerX(a),
                                        t.centerY(a),
                                        t.centerX(b),
                                        t.centerY(b)
                                )
                        );

                    } else {

                        if (!state.visible(
                                a.layer()
                        )

                                && !state.visible(
                                        b.layer()
                                )) {

                            continue;
                        }

                        int x = (int) Math.round(
                                t.centerX(a)
                        );

                        int y = (int) Math.round(
                                t.centerY(a)
                        );

                        int size =
                                highlighted ? 6 : 3;

                        g.setColor(
                                alpha(
                                        Color.WHITE,
                                        dimmed ? 35 : 215
                                )
                        );

                        g.fillOval(
                                x - size / 2,
                                y - size / 2,
                                size,
                                size
                        );
                    }
                }
            }
        }

        // External and internal physical pins.

        for (Pin pin : layout.pins()) {

            boolean highlighted =
                    !state.selectedBit.isEmpty()

                    && pin.bit()
                            .equals(state.selectedBit);

            if (!state.showPins

                    && !pin.external()

                    && !highlighted) {

                continue;
            }

            if (!state.visible(
                    pin.location().layer()
            )) {

                continue;
            }

            boolean connected =
                    !pin.sink()

                    || layout.audit()
                            .connectedPins()
                            .contains(pin.key());

            int size =
                    highlighted ? 7

                    : pin.external() ? 5 : 3;

            int x = (int) Math.round(
                    t.centerX(pin.location())
            );

            int y = (int) Math.round(
                    t.centerY(pin.location())
            );

            Color color =
                    connected ? GREEN : RED;

            int opacity =
                    !state.selectedBit.isEmpty()

                    && !highlighted

                    ? 80 : 240;

            g.setColor(
                    alpha(color, opacity)
            );

            g.fillOval(
                    x - size / 2,
                    y - size / 2,
                    size,
                    size
            );
        }

        g.setStroke(
                new BasicStroke(1.0f)
        );

        g.setColor(BORDER);

        g.draw(die);

        String footer =
                "119 gates | 4 metal layers | "
                + "82 relocated gates";

        if (selected

                && state.heat != HeatMode.OFF) {

            footer =
                    heatLabel(state.heat)

                    + " | visible-layer max: "

                    + heatMaximum;
        }

        text(
                g,
                footer,
                16,
                height - 15,
                11,
                MUTED,
                false
        );
    }

    // ==================================================
    // CONVERGENCE AND PERFORMANCE CHARTS
    // ==================================================

    private static void drawCharts(
            Graphics2D g,
            int width,
            int height,
            Data data
    ) {

        quality(g);

        g.setColor(PANEL);

        g.fillRoundRect(
                2, 2,
                width - 4,
                height - 4,
                12, 12
        );

        int leftWidth =
                width / 2;

        // ==============================================
        // LEFT: NEGOTIATION CONVERGENCE
        // ==============================================

        text(
                g,
                "Negotiation convergence",
                16, 22,
                15, TEXT, true
        );

        int x0 = 44;

        int y0 = 40;

        int chartWidth =
                Math.max(10, leftWidth - 62);

        int chartHeight =
                Math.max(10, height - 100);

        double minimum = 35.0;

        double maximum = 65.0;

        for (Candidate candidate :
                data.candidates()) {

            double seed =
                    candidate.recovered()
                    * 100.0 / 245.0;

            minimum = Math.min(
                    minimum,
                    Math.floor(seed / 5) * 5
            );

            maximum = Math.max(
                    maximum,
                    Math.ceil(
                            candidate.connectivity()
                            / 5
                    ) * 5
            );
        }

        for (int i = 0;
                i <= 6;
                i++) {

            int y =
                    y0 + i * chartHeight / 6;

            double label =
                    maximum

                    - i * (maximum - minimum) / 6.0;

            g.setColor(BORDER);

            g.drawLine(
                    x0, y,
                    x0 + chartWidth, y
            );

            text(
                    g,
                    String.format(
                            Locale.US,
                            "%.0f%%",
                            label
                    ),
                    8, y + 4,
                    10, MUTED, false
            );
        }

        for (int i = 0;
                i <= 6;
                i++) {

            int x =
                    x0 + i * chartWidth / 6;

            text(
                    g,
                    i == 0
                            ? "Seed"
                            : String.valueOf(i),
                    x - 9,
                    y0 + chartHeight + 17,
                    10, MUTED, false
            );
        }

        for (int i = 0;
                i < data.candidates()
                        .size();
                i++) {

            Candidate candidate =
                    data.candidates().get(i);

            Color color =
                    CANDIDATE_COLORS[
                            i % CANDIDATE_COLORS.length
                    ];

            double previousPercent =
                    candidate.recovered()
                    * 100.0 / 245.0;

            int previousX = x0;

            int previousY =
                    y0 + chartHeight

                    - (int) Math.round(
                            (previousPercent - minimum)
                            / (maximum - minimum)
                            * chartHeight
                    );

            List<Round> rounds =
                    data.rounds()
                            .stream()

                            .filter(round ->
                                    round.candidate()
                                            .equals(
                                                    candidate.name()
                                            )
                            )

                            .sorted(
                                    Comparator.comparingInt(
                                            Round::number
                                    )
                            )

                            .toList();

            g.setColor(color);

            g.setStroke(
                    new BasicStroke(2.1f)
            );

            g.fillOval(
                    previousX - 3,
                    previousY - 3,
                    6, 6
            );

            for (Round round : rounds) {

                double percent =
                        round.bestConnected()
                        * 100.0 / 245.0;

                int x =
                        x0 + round.number()
                        * chartWidth / 6;

                int y =
                        y0 + chartHeight

                        - (int) Math.round(
                                (percent - minimum)
                                / (maximum - minimum)
                                * chartHeight
                        );

                g.drawLine(
                        previousX,
                        previousY,
                        x, y
                );

                g.fillOval(
                        x - 3, y - 3,
                        6, 6
                );

                previousX = x;

                previousY = y;
            }

            text(
                    g,
                    shortName(candidate.name()),
                    20 + i * (leftWidth - 25) / 3,
                    height - 12,
                    11,
                    color,
                    true
            );
        }

        // ==============================================
        // RIGHT: CANDIDATE STAGE PERFORMANCE
        // ==============================================

        int rightX =
                leftWidth + 18;

        text(
                g,
                "Routing stage comparison",
                rightX, 22,
                15, TEXT, true
        );

        int baseY =
                y0 + chartHeight;

        int available =
                width - rightX - 20;

        int groupWidth =
                Math.max(
                        1,
                        available
                        / data.candidates().size()
                );

        int barWidth =
                Math.max(
                        5,
                        Math.min(
                                34,
                                (groupWidth - 22) / 3
                        )
                );

        Color[] stageColors = {

                LAYER_COLORS[0],

                LAYER_COLORS[2],

                GREEN
        };

        g.setColor(BORDER);

        g.drawLine(
                rightX,
                baseY,
                width - 15,
                baseY
        );

        for (int i = 0;
                i < data.candidates()
                        .size();
                i++) {

            Candidate candidate =
                    data.candidates().get(i);

            double[] values = {

                    candidate.standard()
                            * 100.0 / 245.0,

                    candidate.recovered()
                            * 100.0 / 245.0,

                    candidate.connectivity()
            };

            int startX =
                    rightX + i * groupWidth

                    + (groupWidth
                        - 3 * barWidth - 8) / 2;

            for (int j = 0;
                    j < 3;
                    j++) {

                int barHeight =
                        (int) Math.round(
                                values[j] / 100.0
                                * chartHeight
                        );

                int x =
                        startX
                        + j * (barWidth + 4);

                g.setColor(stageColors[j]);

                g.fillRoundRect(
                        x,
                        baseY - barHeight,
                        barWidth,
                        barHeight,
                        5, 5
                );

                text(
                        g,
                        String.format(
                                Locale.US,
                                "%.1f",
                                values[j]
                        ),
                        x - 2,
                        baseY - barHeight - 5,
                        10, TEXT, true
                );
            }

            text(
                    g,
                    shortName(candidate.name()),
                    startX,
                    baseY + 17,
                    11, MUTED, true
            );
        }

        text(
                g,
                "Standard",
                rightX,
                height - 12,
                11,
                stageColors[0],
                true
        );

        text(
                g,
                "Recovered",
                rightX + available / 3,
                height - 12,
                11,
                stageColors[1],
                true
        );

        text(
                g,
                "Negotiated",
                rightX + 2 * available / 3,
                height - 12,
                11,
                stageColors[2],
                true
        );
    }

    // ==================================================
    // INTERACTIVE ROUTE HIT TEST
    // ==================================================

    private static String findNetAt(
            int mouseX,
            int mouseY,
            int width,
            int height,
            Data data,
            LayoutData layout,
            ViewState state
    ) {

        ViewTransform t =
                transform(
                        width,
                        height,
                        data
                );

        String best = null;

        double bestDistance = 6.0;

        for (Pin pin : layout.pins()) {

            if (!state.visible(
                    pin.location().layer()
            )) {

                continue;
            }

            double distance =
                    Math.hypot(
                            mouseX
                            - t.centerX(pin.location()),
                            mouseY
                            - t.centerY(pin.location())
                    );

            if (distance < bestDistance) {

                bestDistance = distance;

                best = pin.bit();
            }
        }

        if (!state.showRoutes) {

            return best;
        }

        for (RoutePath path :
                layout.paths()) {

            List<Node> points =
                    path.points();

            for (int i = 1;
                    i < points.size();
                    i++) {

                Node a = points.get(i - 1);

                Node b = points.get(i);

                if (!state.visible(a.layer())

                        || !state.visible(b.layer())) {

                    continue;
                }

                double distance =
                        Line2D.ptSegDist(
                                t.centerX(a),
                                t.centerY(a),
                                t.centerX(b),
                                t.centerY(b),
                                mouseX,
                                mouseY
                        );

                if (distance < bestDistance) {

                    bestDistance = distance;

                    best = path.key().bit();
                }
            }
        }

        return best;
    }

    // ==================================================
    // INTERACTIVE DASHBOARD WINDOW
    // ==================================================

    private static final class Dashboard
            extends JFrame {

        private static final long serialVersionUID = 1L;

        private final Data data;

        private final ViewState state =
                new ViewState();

        private final LayoutPanel controlPanel;

        private final LayoutPanel selectedPanel;

        private final JComboBox<NetChoice> netSelector;

        private final JLabel selectionStatus =
                new JLabel(
                        "All electrical nets"
                );

        Dashboard(Data data) {

            super(
                    "SiliconRoute V15 - "
                    + "Placement Optimization Dashboard"
            );

            this.data = data;

            setDefaultCloseOperation(
                    JFrame.DISPOSE_ON_CLOSE
            );

            getContentPane()
                    .setBackground(BACKGROUND);

            setLayout(
                    new BorderLayout(8, 8)
            );

            // Header.

            JPanel header =
                    new JPanel() {

                private static final long
                        serialVersionUID = 1L;

                @Override
                protected void paintComponent(
                        Graphics graphics
                ) {

                    super.paintComponent(graphics);

                    Graphics2D g =
                            (Graphics2D) graphics.create();

                    drawHeader(
                            g,
                            getWidth(),
                            getHeight(),
                            data
                    );

                    g.dispose();
                }
            };

            header.setPreferredSize(
                    new Dimension(1200, 122)
            );

            // Net selector.

            List<NetChoice> choices =
                    new ArrayList<>();

            choices.add(
                    new NetChoice(
                            "",
                            "All electrical nets"
                    )
            );

            Map<String, String> names =
                    new TreeMap<>();

            for (SinkRecord sink :
                    data.sinks()) {

                names.putIfAbsent(
                        sink.bit(),
                        sink.net()
                );
            }

            for (var entry : names.entrySet()) {

                choices.add(
                        new NetChoice(
                                entry.getKey(),
                                entry.getValue()
                                + " | "
                                + entry.getKey()
                        )
                );
            }

            netSelector =
                    new JComboBox<>(
                            choices.toArray(
                                    NetChoice[]::new
                            )
                    );

            netSelector.setPreferredSize(
                    new Dimension(260, 29)
            );

            controlPanel =
                    new LayoutPanel(
                            data.control(),
                            false
                    );

            selectedPanel =
                    new LayoutPanel(
                            data.selected(),
                            true
                    );

            netSelector.addActionListener(
                    event -> {

                        NetChoice choice =
                                (NetChoice) netSelector
                                        .getSelectedItem();

                        if (choice != null) {

                            state.selectedBit =
                                    choice.bit();

                            updateSelectionStatus();

                            refresh();
                        }
                    }
            );

            // ==========================================
            // FIRST TOOLBAR
            // ==========================================

            JPanel controls =
                    new JPanel(
                            new FlowLayout(
                                    FlowLayout.LEFT,
                                    10, 4
                            )
                    );

            controls.setBackground(PANEL);

            JLabel netLabel =
                    new JLabel("Net:");

            netLabel.setForeground(TEXT);

            controls.add(netLabel);

            controls.add(netSelector);

            controls.add(
                    toggle(
                            "Gates",
                            true,
                            selected -> {

                                state.showGates =
                                        selected;

                                refresh();
                            }
                    )
            );

            controls.add(
                    toggle(
                            "Routes",
                            true,
                            selected -> {

                                state.showRoutes =
                                        selected;

                                refresh();
                            }
                    )
            );

            controls.add(
                    toggle(
                            "Pins",
                            false,
                            selected -> {

                                state.showPins =
                                        selected;

                                refresh();
                            }
                    )
            );

            controls.add(
                    toggle(
                            "Moved gates",
                            true,
                            selected -> {

                                state.showMoved =
                                        selected;

                                refresh();
                            }
                    )
            );

            // ==========================================
            // SECOND TOOLBAR
            // ==========================================

            JPanel layers =
                    new JPanel(
                            new FlowLayout(
                                    FlowLayout.LEFT,
                                    10, 4
                            )
                    );

            layers.setBackground(PANEL);

            for (int i = 0;
                    i < data.layers();
                    i++) {

                final int layer = i;

                JCheckBox box =
                        toggle(
                                "M" + (i + 1),
                                true,
                                selected -> {

                                    state.layers[layer] =
                                            selected;

                                    refresh();
                                }
                        );

                box.setForeground(
                        LAYER_COLORS[i]
                );

                layers.add(box);
            }

            JLabel heatLabel =
                    new JLabel("Heatmap:");

            heatLabel.setForeground(TEXT);

            layers.add(heatLabel);

            JComboBox<HeatMode> heatSelector =
                    new JComboBox<>(
                            HeatMode.values()
                    );

            heatSelector.setSelectedItem(
                    state.heat
            );

            heatSelector.addActionListener(
                    event -> {

                        state.heat =
                                (HeatMode) heatSelector
                                        .getSelectedItem();

                        refresh();
                    }
            );

            layers.add(heatSelector);

            JButton export =
                    new JButton(
                            "Export PNG"
                    );

            export.addActionListener(
                    event -> exportPng()
            );

            layers.add(export);

            selectionStatus.setForeground(MUTED);

            JPanel statusPanel =
                    new JPanel(
                            new FlowLayout(
                                    FlowLayout.LEFT
                            )
                    );

            statusPanel.setBackground(PANEL);

            statusPanel.add(selectionStatus);

            JPanel toolbar =
                    new JPanel();

            toolbar.setLayout(
                    new BoxLayout(
                            toolbar,
                            BoxLayout.Y_AXIS
                    )
            );

            toolbar.add(controls);

            toolbar.add(layers);

            toolbar.add(statusPanel);

            JPanel top =
                    new JPanel(
                            new BorderLayout()
                    );

            top.add(
                    header,
                    BorderLayout.NORTH
            );

            top.add(
                    toolbar,
                    BorderLayout.CENTER
            );

            add(top, BorderLayout.NORTH);

            // ==========================================
            // SIDE-BY-SIDE LAYOUTS
            // ==========================================

            JPanel layouts =
                    new JPanel(
                            new GridLayout(
                                    1, 2, 8, 0
                            )
                    );

            layouts.setBackground(BACKGROUND);

            layouts.add(controlPanel);

            layouts.add(selectedPanel);

            // ==========================================
            // CONVERGENCE CHARTS
            // ==========================================

            JPanel charts =
                    new JPanel() {

                private static final long
                        serialVersionUID = 1L;

                @Override
                protected void paintComponent(
                        Graphics graphics
                ) {

                    super.paintComponent(graphics);

                    Graphics2D g =
                            (Graphics2D) graphics.create();

                    drawCharts(
                            g,
                            getWidth(),
                            getHeight(),
                            data
                    );

                    g.dispose();
                }
            };

            charts.setBackground(BACKGROUND);

            charts.setMinimumSize(
                    new Dimension(700, 200)
            );

            charts.setPreferredSize(
                    new Dimension(1200, 240)
            );

            JSplitPane split =
                    new JSplitPane(
                            JSplitPane.VERTICAL_SPLIT,
                            layouts,
                            charts
                    );

            split.setResizeWeight(0.72);

            split.setDividerSize(7);

            split.setBorder(null);

            add(
                    split,
                    BorderLayout.CENTER
            );

            JLabel footer =
                    new JLabel(
                            "Zero shorts | "
                            + "Zero integrity errors | "
                            + "Routing incomplete | "
                            + "Abstract layout units"
                    );

            footer.setForeground(MUTED);

            footer.setBorder(
                    BorderFactory.createEmptyBorder(
                            2, 12, 8, 2
                    )
            );

            add(
                    footer,
                    BorderLayout.SOUTH
            );

            Dimension screen =
                    Toolkit.getDefaultToolkit()
                            .getScreenSize();

            setMinimumSize(
                    new Dimension(960, 690)
            );

            setSize(
                    Math.min(
                            1440,
                            screen.width - 40
                    ),

                    Math.min(
                            1000,
                            screen.height - 70
                    )
            );

            setLocationRelativeTo(null);

            SwingUtilities.invokeLater(
                    () -> split.setDividerLocation(0.68)
            );
        }

        // ==============================================
        // CHECKBOX CREATION
        // ==============================================

        private JCheckBox toggle(
                String name,
                boolean selected,
                java.util.function.Consumer<Boolean> action
        ) {

            JCheckBox checkbox =
                    new JCheckBox(
                            name,
                            selected
                    );

            checkbox.setOpaque(false);

            checkbox.setForeground(TEXT);

            checkbox.addActionListener(
                    event ->
                            action.accept(
                                    checkbox.isSelected()
                            )
            );

            return checkbox;
        }

        private void refresh() {

            controlPanel.repaint();

            selectedPanel.repaint();
        }

        // ==============================================
        // INTERACTIVE NET SELECTION
        // ==============================================

        private void selectNet(
                String bit
        ) {

            for (int i = 0;
                    i < netSelector.getItemCount();
                    i++) {

                if (netSelector.getItemAt(i)
                        .bit().equals(bit)) {

                    netSelector.setSelectedIndex(i);

                    return;
                }
            }
        }

        private void updateSelectionStatus() {

            if (state.selectedBit.isEmpty()) {

                selectionStatus.setText(
                        "All 130 electrical nets | "
                        + "Click a wire to highlight its net"
                );

                return;
            }

            int total = 0;

            int before = 0;

            int after = 0;

            String name =
                    state.selectedBit;

            for (SinkRecord sink :
                    data.sinks()) {

                if (!sink.bit().equals(
                        state.selectedBit
                )) {

                    continue;
                }

                name = sink.net();

                total++;

                if (sink.control()) {

                    before++;
                }

                if (sink.selected()) {

                    after++;
                }
            }

            selectionStatus.setText(
                    name

                    + " | Control sinks "

                    + before + "/" + total

                    + " | Selected sinks "

                    + after + "/" + total
            );
        }

        // ==============================================
        // ACTUAL 2400 x 1800 PNG EXPORT
        // ==============================================

        private void exportPng() {

            try {

                Files.createDirectories(
                        OUTPUT_DIRECTORY
                );

                BufferedImage image =
                        new BufferedImage(
                                2400,
                                1800,
                                BufferedImage.TYPE_INT_RGB
                        );

                Graphics2D g =
                        image.createGraphics();

                quality(g);

                g.scale(2.0, 2.0);

                g.setColor(BACKGROUND);

                g.fillRect(
                        0, 0,
                        1200, 900
                );

                drawHeader(
                        g,
                        1200,
                        122,
                        data
                );

                Graphics2D left =
                        (Graphics2D) g.create(
                                12, 132,
                                584, 510
                        );

                drawLayout(
                        left,
                        584,
                        510,
                        data,
                        data.control(),
                        state,
                        false
                );

                left.dispose();

                Graphics2D right =
                        (Graphics2D) g.create(
                                604, 132,
                                584, 510
                        );

                drawLayout(
                        right,
                        584,
                        510,
                        data,
                        data.selected(),
                        state,
                        true
                );

                right.dispose();

                Graphics2D charts =
                        (Graphics2D) g.create(
                                12, 650,
                                1176, 210
                        );

                drawCharts(
                        charts,
                        1176,
                        210,
                        data
                );

                charts.dispose();

                for (int i = 0;
                        i < 4;
                        i++) {

                    int x =
                            18 + i * 60;

                    text(
                            g,
                            "M" + (i + 1)

                            + (state.layers[i]
                                    ? " ON"
                                    : " OFF"),

                            x, 877,
                            10,
                            LAYER_COLORS[i],
                            true
                    );
                }

                text(
                        g,
                        "HPWL -23.65% | "
                        + "82 moved gates | "
                        + "Zero shorts | "
                        + "Routing incomplete",
                        275, 877,
                        11, MUTED, false
                );

                text(
                        g,
                        "Highlighted net: "

                        + (state.selectedBit.isEmpty()
                                ? "All nets"
                                : state.selectedBit),

                        18, 891,
                        10, MUTED, false
                );

                g.dispose();

                Path file =
                        OUTPUT_DIRECTORY.resolve(
                                "alu_placement_optimization_dashboard.png"
                        );

                if (!ImageIO.write(
                        image,
                        "png",
                        file.toFile()
                )) {

                    throw new IOException(
                            "PNG writer unavailable"
                    );
                }

                BufferedImage verified =
                        ImageIO.read(
                                file.toFile()
                        );

                if (verified == null

                        || verified.getWidth() != 2400

                        || verified.getHeight() != 1800) {

                    throw new IOException(
                            "PNG verification failed"
                    );
                }

                System.out.println(
                        "PNG EXPORT VERIFIED: "
                        + "2400 x 1800 pixels"
                );

                System.out.println(
                        "EXPORTED: "
                        + file
                );

                JOptionPane.showMessageDialog(
                        this,
                        "PNG exported successfully.\n"
                        + "Resolution: 2400 x 1800\n\n"
                        + file
                );

            } catch (Exception exception) {

                JOptionPane.showMessageDialog(
                        this,
                        exception.getMessage(),
                        "PNG export failed",
                        JOptionPane.ERROR_MESSAGE
                );
            }
        }

        // ==============================================
        // INTERACTIVE PHYSICAL LAYOUT PANEL
        // ==============================================

        private final class LayoutPanel
                extends JPanel {

            private static final long
                    serialVersionUID = 1L;

            private final LayoutData layout;

            private final boolean selected;

            LayoutPanel(
                    LayoutData layout,
                    boolean selected
            ) {

                this.layout = layout;

                this.selected = selected;

                setBackground(BACKGROUND);

                setPreferredSize(
                        new Dimension(600, 440)
                );

                setToolTipText("");

                addMouseListener(
                        new MouseAdapter() {

                    @Override
                    public void mouseClicked(
                            MouseEvent event
                    ) {

                        String bit =
                                findNetAt(
                                        event.getX(),
                                        event.getY(),
                                        getWidth(),
                                        getHeight(),
                                        data,
                                        layout,
                                        state
                                );

                        if (bit != null) {

                            selectNet(bit);
                        }
                    }
                });
            }

            @Override
            protected void paintComponent(
                    Graphics graphics
            ) {

                super.paintComponent(graphics);

                Graphics2D g =
                        (Graphics2D) graphics.create();

                drawLayout(
                        g,
                        getWidth(),
                        getHeight(),
                        data,
                        layout,
                        state,
                        selected
                );

                g.dispose();
            }

            @Override
            public String getToolTipText(
                    MouseEvent event
            ) {

                String bit =
                        findNetAt(
                                event.getX(),
                                event.getY(),
                                getWidth(),
                                getHeight(),
                                data,
                                layout,
                                state
                        );

                if (bit != null) {

                    for (SinkRecord sink :
                            data.sinks()) {

                        if (sink.bit().equals(bit)) {

                            return "Net: "
                                    + sink.net()
                                    + " | "
                                    + bit;
                        }
                    }
                }

                ViewTransform t =
                        transform(
                                getWidth(),
                                getHeight(),
                                data
                        );

                double x =
                        (event.getX() - t.x())
                        / t.scale();

                double y =
                        (event.getY() - t.y())
                        / t.scale();

                for (Gate gate :
                        layout.gates()) {

                    if (x >= gate.x()

                            && x < gate.x()
                                    + gate.width()

                            && y >= gate.y()

                            && y < gate.y()
                                    + gate.height()) {

                        return gate.name()

                                + " | Type: "
                                + gate.type()

                                + " | Row: "
                                + gate.row()

                                + " | Position: ("
                                + gate.x()
                                + ", "
                                + gate.y()
                                + ")";
                    }
                }

                return null;
            }
        }
    }

    // ==================================================
    // MAIN METHOD
    // ==================================================

    public static void main(
            String[] args
    ) throws Exception {

        Locale.setDefault(Locale.US);

        passedTests = 0;

        System.out.println(
                "=========================================="
        );

        System.out.println(
                "SILICONROUTE V15 - "
                + "PLACEMENT OPTIMIZATION VISUALIZER"
        );

        System.out.println(
                "DAY 16 - STEP 7"
        );

        System.out.println(
                "=========================================="
        );

        Data data =
                loadData();

        System.out.println(
                "\n=========================================="
        );

        System.out.println(
                "ALL " + passedTests
                + " VISUALIZATION DATA TESTS PASSED!"
        );

        System.out.println(
                "=========================================="
        );

        System.out.println(
                "MODULE: alu_4bit"
        );

        System.out.println(
                "PHYSICAL GATES: "
                + data.selected().gates().size()
        );

        System.out.println(
                "PHYSICAL PINS: "
                + data.selected().pins().size()
        );

        System.out.println(
                "ELECTRICAL NETS: 130"
        );

        System.out.println(
                "METAL LAYERS: "
                + data.layers()
        );

        System.out.println(
                "CONTROL CONNECTIVITY: "
                + percentage(
                        data.control()
                                .metrics()
                                .connectivity()
                )
        );

        System.out.println(
                "OPTIMIZED CONNECTIVITY: "
                + percentage(
                        data.selected()
                                .metrics()
                                .connectivity()
                )
        );

        System.out.println(
                "CONNECTED SINKS: "
                + data.selected()
                        .audit()
                        .connectedPins()
                        .size()
        );

        System.out.println(
                "FULLY ROUTED NETS: "
                + data.selected()
                        .audit()
                        .completeNets()
        );

        System.out.println(
                "REPOSITIONED GATES: "
                + data.movedGates().size()
        );

        System.out.println(
                "RESOURCE RECORDS: "
                + data.resources().size()
        );

        System.out.println(
                "SHORT CIRCUITS: 0"
        );

        System.out.println(
                "INTEGRITY ERRORS: 0"
        );

        System.out.println(
                "ACTUAL 55.9184% ALU REFERENCE: MATCHED"
        );

        System.out.println(
                "INTERACTIVE PLACEMENT VIEW: READY"
        );

        System.out.println(
                "MULTILAYER ROUTING: READY"
        );

        System.out.println(
                "CONGESTION HEATMAP: READY"
        );

        System.out.println(
                "CONVERGENCE CHARTS: READY"
        );

        System.out.println(
                "NET HIGHLIGHTING: READY"
        );

        System.out.println(
                "PNG EXPORT: READY - 2400 x 1800"
        );

        SwingUtilities.invokeLater(
                () -> {

                    Dashboard dashboard =
                            new Dashboard(data);

                    dashboard.setVisible(true);

                    System.out.println(
                            "\nPLACEMENT OPTIMIZATION "
                            + "VISUALIZER LAUNCHED!"
                    );

                    System.out.println(
                            "DAY 16 STEP 7 READY "
                            + "FOR GUI VERIFICATION!"
                    );

                    System.out.println(
                            "NEXT: PlacementOptimizationTest.java"
                    );
                }
        );
    }
}