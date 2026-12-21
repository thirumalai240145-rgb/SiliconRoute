package com.siliconroute.optimization;

import java.awt.*;
import java.awt.event.*;
import java.awt.geom.Line2D;
import java.awt.image.BufferedImage;

import java.io.IOException;

import java.nio.file.Files;
import java.nio.file.Path;

import java.util.*;
import java.util.List;
import java.util.function.Consumer;

import javax.imageio.ImageIO;
import javax.swing.*;
import javax.swing.border.EmptyBorder;

public final class OptimizationVisualizer {

    public static final String VERSION = "V14";

    private static final Path EDA_DIRECTORY = Path.of(

            System.getProperty("user.home"),

            "Documents",

            "SiliconRoute_EDA"
    );

    private static final Path ADAPTIVE_DIRECTORY =

            EDA_DIRECTORY.resolve("adaptive_reports");

    private static final Path NEGOTIATED_DIRECTORY =

            EDA_DIRECTORY.resolve("negotiated_reports");

    private static final Path EXPORT_DIRECTORY =

            EDA_DIRECTORY.resolve("optimization_visuals");

    private static final Color BACKGROUND =

            new Color(240, 244, 249);

    private static final Color NAVY =

            new Color(15, 23, 42);

    private static final Color GREEN =

            new Color(5, 145, 105);

    private static final Color BLUE =

            new Color(37, 99, 235);

    private static final Color MUTED =

            new Color(100, 116, 139);

    private static final Color[] LAYER_COLORS = {

            new Color(83, 159, 255),

            new Color(255, 175, 65),

            new Color(45, 212, 170),

            new Color(205, 130, 255),

            new Color(248, 113, 113),

            new Color(34, 211, 238)
    };

    private static int passedTests;

    // ==========================================
    // PHYSICAL DATA MODELS
    // ==========================================

    private record Position(

            int x,

            int y,

            int layer

    ) {
    }

    private record Segment(

            String bit,

            String netName,

            Position from,

            Position to

    ) {

        boolean isVia() {

            return from.layer() != to.layer();
        }
    }

    private record PathKey(

            String bit,

            int pathIndex

    ) {
    }

    private record EdgeKey(

            String bit,

            Position first,

            Position second

    ) {
    }

    private record RouteAudit(

            long wireLength,

            long vias,

            int shortCircuits

    ) {
    }

    private record NetStatistics(

            String bit,

            String name,

            int before,

            int after,

            int protectedConnected,

            int beforeFailed,

            int afterFailed,

            long beforeWire,

            long afterWire,

            long beforeVias,

            long afterVias

    ) {
    }

    private record Resource(

            int historicalCost,

            int observations,

            int peakDemand,

            int finalDemand

    ) {
    }

    private record FailedSink(

            String bit,

            String name,

            Position position

    ) {
    }

    private record Round(

            int number,

            String strategy,

            int softConnected,

            int globalConnected,

            int protectedConnected,

            int bestConnected,

            int overusedNodes,

            int excessDemand

    ) {
    }

    private record NetChoice(

            String bit,

            String name

    ) {

        @Override
        public String toString() {

            if (bit.isEmpty()) {

                return "All electrical nets";
            }

            return name + " | " + bit;
        }
    }

    private record XY(int x, int y) {
    }

    // ==========================================
    // HEATMAP MODES
    // ==========================================

    private enum HeatMode {

        HISTORICAL_COST("Historical resource cost"),

        OVERUSE_OBSERVATIONS("Recurring congestion"),

        PEAK_DEMAND("Peak resource demand"),

        FINAL_DEMAND("Final temporary demand");

        private final String label;

        HeatMode(String label) {

            this.label = label;
        }

        int value(Resource resource) {

            return switch (this) {

                case HISTORICAL_COST ->

                        resource.historicalCost();

                case OVERUSE_OBSERVATIONS ->

                        resource.observations();

                case PEAK_DEMAND ->

                        resource.peakDemand();

                case FINAL_DEMAND ->

                        resource.finalDemand();
            };
        }

        @Override
        public String toString() {

            return label;
        }
    }

    // ==========================================
    // COMPLETE DASHBOARD DATA
    // ==========================================

    private record Data(

            String module,

            int layers,

            int totalNets,

            int totalSinks,

            int beforeConnected,

            int afterConnected,

            int beforeComplete,

            int afterComplete,

            int shorts,

            int integrityErrors,

            long beforeWire,

            long afterWire,

            long beforeVias,

            long afterVias,

            String selectedStrategy,

            String validation,

            List<Segment> beforeRoutes,

            List<Segment> afterRoutes,

            Map<String, NetStatistics> nets,

            Map<Position, Resource> resources,

            List<FailedSink> failedSinks,

            List<Round> rounds,

            int maximumX,

            int maximumY

    ) {

        double beforePercentage() {

            return beforeConnected * 100.0 / totalSinks;
        }

        double afterPercentage() {

            return afterConnected * 100.0 / totalSinks;
        }

        int recovered() {

            return afterConnected - beforeConnected;
        }

        double gain() {

            return afterPercentage() - beforePercentage();
        }
    }

    // ==========================================
    // SHARED INTERACTIVE VIEW STATE
    // ==========================================

    private static final class ViewState {

        final boolean[] visibleLayers;

        String selectedBit = "";

        boolean showHeatmap = true;

        boolean showFailedSinks = false;

        HeatMode heatMode = HeatMode.HISTORICAL_COST;

        ViewState(int layers) {

            visibleLayers = new boolean[layers];

            Arrays.fill(visibleLayers, true);
        }

        boolean visible(int layer) {

            return layer >= 0

                    && layer < visibleLayers.length

                    && visibleLayers[layer];
        }
    }

    // ==========================================
    // ROBUST CSV READER
    // ==========================================

    private static List<Map<String, String>> readCSV(Path file)

            throws IOException {

        String input = Files.readString(file);

        List<List<String>> rows = new ArrayList<>();

        List<String> row = new ArrayList<>();

        StringBuilder field = new StringBuilder();

        boolean quoted = false;

        for (int i = 0; i < input.length(); i++) {

            char c = input.charAt(i);

            if (c == '"') {

                if (quoted

                        && i + 1 < input.length()

                        && input.charAt(i + 1) == '"') {

                    field.append('"');

                    i++;

                } else {

                    quoted = !quoted;
                }

            } else if (c == ',' && !quoted) {

                row.add(field.toString());

                field.setLength(0);

            } else if ((c == '\n' || c == '\r') && !quoted) {

                if (c == '\r'

                        && i + 1 < input.length()

                        && input.charAt(i + 1) == '\n') {

                    i++;
                }

                row.add(field.toString());

                field.setLength(0);

                if (!(row.size() == 1

                        && row.get(0).isBlank())) {

                    rows.add(List.copyOf(row));
                }

                row.clear();

            } else {

                field.append(c);
            }
        }

        if (quoted) {

            throw new IOException(

                    "Unterminated CSV quotation: " + file
            );
        }

        if (!row.isEmpty() || field.length() > 0) {

            row.add(field.toString());

            rows.add(List.copyOf(row));
        }

        if (rows.isEmpty()) {

            throw new IOException(

                    "Empty CSV report: " + file
            );
        }

        List<String> headers = rows.get(0);

        List<Map<String, String>> result =

                new ArrayList<>();

        for (int i = 1; i < rows.size(); i++) {

            List<String> values = rows.get(i);

            if (values.size() != headers.size()) {

                throw new IOException(

                        "CSV column mismatch: "

                        + file.getFileName()

                        + " row " + (i + 1)
                );
            }

            Map<String, String> record =

                    new LinkedHashMap<>();

            for (int j = 0; j < headers.size(); j++) {

                record.put(

                        headers.get(j).trim(),

                        values.get(j)
                );
            }

            result.add(Collections.unmodifiableMap(record));
        }

        return List.copyOf(result);
    }

    // ==========================================
    // SUMMARY REPORT READER
    // ==========================================

    private static Map<String, String> readSummary(Path file)

            throws IOException {

        Map<String, String> result =

                new LinkedHashMap<>();

        for (String line : Files.readAllLines(file)) {

            int colon = line.indexOf(':');

            if (colon > 0) {

                result.put(

                        line.substring(0, colon).trim(),

                        line.substring(colon + 1).trim()
                );
            }
        }

        return result;
    }

    private static String required(

            Map<String, String> row,

            String name) {

        String value = row.get(name);

        if (value == null) {

            throw new IllegalArgumentException(

                    "Missing report field: " + name
            );
        }

        return value;
    }

    private static int number(

            Map<String, String> row,

            String name) {

        return Integer.parseInt(

                required(row, name).trim()
        );
    }

    private static long longNumber(

            Map<String, String> row,

            String name) {

        return Long.parseLong(

                required(row, name).trim()
        );
    }

    private static Position position(

            Map<String, String> row) {

        return new Position(

                number(row, "X"),

                number(row, "Y"),

                number(row, "Layer")
        );
    }

    // ==========================================
    // ROUTING CSV RECONSTRUCTION
    // ==========================================

    private static List<Segment> readRoutes(Path file)

            throws IOException {

        Map<PathKey, TreeMap<Integer, Position>> paths =

                new LinkedHashMap<>();

        Map<String, String> names = new HashMap<>();

        for (Map<String, String> row : readCSV(file)) {

            String bit = required(row, "Electrical_Net");

            String name = required(row, "Net_Name");

            int pathIndex = number(row, "Path_Index");

            int pointIndex = number(row, "Point_Index");

            names.put(bit, name);

            PathKey key = new PathKey(bit, pathIndex);

            TreeMap<Integer, Position> points =

                    paths.computeIfAbsent(

                            key,

                            ignored -> new TreeMap<>()
                    );

            if (points.put(pointIndex, position(row)) != null) {

                throw new IOException(

                        "Duplicate route point: " + file
                );
            }
        }

        List<Segment> segments = new ArrayList<>();

        for (var entry : paths.entrySet()) {

            String bit = entry.getKey().bit();

            Position previous = null;

            int expectedIndex = 0;

            for (var point : entry.getValue().entrySet()) {

                if (point.getKey() != expectedIndex++) {

                    throw new IOException(

                            "Missing point in route path"
                    );
                }

                if (previous != null) {

                    segments.add(

                            new Segment(

                                    bit,

                                    names.get(bit),

                                    previous,

                                    point.getValue()
                            )
                    );
                }

                previous = point.getValue();
            }

            if (entry.getValue().size() == 1) {

                segments.add(

                        new Segment(

                                bit,

                                names.get(bit),

                                previous,

                                previous
                        )
                );
            }
        }

        return List.copyOf(segments);
    }

    // ==========================================
    // INDEPENDENT EXPORTED ROUTE AUDIT
    // ==========================================

    private static int comparePositions(

            Position a,

            Position b) {

        int value = Integer.compare(

                a.layer(),

                b.layer()
        );

        if (value != 0) {
            return value;
        }

        value = Integer.compare(a.x(), b.x());

        if (value != 0) {
            return value;
        }

        return Integer.compare(a.y(), b.y());
    }

    private static void validatePosition(

            Position point,

            int layers) {

        if (point.x() < 0

                || point.y() < 0

                || point.layer() < 0

                || point.layer() >= layers) {

            throw new IllegalArgumentException(

                    "Invalid exported grid position: " + point
            );
        }
    }

    private static RouteAudit auditRoutes(

            List<Segment> routes,

            int layers) {

        Set<EdgeKey> edges = new HashSet<>();

        Map<Position, String> owners = new HashMap<>();

        Set<Position> shorted = new HashSet<>();

        for (Segment route : routes) {

            Position a = route.from();

            Position b = route.to();

            validatePosition(a, layers);

            validatePosition(b, layers);

            for (Position point : List.of(a, b)) {

                String previous = owners.putIfAbsent(

                        point,

                        route.bit()
                );

                if (previous != null

                        && !previous.equals(route.bit())) {

                    shorted.add(point);
                }
            }

            int distance =

                    Math.abs(a.x() - b.x())

                    + Math.abs(a.y() - b.y())

                    + Math.abs(a.layer() - b.layer());

            if (distance == 0) {

                continue;
            }

            if (distance != 1) {

                throw new IllegalArgumentException(

                        "Non-adjacent exported route step"
                );
            }

            boolean ordered =

                    comparePositions(a, b) <= 0;

            edges.add(

                    new EdgeKey(

                            route.bit(),

                            ordered ? a : b,

                            ordered ? b : a
                    )
            );
        }

        long vias = edges.stream()

                .filter(edge ->

                        edge.first().layer()

                                != edge.second().layer()
                )

                .count();

        return new RouteAudit(

                edges.size() - vias,

                vias,

                shorted.size()
        );
    }

    // ==========================================
    // VERIFICATION HELPERS
    // ==========================================

    private static void check(

            String name,

            boolean condition) {

        if (!condition) {

            throw new IllegalStateException(

                    "VERIFICATION FAILED: " + name
            );
        }

        passedTests++;

        System.out.printf(

                "TEST %02d PASSED | %s%n",

                passedTests,

                name
        );
    }

    private static String format(double value) {

        return String.format(

                Locale.US,

                "%.4f",

                value
        );
    }

    private static Color layerColor(int layer) {

        return LAYER_COLORS[layer % LAYER_COLORS.length];
    }

    private static String html(String value) {

        return value

                .replace("&", "&amp;")

                .replace("<", "&lt;")

                .replace(">", "&gt;");
    }

    // ==========================================
    // LOAD ACTUAL ALU OPTIMIZATION DATA
    // ==========================================

    private static Data loadData() throws IOException {

        Map<String, String> adaptive = readSummary(

                ADAPTIVE_DIRECTORY.resolve(

                        "alu_adaptive_summary.txt"
                )
        );

        Map<String, String> negotiated = readSummary(

                NEGOTIATED_DIRECTORY.resolve(

                        "alu_negotiated_summary.txt"
                )
        );

        String module = required(negotiated, "Module");

        int layers = number(negotiated, "Metal layers");

        int totalNets = number(negotiated, "Electrical nets");

        int totalSinks = number(negotiated, "Total sinks");

        int beforeConnected =

                number(negotiated, "Initial connected sinks");

        int afterConnected =

                number(negotiated, "Final connected sinks");

        int beforeComplete =

                number(negotiated, "Initial complete nets");

        int afterComplete =

                number(negotiated, "Final complete nets");

        long beforeWire =

                longNumber(negotiated, "Initial wire length");

        long afterWire =

                longNumber(negotiated, "Final wire length");

        long beforeVias =

                longNumber(negotiated, "Initial vias");

        long afterVias =

                longNumber(negotiated, "Final vias");

        check(

                "Adaptive and negotiated module match",

                module.equals(required(adaptive, "Module"))
        );

        check(

                "Previous adaptive routing reference matches",

                beforeConnected

                    == number(adaptive, "Final connected sinks")

                && beforeWire

                    == longNumber(adaptive, "Final wire length")

                && beforeVias

                    == longNumber(adaptive, "Final vias")
        );

        check(

                "Metal-layer configuration matches",

                layers > 0

                    && layers == number(adaptive, "Metal layers")
        );

        check(

                "Valid sink and net statistics",

                totalSinks > 0

                    && totalNets > 0

                    && beforeConnected >= 0

                    && afterConnected >= beforeConnected

                    && afterConnected <= totalSinks
        );

        List<Segment> before = readRoutes(

                ADAPTIVE_DIRECTORY.resolve(

                        "alu_adaptive_final_routes.csv"
                )
        );

        List<Segment> after = readRoutes(

                NEGOTIATED_DIRECTORY.resolve(

                        "alu_negotiated_final_routes.csv"
                )
        );

        RouteAudit beforeAudit = auditRoutes(before, layers);

        RouteAudit afterAudit = auditRoutes(after, layers);

        check(

                "Before routing CSV verified",

                !before.isEmpty()

                    && beforeAudit.wireLength() == beforeWire

                    && beforeAudit.vias() == beforeVias

                    && beforeAudit.shortCircuits() == 0
        );

        check(

                "After routing CSV verified",

                !after.isEmpty()

                    && afterAudit.wireLength() == afterWire

                    && afterAudit.vias() == afterVias

                    && afterAudit.shortCircuits() == 0
        );

        Map<String, NetStatistics> nets =

                new LinkedHashMap<>();

        for (var row : readCSV(

                NEGOTIATED_DIRECTORY.resolve(

                        "alu_negotiated_net_comparison.csv"

                ))) {

            NetStatistics stat = new NetStatistics(

                    required(row, "Electrical_Net"),

                    required(row, "Net_Name"),

                    number(row, "Initial_Connected"),

                    number(row, "Global_Final_Connected"),

                    number(row, "Protected_Connected"),

                    number(row, "Initial_Failed"),

                    number(row, "Final_Failed"),

                    longNumber(row, "Initial_Wire_Length"),

                    longNumber(row, "Final_Wire_Length"),

                    longNumber(row, "Initial_Vias"),

                    longNumber(row, "Final_Vias")
            );

            if (nets.put(stat.bit(), stat) != null) {

                throw new IOException(

                        "Duplicate electrical net in report"
                );
            }
        }

        check(

                "All electrical net records loaded",

                nets.size() == totalNets
        );

        check(

                "Initial sink connectivity accounting",

                nets.values().stream()

                        .mapToInt(NetStatistics::before)

                        .sum() == beforeConnected
        );

        check(

                "Final sink connectivity accounting",

                nets.values().stream()

                        .mapToInt(NetStatistics::after)

                        .sum() == afterConnected
        );

        check(

                "Every routed electrical net recognized",

                before.stream()

                        .allMatch(s -> nets.containsKey(s.bit()))

                    && after.stream()

                        .allMatch(s -> nets.containsKey(s.bit()))
        );

        Map<Position, Resource> resources =

                new HashMap<>();

        for (var row : readCSV(

                NEGOTIATED_DIRECTORY.resolve(

                        "alu_negotiated_resource_history.csv"

                ))) {

            Position point = position(row);

            validatePosition(point, layers);

            resources.put(

                    point,

                    new Resource(

                            number(row, "Historical_Cost"),

                            number(row, "Overuse_Observations"),

                            number(row, "Peak_Demand"),

                            number(row, "Final_Temporary_Demand")
                    )
            );
        }

        check(

                "Actual congestion resource data loaded",

                !resources.isEmpty()
        );

        List<FailedSink> failedSinks = new ArrayList<>();

        for (var row : readCSV(

                NEGOTIATED_DIRECTORY.resolve(

                        "alu_negotiated_failed_sinks.csv"

                ))) {

            Position point = position(row);

            validatePosition(point, layers);

            failedSinks.add(

                    new FailedSink(

                            required(row, "Electrical_Net"),

                            required(row, "Net_Name"),

                            point
                    )
            );
        }

        check(

                "Failed sink report accounting verified",

                failedSinks.size()

                        == totalSinks - afterConnected
        );

        List<Round> rounds = new ArrayList<>();

        for (var row : readCSV(

                NEGOTIATED_DIRECTORY.resolve(

                        "alu_negotiated_convergence.csv"

                ))) {

            rounds.add(

                    new Round(

                            number(row, "Round"),

                            required(row, "Ordering"),

                            number(row, "Soft_Connected"),

                            number(row, "Global_Legal_Connected"),

                            number(row, "Protected_Connected"),

                            number(row, "Best_Connected"),

                            number(row, "Overused_Nodes"),

                            number(row, "Excess_Demand")
                    )
            );
        }

        rounds.sort(Comparator.comparingInt(Round::number));

        check(

                "Negotiation convergence records loaded",

                !rounds.isEmpty()

                    && rounds.get(rounds.size() - 1)

                            .bestConnected() == afterConnected
        );

        int previousBest = beforeConnected;

        boolean monotonic = true;

        for (Round round : rounds) {

            if (round.bestConnected() < previousBest) {

                monotonic = false;
            }

            previousBest = round.bestConnected();
        }

        check(

                "Best connectivity convergence verified",

                monotonic
        );

        int shorts = number(negotiated, "Short circuits");

        int integrity = number(negotiated, "Integrity errors");

        check(

                "Final routing integrity verified",

                shorts == 0

                    && integrity == 0

                    && required(

                            negotiated,

                            "Independent validation"

                    ).equals("PASSED")
        );

        int maximumX = 1;

        int maximumY = 1;

        List<Position> allPoints = new ArrayList<>();

        for (Segment segment : before) {

            allPoints.add(segment.from());

            allPoints.add(segment.to());
        }

        for (Segment segment : after) {

            allPoints.add(segment.from());

            allPoints.add(segment.to());
        }

        allPoints.addAll(resources.keySet());

        for (FailedSink sink : failedSinks) {

            allPoints.add(sink.position());
        }

        for (Position point : allPoints) {

            maximumX = Math.max(maximumX, point.x());

            maximumY = Math.max(maximumY, point.y());
        }

        return new Data(

                module,

                layers,

                totalNets,

                totalSinks,

                beforeConnected,

                afterConnected,

                beforeComplete,

                afterComplete,

                shorts,

                integrity,

                beforeWire,

                afterWire,

                beforeVias,

                afterVias,

                required(negotiated, "Selected strategy"),

                required(negotiated, "Independent validation"),

                before,

                after,

                Collections.unmodifiableMap(nets),

                Map.copyOf(resources),

                List.copyOf(failedSinks),

                List.copyOf(rounds),

                maximumX,

                maximumY
        );
    }

    // ==========================================
    // ROUTING PLOT GEOMETRY
    // ==========================================

    private record Geometry(

            double originX,

            double originY,

            double scale

    ) {

        double x(int coordinate) {

            return originX + coordinate * scale;
        }

        double y(int coordinate) {

            return originY + coordinate * scale;
        }
    }

    // ==========================================
    // INTERACTIVE MULTILAYER ROUTING CANVAS
    // ==========================================

    private static final class RoutingCanvas extends JPanel {

        private static final long serialVersionUID = 1L;

        private final Data data;

        private final ViewState state;

        private final boolean after;

        private final List<Segment> routes;

        RoutingCanvas(

                Data data,

                ViewState state,

                boolean after,

                Consumer<String> selection) {

            this.data = data;

            this.state = state;

            this.after = after;

            this.routes = after

                    ? data.afterRoutes()

                    : data.beforeRoutes();

            setBackground(NAVY);

            setPreferredSize(new Dimension(550, 350));

            setToolTipText("");

            setCursor(

                    Cursor.getPredefinedCursor(

                            Cursor.CROSSHAIR_CURSOR
                    )
            );

            if (selection != null) {

                addMouseListener(

                        new MouseAdapter() {

                            @Override
                            public void mouseClicked(MouseEvent e) {

                                Segment found = nearest(

                                        e.getX(),

                                        e.getY()
                                );

                                selection.accept(

                                        found == null

                                                ? ""

                                                : found.bit()
                                );
                            }
                        }
                );
            }
        }

        private Geometry geometry() {

            double scale = Math.max(

                    0.1,

                    Math.min(

                            (getWidth() - 80.0)

                                    / data.maximumX(),

                            (getHeight() - 105.0)

                                    / data.maximumY()
                    )
            );

            double width = data.maximumX() * scale;

            double height = data.maximumY() * scale;

            return new Geometry(

                    (getWidth() - width) / 2.0,

                    48 + (getHeight() - 105 - height) / 2.0,

                    scale
            );
        }

        private boolean visible(Segment segment) {

            return state.visible(segment.from().layer())

                    || state.visible(segment.to().layer());
        }

        private Segment nearest(double x, double y) {

            Geometry geometry = geometry();

            Segment result = null;

            double nearest = 8.0;

            for (Segment segment : routes) {

                if (!visible(segment)) {
                    continue;
                }

                double distance = Line2D.ptSegDist(

                        geometry.x(segment.from().x()),

                        geometry.y(segment.from().y()),

                        geometry.x(segment.to().x()),

                        geometry.y(segment.to().y()),

                        x,

                        y
                );

                if (distance < nearest) {

                    nearest = distance;

                    result = segment;
                }
            }

            return result;
        }

        @Override
        public String getToolTipText(MouseEvent event) {

            Segment segment = nearest(

                    event.getX(),

                    event.getY()
            );

            if (segment == null) {

                return null;
            }

            NetStatistics net = data.nets().get(segment.bit());

            String detail = net == null

                    ? ""

                    : "<br>Connected sinks: "

                        + net.before()

                        + " → "

                        + net.after();

            return "<html>"

                    + html(segment.netName())

                    + "<br>Electrical net: "

                    + html(segment.bit())

                    + "<br>Layer: M"

                    + (segment.from().layer() + 1)

                    + (segment.isVia()

                            ? " → M" + (segment.to().layer() + 1)

                            : "")

                    + detail

                    + "</html>";
        }

        private void drawGrid(

                Graphics2D g,

                Geometry geometry) {

            int x0 = (int) geometry.x(0);

            int y0 = (int) geometry.y(0);

            int x1 = (int) geometry.x(data.maximumX());

            int y1 = (int) geometry.y(data.maximumY());

            g.setStroke(new BasicStroke(1));

            g.setFont(

                    new Font(Font.MONOSPACED, Font.PLAIN, 10)
            );

            for (int x = 0;

                    x <= data.maximumX();

                    x += 5) {

                int px = (int) geometry.x(x);

                g.setColor(new Color(44, 58, 79));

                g.drawLine(px, y0, px, y1);

                if (x % 10 == 0) {

                    g.setColor(new Color(148, 163, 184));

                    g.drawString(

                            String.valueOf(x),

                            px - 5,

                            y0 - 5
                    );
                }
            }

            for (int y = 0;

                    y <= data.maximumY();

                    y += 5) {

                int py = (int) geometry.y(y);

                g.setColor(new Color(44, 58, 79));

                g.drawLine(x0, py, x1, py);

                if (y % 10 == 0) {

                    g.setColor(new Color(148, 163, 184));

                    g.drawString(

                            String.valueOf(y),

                            x0 - 24,

                            py + 4
                    );
                }
            }

            g.setColor(new Color(100, 116, 139));

            g.drawRect(x0, y0, x1 - x0, y1 - y0);
        }

        private int drawHeatmap(

                Graphics2D g,

                Geometry geometry) {

            if (!after || !state.showHeatmap) {

                return 0;
            }

            Map<XY, Integer> projection = new HashMap<>();

            int maximum = 0;

            for (var entry : data.resources().entrySet()) {

                Position point = entry.getKey();

                if (!state.visible(point.layer())) {

                    continue;
                }

                int value = state.heatMode.value(

                        entry.getValue()
                );

                if (value <= 0) {

                    continue;
                }

                projection.merge(

                        new XY(point.x(), point.y()),

                        value,

                        Math::max
                );

                maximum = Math.max(maximum, value);
            }

            if (maximum == 0) {

                return 0;
            }

            int size = Math.max(

                    2,

                    (int) Math.round(geometry.scale())
            );

            for (var entry : projection.entrySet()) {

                double fraction =

                        entry.getValue() / (double) maximum;

                int red = 255;

                int green = (int) (205 * (1 - fraction));

                int alpha = (int) (45 + 150 * fraction);

                g.setColor(

                        new Color(red, green, 45, alpha)
                );

                int x = (int) geometry.x(entry.getKey().x());

                int y = (int) geometry.y(entry.getKey().y());

                g.fillRect(

                        x - size / 2,

                        y - size / 2,

                        size,

                        size
                );
            }

            return maximum;
        }

        private void drawSegment(

                Graphics2D g,

                Geometry geometry,

                Segment segment,

                boolean selected) {

            if (!visible(segment)) {

                return;
            }

            Position a = segment.from();

            Position b = segment.to();

            int x1 = (int) Math.round(geometry.x(a.x()));

            int y1 = (int) Math.round(geometry.y(a.y()));

            int x2 = (int) Math.round(geometry.x(b.x()));

            int y2 = (int) Math.round(geometry.y(b.y()));

            Color color = selected

                    ? new Color(255, 232, 100)

                    : layerColor(

                            state.visible(a.layer())

                                    ? a.layer()

                                    : b.layer()
                    );

            int alpha = !state.selectedBit.isEmpty()

                    && !selected

                    ? 45

                    : 225;

            g.setColor(

                    new Color(

                            color.getRed(),

                            color.getGreen(),

                            color.getBlue(),

                            alpha
                    )
            );

            g.setStroke(

                    new BasicStroke(

                            selected ? 3.4f : 1.5f,

                            BasicStroke.CAP_ROUND,

                            BasicStroke.JOIN_ROUND
                    )
            );

            if (segment.isVia()) {

                int size = selected ? 8 : 4;

                g.fillOval(

                        x1 - size / 2,

                        y1 - size / 2,

                        size,

                        size
                );

            } else if (x1 == x2 && y1 == y2) {

                g.fillOval(x1 - 2, y1 - 2, 4, 4);

            } else {

                g.drawLine(x1, y1, x2, y2);
            }
        }

        private void drawFailedSinks(

                Graphics2D g,

                Geometry geometry) {

            if (!after || !state.showFailedSinks) {

                return;
            }

            g.setColor(new Color(255, 100, 115));

            g.setStroke(new BasicStroke(1.3f));

            for (FailedSink sink : data.failedSinks()) {

                Position point = sink.position();

                if (!state.visible(point.layer())) {

                    continue;
                }

                if (!state.selectedBit.isEmpty()

                        && !state.selectedBit.equals(sink.bit())) {

                    continue;
                }

                int x = (int) geometry.x(point.x());

                int y = (int) geometry.y(point.y());

                g.drawOval(x - 4, y - 4, 8, 8);
            }
        }

        @Override
        protected void paintComponent(Graphics original) {

            super.paintComponent(original);

            Graphics2D g = (Graphics2D) original.create();

            try {

                g.setRenderingHint(

                        RenderingHints.KEY_ANTIALIASING,

                        RenderingHints.VALUE_ANTIALIAS_ON
                );

                Geometry geometry = geometry();

                g.setFont(

                        new Font(Font.SANS_SERIF, Font.BOLD, 15)
                );

                g.setColor(Color.WHITE);

                String title = after

                        ? "AFTER — NEGOTIATED ROUTING"

                        : "BEFORE — ADAPTIVE ROUTING";

                g.drawString(title, 16, 22);

                g.setColor(new Color(148, 163, 184));

                g.setFont(

                        new Font(Font.SANS_SERIF, Font.PLAIN, 11)
                );

                String subtitle = after

                        ? data.afterConnected()

                            + "/" + data.totalSinks()

                            + " sinks | Wire: " + data.afterWire()

                            + " | Vias: " + data.afterVias()

                        : data.beforeConnected()

                            + "/" + data.totalSinks()

                            + " sinks | Wire: " + data.beforeWire()

                            + " | Vias: " + data.beforeVias();

                g.drawString(subtitle, 16, 38);

                drawGrid(g, geometry);

                Shape previousClip = g.getClip();

                int plotX = (int) geometry.x(0) - 5;

                int plotY = (int) geometry.y(0) - 5;

                int plotWidth =

                        (int) (data.maximumX() * geometry.scale())

                        + 10;

                int plotHeight =

                        (int) (data.maximumY() * geometry.scale())

                        + 10;

                g.clipRect(

                        plotX,

                        plotY,

                        plotWidth,

                        plotHeight
                );

                int maximumHeat = drawHeatmap(g, geometry);

                for (Segment segment : routes) {

                    if (state.selectedBit.isEmpty()

                            || !state.selectedBit.equals(

                                    segment.bit())) {

                        drawSegment(

                                g,

                                geometry,

                                segment,

                                false
                        );
                    }
                }

                if (!state.selectedBit.isEmpty()) {

                    for (Segment segment : routes) {

                        if (state.selectedBit.equals(segment.bit())) {

                            drawSegment(

                                    g,

                                    geometry,

                                    segment,

                                    true
                            );
                        }
                    }
                }

                drawFailedSinks(g, geometry);

                g.setClip(previousClip);

                int legendX = 16;

                int legendY = getHeight() - 28;

                for (int layer = 0;

                        layer < data.layers();

                        layer++) {

                    g.setColor(

                            state.visible(layer)

                                ? layerColor(layer)

                                : new Color(80, 90, 105)
                    );

                    g.fillRoundRect(

                            legendX,

                            legendY - 9,

                            13,

                            9,

                            3,

                            3
                    );

                    g.setColor(Color.LIGHT_GRAY);

                    g.drawString(

                            "M" + (layer + 1),

                            legendX + 17,

                            legendY
                    );

                    legendX += 49;
                }

                g.setColor(Color.LIGHT_GRAY);

                if (after && state.showHeatmap) {

                    g.drawString(

                            state.heatMode

                            + " | Visible-layer max: "

                            + maximumHeat,

                            16,

                            getHeight() - 11
                    );

                } else {

                    g.drawString(

                            "Click a wire to highlight its electrical net",

                            16,

                            getHeight() - 11
                    );
                }

            } finally {

                g.dispose();
            }
        }
    }

    // ==========================================
    // CONVERGENCE CHART SERIES
    // ==========================================

    private record Series(

            String name,

            Color color,

            double[] values

    ) {
    }

    // ==========================================
    // PROFESSIONAL LINE CHART
    // ==========================================

    private static final class ConvergenceChart extends JPanel {

        private static final long serialVersionUID = 1L;

        private final String title;

        private final List<Round> rounds;

        private final List<Series> series;

        private final double maximum;

        ConvergenceChart(

                String title,

                List<Round> rounds,

                List<Series> series,

                double maximum) {

            this.title = title;

            this.rounds = rounds;

            this.series = series;

            this.maximum = Math.max(1, maximum);

            setBackground(Color.WHITE);

            setPreferredSize(new Dimension(550, 220));
        }

        @Override
        protected void paintComponent(Graphics original) {

            super.paintComponent(original);

            Graphics2D g = (Graphics2D) original.create();

            try {

                g.setRenderingHint(

                        RenderingHints.KEY_ANTIALIASING,

                        RenderingHints.VALUE_ANTIALIAS_ON
                );

                int left = 48;

                int right = getWidth() - 24;

                int top = 39;

                int bottom = getHeight() - 61;

                if (bottom <= top || right <= left) {

                    return;
                }

                g.setFont(

                        new Font(Font.SANS_SERIF, Font.BOLD, 14)
                );

                g.setColor(NAVY);

                g.drawString(title, 15, 22);

                g.setFont(

                        new Font(Font.SANS_SERIF, Font.PLAIN, 11)
                );

                for (int i = 0; i <= 4; i++) {

                    int y = bottom

                            - (bottom - top) * i / 4;

                    g.setColor(new Color(226, 232, 240));

                    g.drawLine(left, y, right, y);

                    g.setColor(MUTED);

                    g.drawString(

                            String.valueOf(

                                    Math.round(maximum * i / 4)
                            ),

                            7,

                            y + 4
                    );
                }

                int count = rounds.size();

                for (int i = 0; i < count; i++) {

                    int x = count == 1

                            ? (left + right) / 2

                            : left + (right - left) * i / (count - 1);

                    g.setColor(MUTED);

                    g.drawString(

                            "R" + rounds.get(i).number(),

                            x - 7,

                            bottom + 15
                    );
                }

                for (Series line : series) {

                    g.setColor(line.color());

                    g.setStroke(

                            new BasicStroke(

                                    2.3f,

                                    BasicStroke.CAP_ROUND,

                                    BasicStroke.JOIN_ROUND
                            )
                    );

                    int previousX = 0;

                    int previousY = 0;

                    for (int i = 0; i < count; i++) {

                        int x = count == 1

                                ? (left + right) / 2

                                : left + (right - left)

                                        * i / (count - 1);

                        int y = bottom

                                - (int) (

                                        line.values()[i]

                                        / maximum

                                        * (bottom - top)
                                );

                        if (i > 0) {

                            g.drawLine(

                                    previousX,

                                    previousY,

                                    x,

                                    y
                            );
                        }

                        g.fillOval(x - 3, y - 3, 6, 6);

                        previousX = x;

                        previousY = y;
                    }
                }

                int legendX = 16;

                int legendY = getHeight() - 24;

                for (Series line : series) {

                    g.setColor(line.color());

                    g.setStroke(new BasicStroke(3));

                    g.drawLine(

                            legendX,

                            legendY - 4,

                            legendX + 14,

                            legendY - 4
                    );

                    g.setColor(NAVY);

                    g.drawString(

                            line.name(),

                            legendX + 20,

                            legendY
                    );

                    legendX +=

                            28

                            + g.getFontMetrics()

                                    .stringWidth(line.name());
                }

            } finally {

                g.dispose();
            }
        }
    }

    // ==========================================
    // DASHBOARD CARD COMPONENTS
    // ==========================================

    private static JPanel metricCard(

            String label,

            String value,

            String description,

            Color valueColor) {

        JPanel panel = new JPanel();

        panel.setBackground(Color.WHITE);

        panel.setBorder(new EmptyBorder(10, 12, 10, 12));

        panel.setLayout(

                new BoxLayout(panel, BoxLayout.Y_AXIS)
        );

        JLabel name = new JLabel(label);

        name.setForeground(MUTED);

        name.setFont(

                new Font(Font.SANS_SERIF, Font.PLAIN, 12)
        );

        JLabel main = new JLabel(value);

        main.setForeground(valueColor);

        main.setFont(

                new Font(Font.SANS_SERIF, Font.BOLD, 21)
        );

        JLabel detail = new JLabel(description);

        detail.setForeground(MUTED);

        detail.setFont(

                new Font(Font.SANS_SERIF, Font.PLAIN, 11)
        );

        panel.add(name);

        panel.add(Box.createVerticalStrut(4));

        panel.add(main);

        panel.add(Box.createVerticalStrut(4));

        panel.add(detail);

        return panel;
    }

    // ==========================================
    // COMPLETE VISUAL OPTIMIZATION DASHBOARD
    // ==========================================

    private static final class Dashboard extends JPanel {

        private static final long serialVersionUID = 1L;

        private final Data data;

        private final ViewState state;

        private final RoutingCanvas beforeCanvas;

        private final RoutingCanvas afterCanvas;

        private final JLabel details = new JLabel();

        Dashboard(

                Data data,

                ViewState state,

                Consumer<String> selection) {

            this.data = data;

            this.state = state;

            setLayout(new BorderLayout(10, 10));

            setBackground(BACKGROUND);

            setBorder(new EmptyBorder(12, 12, 12, 12));

            JPanel header = new JPanel(

                    new BorderLayout(0, 10)
            );

            header.setOpaque(false);

            JPanel heading = new JPanel();

            heading.setOpaque(false);

            heading.setLayout(

                    new BoxLayout(heading, BoxLayout.Y_AXIS)
            );

            JLabel title = new JLabel(

                    "SiliconRoute | Routing Optimization Studio"
            );

            title.setForeground(NAVY);

            title.setFont(

                    new Font(Font.SANS_SERIF, Font.BOLD, 25)
            );

            JLabel subtitle = new JLabel(

                    "V14 • " + data.module()

                    + " • " + data.layers() + " metal layers"

                    + " • " + data.totalNets() + " electrical nets"

                    + " • " + data.totalSinks() + " sink endpoints"
            );

            subtitle.setForeground(MUTED);

            subtitle.setFont(

                    new Font(Font.SANS_SERIF, Font.PLAIN, 13)
            );

            heading.add(title);

            heading.add(Box.createVerticalStrut(3));

            heading.add(subtitle);

            header.add(heading, BorderLayout.NORTH);

            JPanel metrics = new JPanel(

                    new GridLayout(1, 5, 8, 0)
            );

            metrics.setOpaque(false);

            metrics.add(metricCard(

                    "BEFORE CONNECTIVITY",

                    format(data.beforePercentage()) + "%",

                    data.beforeConnected() + " connected sinks",

                    BLUE
            ));

            metrics.add(metricCard(

                    "AFTER CONNECTIVITY",

                    format(data.afterPercentage()) + "%",

                    data.afterConnected() + " connected sinks",

                    GREEN
            ));

            metrics.add(metricCard(

                    "NET IMPROVEMENT",

                    "+" + data.recovered() + " sinks",

                    "+" + format(data.gain()) + " percentage points",

                    GREEN
            ));

            metrics.add(metricCard(

                    "FULLY ROUTED NETS",

                    data.beforeComplete()

                        + " → " + data.afterComplete(),

                    (data.totalNets() - data.afterComplete())

                        + " nets still open",

                    NAVY
            ));

            metrics.add(metricCard(

                    "ROUTING INTEGRITY",

                    data.shorts() + " / " + data.integrityErrors(),

                    "Shorts / integrity errors",

                    GREEN
            ));

            header.add(metrics, BorderLayout.CENTER);

            add(header, BorderLayout.NORTH);

            beforeCanvas = new RoutingCanvas(

                    data,

                    state,

                    false,

                    selection
            );

            afterCanvas = new RoutingCanvas(

                    data,

                    state,

                    true,

                    selection
            );

            JPanel maps = new JPanel(

                    new GridLayout(1, 2, 10, 0)
            );

            maps.setOpaque(false);

            maps.add(beforeCanvas);

            maps.add(afterCanvas);

            JPanel charts = createCharts();

            JPanel central = new JPanel(

                    new BorderLayout(0, 10)
            );

            central.setOpaque(false);

            central.add(maps, BorderLayout.CENTER);

            central.add(charts, BorderLayout.SOUTH);

            add(central, BorderLayout.CENTER);

            details.setOpaque(true);

            details.setBackground(Color.WHITE);

            details.setForeground(NAVY);

            details.setBorder(new EmptyBorder(10, 12, 10, 12));

            details.setFont(

                    new Font(Font.SANS_SERIF, Font.PLAIN, 13)
            );

            details.setPreferredSize(new Dimension(0, 62));

            add(details, BorderLayout.SOUTH);

            refresh();
        }

        private JPanel createCharts() {

            double[] global = data.rounds().stream()

                    .mapToDouble(Round::globalConnected)

                    .toArray();

            double[] best = data.rounds().stream()

                    .mapToDouble(Round::bestConnected)

                    .toArray();

            double[] protectedValues = data.rounds().stream()

                    .mapToDouble(Round::protectedConnected)

                    .toArray();

            double[] overuse = data.rounds().stream()

                    .mapToDouble(Round::overusedNodes)

                    .toArray();

            double[] excess = data.rounds().stream()

                    .mapToDouble(Round::excessDemand)

                    .toArray();

            double legalMaximum = Math.max(

                    data.afterConnected(),

                    Arrays.stream(global).max().orElse(1)
            );

            legalMaximum = Math.max(

                    legalMaximum,

                    Arrays.stream(protectedValues).max().orElse(1)
            );

            double congestionMaximum = Math.max(

                    Arrays.stream(overuse).max().orElse(1),

                    Arrays.stream(excess).max().orElse(1)
            );

            ConvergenceChart connectivity =

                    new ConvergenceChart(

                            "Legal sink connectivity by round",

                            data.rounds(),

                            List.of(

                                    new Series(

                                            "Global trial",

                                            BLUE,

                                            global
                                    ),

                                    new Series(

                                            "Best legal",

                                            GREEN,

                                            best
                                    ),

                                    new Series(

                                            "Protected",

                                            new Color(217, 119, 6),

                                            protectedValues
                                    )
                            ),

                            Math.ceil(legalMaximum / 20.0) * 20
                    );

            ConvergenceChart congestion =

                    new ConvergenceChart(

                            "Temporary routing congestion",

                            data.rounds(),

                            List.of(

                                    new Series(

                                            "Overused nodes",

                                            new Color(220, 38, 38),

                                            overuse
                                    ),

                                    new Series(

                                            "Excess demand",

                                            new Color(124, 58, 237),

                                            excess
                                    )
                            ),

                            Math.ceil(

                                    congestionMaximum / 500.0

                            ) * 500
                    );

            JPanel charts = new JPanel(

                    new GridLayout(1, 2, 10, 0)
            );

            charts.setOpaque(false);

            charts.setPreferredSize(new Dimension(0, 220));

            charts.add(connectivity);

            charts.add(congestion);

            return charts;
        }

        void refresh() {

            NetStatistics selected =

                    data.nets().get(state.selectedBit);

            if (selected == null) {

                details.setText(

                        "<html><b>Selected strategy:</b> "

                        + html(data.selectedStrategy())

                        + " &nbsp; | &nbsp; <b>Validation:</b> "

                        + html(data.validation())

                        + " &nbsp; | &nbsp; <b>Remaining sinks:</b> "

                        + (data.totalSinks() - data.afterConnected())

                        + "<br>Select any electrical net to inspect "

                        + "its before-and-after routing statistics."

                        + "</html>"
                );

            } else {

                int gain = selected.after() - selected.before();

                String signedGain =

                        gain >= 0 ? "+" + gain : String.valueOf(gain);

                details.setText(

                        "<html><b>Selected net:</b> "

                        + html(selected.name())

                        + " &nbsp; | &nbsp; "

                        + html(selected.bit())

                        + " &nbsp; | &nbsp; <b>Connected:</b> "

                        + selected.before()

                        + " → "

                        + selected.after()

                        + " (" + signedGain + ")"

                        + " &nbsp; | &nbsp; <b>Failed:</b> "

                        + selected.beforeFailed()

                        + " → "

                        + selected.afterFailed()

                        + "<br><b>Wire length:</b> "

                        + selected.beforeWire()

                        + " → "

                        + selected.afterWire()

                        + " &nbsp; | &nbsp; <b>Vias:</b> "

                        + selected.beforeVias()

                        + " → "

                        + selected.afterVias()

                        + " &nbsp; | &nbsp; <b>Protected sinks:</b> "

                        + selected.protectedConnected()

                        + "</html>"
                );
            }

            beforeCanvas.repaint();

            afterCanvas.repaint();

            details.repaint();
        }
    }

    // ==========================================
    // 2400 x 1800 PNG EXPORT
    // ==========================================

    private static void layoutRecursively(Container container) {

        container.doLayout();

        for (Component component : container.getComponents()) {

            if (component instanceof Container child) {

                layoutRecursively(child);
            }
        }
    }

    private static Path exportPNG(

            Data data,

            ViewState state) throws IOException {

        Files.createDirectories(EXPORT_DIRECTORY);

        Path output = EXPORT_DIRECTORY.resolve(

                "alu_optimization_dashboard.png"
        );

        Dashboard exportDashboard =

                new Dashboard(data, state, null);

        // Logical layout: 1200 x 900.
        // Export at twice the resolution.

        exportDashboard.setSize(1200, 900);

        layoutRecursively(exportDashboard);

        BufferedImage image = new BufferedImage(

                2400,

                1800,

                BufferedImage.TYPE_INT_RGB
        );

        Graphics2D g = image.createGraphics();

        try {

            g.setColor(BACKGROUND);

            g.fillRect(0, 0, 2400, 1800);

            g.setRenderingHint(

                    RenderingHints.KEY_ANTIALIASING,

                    RenderingHints.VALUE_ANTIALIAS_ON
            );

            g.setRenderingHint(

                    RenderingHints.KEY_TEXT_ANTIALIASING,

                    RenderingHints.VALUE_TEXT_ANTIALIAS_ON
            );

            g.scale(2.0, 2.0);

            exportDashboard.printAll(g);

        } finally {

            g.dispose();
        }

        if (!ImageIO.write(image, "png", output.toFile())) {

            throw new IOException("PNG writer unavailable");
        }

        BufferedImage verification =

                ImageIO.read(output.toFile());

        if (verification == null

                || verification.getWidth() != 2400

                || verification.getHeight() != 1800) {

            throw new IOException(

                    "PNG resolution verification failed"
            );
        }

        System.out.println(

                "PNG EXPORT VERIFIED: 2400 x 1800 pixels"
        );

        System.out.println(

                "EXPORTED: " + output
        );

        return output;
    }

    // ==========================================
    // APPLICATION WINDOW
    // ==========================================

    private static void launch(Data data) {

        JFrame frame = new JFrame(

                "SiliconRoute V14 — Optimization Visualizer"
        );

        frame.setDefaultCloseOperation(

                JFrame.DISPOSE_ON_CLOSE
        );

        frame.setLayout(new BorderLayout());

        ViewState state = new ViewState(data.layers());

        List<NetChoice> choices = new ArrayList<>();

        choices.add(

                new NetChoice("", "All electrical nets")
        );

        List<NetStatistics> sorted = new ArrayList<>(

                data.nets().values()
        );

        sorted.sort(

                Comparator.comparing(NetStatistics::name)

                        .thenComparing(NetStatistics::bit)
        );

        for (NetStatistics net : sorted) {

            choices.add(

                    new NetChoice(net.bit(), net.name())
            );
        }

        JComboBox<NetChoice> netSelector =

                new JComboBox<>(

                        choices.toArray(new NetChoice[0])
                );

        netSelector.setPreferredSize(

                new Dimension(280, 28)
        );

        Consumer<String> selection = bit -> {

            for (int i = 0;

                    i < netSelector.getItemCount();

                    i++) {

                if (netSelector.getItemAt(i)

                        .bit().equals(bit)) {

                    netSelector.setSelectedIndex(i);

                    break;
                }
            }
        };

        Dashboard dashboard =

                new Dashboard(data, state, selection);

        // ======================================
        // ROW 1: LAYER AND HEATMAP CONTROLS
        // ======================================

        JPanel firstRow = new JPanel(

                new FlowLayout(FlowLayout.LEFT, 10, 5)
        );

        firstRow.add(new JLabel("Metal layers:"));

        List<JCheckBox> layerButtons = new ArrayList<>();

        for (int i = 0; i < data.layers(); i++) {

            final int layer = i;

            JCheckBox check = new JCheckBox(

                    "M" + (i + 1),

                    true
            );

            check.setForeground(

                    layerColor(i).darker()
            );

            check.setFont(

                    new Font(Font.SANS_SERIF, Font.BOLD, 12)
            );

            check.addActionListener(event -> {

                state.visibleLayers[layer] = check.isSelected();

                dashboard.refresh();
            });

            layerButtons.add(check);

            firstRow.add(check);
        }

        JCheckBox heatmap =

                new JCheckBox("Heatmap", true);

        heatmap.addActionListener(event -> {

            state.showHeatmap = heatmap.isSelected();

            dashboard.refresh();
        });

        firstRow.add(heatmap);

        JComboBox<HeatMode> heatMode =

                new JComboBox<>(HeatMode.values());

        heatMode.addActionListener(event -> {

            state.heatMode =

                    (HeatMode) heatMode.getSelectedItem();

            dashboard.refresh();
        });

        firstRow.add(heatMode);

        JCheckBox failed =

                new JCheckBox("Failed sinks", false);

        failed.addActionListener(event -> {

            state.showFailedSinks = failed.isSelected();

            dashboard.refresh();
        });

        firstRow.add(failed);

        // ======================================
        // ROW 2: NET SELECTION AND EXPORT
        // ======================================

        JPanel secondRow = new JPanel(

                new FlowLayout(FlowLayout.LEFT, 10, 5)
        );

        secondRow.add(new JLabel("Electrical net:"));

        netSelector.addActionListener(event -> {

            NetChoice selected =

                    (NetChoice) netSelector.getSelectedItem();

            state.selectedBit = selected == null

                    ? ""

                    : selected.bit();

            dashboard.refresh();
        });

        secondRow.add(netSelector);

        JTextField search = new JTextField(14);

        search.setToolTipText(

                "Enter a net name or electrical signal ID"
        );

        Runnable searchAction = () -> {

            String query = search.getText()

                    .trim()

                    .toLowerCase(Locale.ROOT);

            if (query.isEmpty()) {

                netSelector.setSelectedIndex(0);

                return;
            }

            for (int i = 1;

                    i < netSelector.getItemCount();

                    i++) {

                NetChoice candidate =

                        netSelector.getItemAt(i);

                if (candidate.toString()

                        .toLowerCase(Locale.ROOT)

                        .contains(query)) {

                    netSelector.setSelectedIndex(i);

                    return;
                }
            }

            JOptionPane.showMessageDialog(

                    frame,

                    "No matching electrical net found.",

                    "Net search",

                    JOptionPane.INFORMATION_MESSAGE
            );
        };

        search.addActionListener(event -> searchAction.run());

        JButton find = new JButton("Find net");

        find.addActionListener(event -> searchAction.run());

        secondRow.add(search);

        secondRow.add(find);

        JButton reset = new JButton("Reset view");

        reset.addActionListener(event -> {

            for (int i = 0; i < state.visibleLayers.length; i++) {

                state.visibleLayers[i] = true;

                layerButtons.get(i).setSelected(true);
            }

            state.showHeatmap = true;

            state.showFailedSinks = false;

            state.heatMode = HeatMode.HISTORICAL_COST;

            heatmap.setSelected(true);

            failed.setSelected(false);

            heatMode.setSelectedItem(

                    HeatMode.HISTORICAL_COST
            );

            search.setText("");

            netSelector.setSelectedIndex(0);

            dashboard.refresh();
        });

        secondRow.add(reset);

        JButton export = new JButton("Export PNG");

        export.setFont(

                new Font(Font.SANS_SERIF, Font.BOLD, 12)
        );

        export.addActionListener(event -> {

            try {

                Path file = exportPNG(data, state);

                JOptionPane.showMessageDialog(

                        frame,

                        "PNG exported successfully!\n\n"

                        + "Resolution: 2400 × 1800 pixels\n\n"

                        + file,

                        "Export complete",

                        JOptionPane.INFORMATION_MESSAGE
                );

            } catch (IOException exception) {

                JOptionPane.showMessageDialog(

                        frame,

                        exception.getMessage(),

                        "Export failed",

                        JOptionPane.ERROR_MESSAGE
                );
            }
        });

        secondRow.add(export);

        JPanel controls = new JPanel();

        controls.setLayout(

                new BoxLayout(controls, BoxLayout.Y_AXIS)
        );

        controls.add(firstRow);

        controls.add(secondRow);

        frame.add(controls, BorderLayout.NORTH);

        frame.add(dashboard, BorderLayout.CENTER);

        Rectangle screen = GraphicsEnvironment

                .getLocalGraphicsEnvironment()

                .getMaximumWindowBounds();

        frame.setSize(

                Math.min(1440, screen.width),

                Math.min(960, screen.height)
        );

        frame.setMinimumSize(new Dimension(1000, 680));

        frame.setLocationRelativeTo(null);

        frame.setVisible(true);

        System.out.println(

                "OPTIMIZATION VISUALIZER LAUNCHED"
        );

        System.out.println(

                "INTERACTIVE MULTILAYER VIEW: READY"
        );

        System.out.println(

                "RESOURCE HEATMAP: READY"
        );

        System.out.println(

                "CONVERGENCE CHARTS: READY"
        );

        System.out.println(

                "NET HIGHLIGHTING: READY"
        );

        System.out.println(

                "PNG EXPORT: READY — 2400 x 1800"
        );

        System.out.println(

                "DAY 15 STEP 7 READY FOR GUI VERIFICATION!"
        );

        System.out.println(

                "NEXT: OptimizationTest.java"
        );
    }

    // ==========================================
    // MAIN PROGRAM
    // ==========================================

    public static void main(String[] args) {

        passedTests = 0;

        System.out.println(

                "=========================================="
        );

        System.out.println(

                "SILICONROUTE V14 - OPTIMIZATION VISUALIZER"
        );

        System.out.println("DAY 15 - STEP 7");

        System.out.println(

                "=========================================="
        );

        try {

            Data data = loadData();

            System.out.println(

                    "=========================================="
            );

            System.out.println(

                    "ALL " + passedTests

                        + " VISUALIZATION DATA TESTS PASSED!"
            );

            System.out.println(

                    "=========================================="
            );

            System.out.println(

                    "MODULE: " + data.module()
            );

            System.out.println(

                    "METAL LAYERS: " + data.layers()
            );

            System.out.println(

                    "TOTAL ELECTRICAL NETS: " + data.totalNets()
            );

            System.out.println(

                    "TOTAL SINK ENDPOINTS: " + data.totalSinks()
            );

            System.out.println(

                    "INITIAL CONNECTIVITY: "

                    + format(data.beforePercentage())

                    + "%"
            );

            System.out.println(

                    "OPTIMIZED CONNECTIVITY: "

                    + format(data.afterPercentage())

                    + "%"
            );

            System.out.println(

                    "ADDITIONAL CONNECTED SINKS: "

                    + data.recovered()
            );

            System.out.println(

                    "HISTORICAL RESOURCE RECORDS: "

                    + data.resources().size()
            );

            System.out.println(

                    "CONVERGENCE ROUNDS: " + data.rounds().size()
            );

            System.out.println(

                    "SHORT CIRCUITS: " + data.shorts()
            );

            System.out.println(

                    "INTEGRITY ERRORS: " + data.integrityErrors()
            );

            if (data.beforeConnected() == 99

                    && data.afterConnected() == 113

                    && data.totalSinks() == 245) {

                System.out.println(

                        "ACTUAL 46.1224% ALU REFERENCE: MATCHED"
                );

            } else {

                System.out.println(

                        "DISPLAYING CURRENT MEASURED REPORT VALUES"
                );
            }

            if (args.length > 0

                    && args[0].equals("--verify")) {

                System.out.println(

                        "DATA VERIFICATION COMPLETE"
                );

                return;
            }

            SwingUtilities.invokeLater(

                    () -> launch(data)
            );

        } catch (Exception exception) {

            System.err.println(

                    "VISUALIZER ERROR: "

                    + exception.getMessage()
            );

            exception.printStackTrace();

            SwingUtilities.invokeLater(

                    () -> JOptionPane.showMessageDialog(

                            null,

                            "Unable to load optimization reports.\n\n"

                            + exception.getMessage()

                            + "\n\nComplete Steps 5 and 6 first.",

                            "SiliconRoute Visualizer Error",

                            JOptionPane.ERROR_MESSAGE
                    )
            );
        }
    }
}