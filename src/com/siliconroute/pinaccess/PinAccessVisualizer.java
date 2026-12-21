package com.siliconroute.pinaccess;

import java.awt.*;
import java.awt.event.*;
import java.awt.geom.*;
import java.awt.image.BufferedImage;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;

import java.util.*;
import java.util.List;
import java.util.function.Consumer;

import javax.imageio.ImageIO;
import javax.swing.*;

import com.siliconroute.eda.YosysCell.BitRef;

import com.siliconroute.floorplan.RealGatePlacer.PlacedGate;

import com.siliconroute.realrouting.RoutingNet;
import com.siliconroute.realrouting.RoutingPin;
import com.siliconroute.realrouting.RoutingPin.GridPoint;
import com.siliconroute.realrouting.RoutingPin.PinKey;

import com.siliconroute.pinaccess.AccessAwareNetlistBuilder.AccessNetlist;
import com.siliconroute.pinaccess.AccessAwareNetlistBuilder.Audit;
import com.siliconroute.pinaccess.AccessAwareNetlistBuilder.Edge;
import com.siliconroute.pinaccess.AccessAwareNetlistBuilder.Policy;

public final class PinAccessVisualizer {

    private static final Path EDA = Path.of(
            System.getProperty("user.home"),
            "Documents",
            "SiliconRoute_EDA"
    );

    private static final Path ROUTING =
            EDA.resolve("access_routing_reports");

    private static final Path OPTIMIZATION =
            EDA.resolve("resource_optimization_reports");

    private static final Path VISUALS =
            EDA.resolve("pin_access_visuals");

    private static final int EXPORT_WIDTH = 2400;

    private static final int EXPORT_HEIGHT = 1800;

    private static final int DESIGN_WIDTH = 1600;

    private static final int DESIGN_HEIGHT = 1200;

    private static int passedTests;

    // ==========================================
    // VISUAL THEME
    // ==========================================

    private static final Color BACKGROUND =
            new Color(9, 17, 28);

    private static final Color PANEL =
            new Color(18, 30, 45);

    private static final Color GRID_BACKGROUND =
            new Color(8, 17, 26);

    private static final Color BORDER =
            new Color(40, 58, 76);

    private static final Color TEXT =
            new Color(229, 238, 247);

    private static final Color MUTED =
            new Color(153, 176, 199);

    private static final Color GREEN =
            new Color(45, 212, 159);

    private static final Color RED =
            new Color(246, 102, 115);

    private static final Color AMBER =
            new Color(245, 184, 69);

    private static final Color[] METALS = {

            new Color(44, 190, 238),

            new Color(58, 220, 155),

            new Color(190, 128, 255),

            new Color(255, 190, 65)
    };

    private static final Color[] GATE_COLORS = {

            new Color(72, 125, 156),

            new Color(94, 91, 171),

            new Color(63, 145, 125),

            new Color(169, 120, 66),

            new Color(135, 88, 145),

            new Color(110, 132, 169)
    };

    // ==========================================
    // DATA MODELS
    // ==========================================

    public enum Heatmap {

        NONE,

        WIRE_OCCUPANCY,

        OVER_CELL_OCCUPANCY
    }

    public record RoundData(

            String mode,

            int round,

            String strategy,

            int before,

            int after,

            int transactions,

            int accepted,

            int rejected,

            int cleanup,

            int completeNets,

            long wireLength,

            long vias
    ) {

        public int gain() {

            return after - before;
        }

        public String label() {

            return mode.equals("PROTECTED")

                    ? "P" + round

                    : "A" + round;
        }
    }

    public record Data(

            AccessNetlist access,

            Map<BitRef, List<List<GridPoint>>> beforePaths,

            Map<BitRef, List<List<GridPoint>>> afterPaths,

            Audit before,

            Audit after,

            List<RoundData> rounds,

            Map<String, Long> transactionCounts,

            int protectedConnected,

            long restorationSearches

    ) {

        public Data {

            beforePaths =
                    AccessAwareNetlistBuilder.copyPaths(
                            beforePaths);

            afterPaths =
                    AccessAwareNetlistBuilder.copyPaths(
                            afterPaths);

            rounds = List.copyOf(rounds);

            transactionCounts =
                    Map.copyOf(transactionCounts);
        }

        public int recoveredSinks() {

            return after.connectedSinks()
                    - before.connectedSinks();
        }

        public int lostOriginalSinks() {

            Set<PinKey> lost =
                    new HashSet<>(before.connectedPins());

            lost.removeAll(after.connectedPins());

            return lost.size();
        }

        public long transactionCount(String status) {

            return transactionCounts.getOrDefault(
                    status, 0L);
        }

        public long totalTransactions() {

            return transactionCounts.values()
                    .stream()
                    .mapToLong(Long::longValue)
                    .sum();
        }
    }

    // ==========================================
    // CSV PARSER
    // ==========================================

    private static List<String> parseCsv(String line)
            throws IOException {

        List<String> values = new ArrayList<>();

        StringBuilder field = new StringBuilder();

        boolean quoted = false;

        for (int i = 0; i < line.length(); i++) {

            char c = line.charAt(i);

            if (c == '"') {

                if (quoted
                        && i + 1 < line.length()
                        && line.charAt(i + 1) == '"') {

                    field.append('"');

                    i++;

                } else {

                    quoted = !quoted;
                }

            } else if (c == ',' && !quoted) {

                values.add(field.toString());

                field.setLength(0);

            } else {

                field.append(c);
            }
        }

        if (quoted) {

            throw new IOException(
                    "Unterminated quoted CSV field");
        }

        values.add(field.toString());

        return values;
    }

    private static List<Map<String, String>> readCsv(
            Path file
    ) throws IOException {

        List<String> lines =
                Files.readAllLines(
                        file,
                        StandardCharsets.UTF_8);

        if (lines.isEmpty()) {

            throw new IOException(
                    "Empty CSV file: " + file);
        }

        List<String> headers =
                parseCsv(lines.get(0));

        if (new HashSet<>(headers).size()
                != headers.size()) {

            throw new IOException(
                    "Duplicate CSV header: " + file);
        }

        List<Map<String, String>> result =
                new ArrayList<>();

        for (int i = 1; i < lines.size(); i++) {

            if (lines.get(i).isBlank()) {

                continue;
            }

            List<String> values =
                    parseCsv(lines.get(i));

            if (values.size() != headers.size()) {

                throw new IOException(
                        "Invalid CSV column count: "
                        + file + " row " + (i + 1));
            }

            Map<String, String> row =
                    new LinkedHashMap<>();

            for (int j = 0; j < headers.size(); j++) {

                row.put(
                        headers.get(j),
                        values.get(j));
            }

            result.add(
                    Collections.unmodifiableMap(row));
        }

        return List.copyOf(result);
    }

    private static String field(
            Map<String, String> row,
            String name
    ) {

        String value = row.get(name);

        if (value == null) {

            throw new IllegalArgumentException(
                    "Missing CSV field: " + name);
        }

        return value;
    }

    private static int number(
            Map<String, String> row,
            String name
    ) {

        return Integer.parseInt(field(row, name));
    }

    private static long longNumber(
            Map<String, String> row,
            String name
    ) {

        return Long.parseLong(field(row, name));
    }

    private static boolean flag(
            Map<String, String> row,
            String name
    ) {

        String value = field(row, name);

        if (!value.equals("true")
                && !value.equals("false")) {

            throw new IllegalArgumentException(
                    "Invalid boolean field: " + name);
        }

        return Boolean.parseBoolean(value);
    }

    // ==========================================
    // ROUTE CSV LOADING
    // ==========================================

    public static Map<BitRef, List<List<GridPoint>>>
            loadRoutes(
                    Path file,
                    AccessNetlist access
            ) throws IOException {

        Map<String, BitRef> bitIndex =
                new HashMap<>();

        for (BitRef bit :
                access.getNetlist()
                        .getNetIndex().keySet()) {

            bitIndex.put(bit.toString(), bit);
        }

        Map<BitRef,
                TreeMap<Integer,
                        TreeMap<Integer, GridPoint>>>
                grouped = new LinkedHashMap<>();

        for (Map<String, String> row : readCsv(file)) {

            BitRef bit =
                    bitIndex.get(field(row, "Bit"));

            if (bit == null) {

                throw new IOException(
                        "Unknown route bit: "
                        + field(row, "Bit"));
            }

            if (row.containsKey("Policy")
                    && !field(row, "Policy").equals(
                            access.getPolicy().name())) {

                throw new IOException(
                        "Routing policy mismatch");
            }

            if (row.containsKey("Net")
                    && !field(row, "Net").equals(
                            access.getNetlist()
                            .getNetIndex()
                            .get(bit).getName())) {

                throw new IOException(
                        "Net identity mismatch");
            }

            GridPoint point = new GridPoint(

                    number(row, "X"),

                    number(row, "Y"),

                    number(row, "Layer")
            );

            if (flag(row, "Overcell_Node")
                    != access.getRelaxedNodes()
                            .contains(point)) {

                throw new IOException(
                        "Over-cell classification mismatch");
            }

            int pathIndex = number(row, "Path_Index");

            int pointIndex = number(row, "Point_Index");

            GridPoint previous =
                    grouped.computeIfAbsent(
                            bit,
                            key -> new TreeMap<>())
                    .computeIfAbsent(
                            pathIndex,
                            key -> new TreeMap<>())
                    .putIfAbsent(pointIndex, point);

            if (previous != null) {

                throw new IOException(
                        "Duplicate routing point index");
            }
        }

        Map<BitRef, List<List<GridPoint>>> result =
                new LinkedHashMap<>();

        for (var entry : grouped.entrySet()) {

            List<List<GridPoint>> paths =
                    new ArrayList<>();

            int expectedPath = 0;

            for (var path : entry.getValue().entrySet()) {

                if (path.getKey() != expectedPath++) {

                    throw new IOException(
                            "Non-contiguous path index");
                }

                List<GridPoint> points =
                        new ArrayList<>();

                int expectedPoint = 0;

                for (var point :
                        path.getValue().entrySet()) {

                    if (point.getKey()
                            != expectedPoint++) {

                        throw new IOException(
                                "Non-contiguous point index");
                    }

                    points.add(point.getValue());
                }

                paths.add(List.copyOf(points));
            }

            result.put(
                    entry.getKey(),
                    List.copyOf(paths));
        }

        return AccessAwareNetlistBuilder.copyPaths(
                result);
    }

    // ==========================================
    // CONVERGENCE LOADING
    // ==========================================

    private static List<RoundData> loadRounds()
            throws IOException {

        List<RoundData> rounds =
                new ArrayList<>();

        for (var row : readCsv(
                OPTIMIZATION.resolve(
                        "alu_resource_convergence.csv"))) {

            RoundData round = new RoundData(

                    field(row, "Mode"),

                    number(row, "Round"),

                    field(row, "Strategy"),

                    number(row, "Connected_Before"),

                    number(row, "Connected_After"),

                    number(row, "Transactions"),

                    number(row, "Accepted"),

                    number(row, "Rejected"),

                    number(row, "Cleanup_Gain"),

                    number(row, "Complete_Nets"),

                    longNumber(row, "Wire_Length"),

                    longNumber(row, "Vias")
            );

            if (round.gain() != number(row, "Gain")) {

                throw new IOException(
                        "Round gain mismatch");
            }

            rounds.add(round);
        }

        return List.copyOf(rounds);
    }

    // ==========================================
    // SINK EXPORT VALIDATION
    // ==========================================

    private static int verifySinkRows(

            AccessNetlist access,

            Audit before,

            Audit after

    ) throws IOException {

        Map<String, RoutingPin> expected =
                new HashMap<>();

        for (RoutingNet net :
                access.getNetlist().getNets()) {

            if (!net.isRoutable()) {

                continue;
            }

            for (RoutingPin sink : net.getSinks()) {

                expected.put(
                        sink.getKey().toString(),
                        sink);
            }
        }

        Set<String> observed = new HashSet<>();

        int protectedCount = 0;

        for (var row : readCsv(
                OPTIMIZATION.resolve(
                        "alu_resource_sink_comparison.csv"))) {

            String key = field(row, "Sink_Pin");

            RoutingPin pin = expected.get(key);

            if (pin == null || !observed.add(key)) {

                throw new IOException(
                        "Invalid sink CSV identity");
            }

            boolean initial = flag(
                    row, "Initial_Connected");

            boolean protectedConnected = flag(
                    row, "Protected_Connected");

            boolean optimized = flag(
                    row, "Final_Connected");

            if (initial != before.connectedPins()
                    .contains(pin.getKey())

                    || optimized != after.connectedPins()
                            .contains(pin.getKey())

                    || !field(row, "Bit").equals(
                            pin.getBit().toString())

                    || initial && !protectedConnected) {

                throw new IOException(
                        "Sink connectivity mismatch");
            }

            String expectedChange =

                    initial == optimized

                    ? "UNCHANGED"

                    : optimized ? "GAINED" : "LOST";

            if (!expectedChange.equals(
                    field(row, "Change"))) {

                throw new IOException(
                        "Sink change mismatch");
            }

            if (protectedConnected) {

                protectedCount++;
            }
        }

        if (!observed.equals(expected.keySet())) {

            throw new IOException(
                    "Incomplete sink comparison CSV");
        }

        return protectedCount;
    }

    // ==========================================
    // NET EXPORT VALIDATION
    // ==========================================

    private static boolean verifyNetRows(

            AccessNetlist access,

            Audit before,

            Audit after

    ) throws IOException {

        Map<String, RoutingNet> expected =
                new HashMap<>();

        for (RoutingNet net :
                access.getNetlist().getNets()) {

            if (net.isRoutable()) {

                expected.put(
                        net.getBit().toString(),
                        net);
            }
        }

        Set<String> observed = new HashSet<>();

        for (var row : readCsv(
                OPTIMIZATION.resolve(
                        "alu_resource_net_comparison.csv"))) {

            String bit = field(row, "Bit");

            RoutingNet net = expected.get(bit);

            if (net == null || !observed.add(bit)) {

                return false;
            }

            long initial = net.getSinks()
                    .stream()
                    .filter(pin ->
                            before.connectedPins()
                            .contains(pin.getKey()))
                    .count();

            long optimized = net.getSinks()
                    .stream()
                    .filter(pin ->
                            after.connectedPins()
                            .contains(pin.getKey()))
                    .count();

            if (initial != number(
                    row, "Initial_Connected")

                    || optimized != number(
                            row, "Final_Connected")

                    || net.getSinks().size()
                    != number(row, "Fanout")) {

                return false;
            }
        }

        return observed.equals(expected.keySet());
    }

    // ==========================================
    // LAYER RESOURCE VALIDATION
    // ==========================================

    private static boolean verifyLayers(

            AccessNetlist access,

            Audit before,

            Audit after

    ) throws IOException {

        Set<Integer> observed = new HashSet<>();

        for (var row : readCsv(
                OPTIMIZATION.resolve(
                        "alu_resource_final_layer_usage.csv"))) {

            int layer = number(row, "Layer");

            if (!observed.add(layer)) {

                return false;
            }

            long initial = before.owners()
                    .keySet().stream()
                    .filter(point ->
                            point.layer() == layer)
                    .count();

            long optimized = after.owners()
                    .keySet().stream()
                    .filter(point ->
                            point.layer() == layer)
                    .count();

            long overCell = after.owners()
                    .keySet().stream()
                    .filter(point ->

                            point.layer() == layer

                            && access.getRelaxedNodes()
                            .contains(point))
                    .count();

            if (access.nodeCount(layer)
                    != longNumber(row, "Available_Nodes")

                    || initial != longNumber(
                            row, "Initial_Wire_Nodes")

                    || optimized != longNumber(
                            row, "Final_Wire_Nodes")

                    || overCell != longNumber(
                            row, "Used_Overcell_Nodes")) {

                return false;
            }
        }

        return observed.equals(Set.of(0, 1, 2, 3));
    }

    // ==========================================
    // DATA VERIFICATION
    // ==========================================

    private static void check(
            boolean condition,
            String description
    ) {

        if (!condition) {

            throw new AssertionError(
                    "TEST " + (passedTests + 1)
                    + " FAILED | " + description);
        }

        passedTests++;

        System.out.printf(
                "TEST %02d PASSED | %s%n",
                passedTests,
                description);
    }

    public static Data loadData() throws Exception {

        passedTests = 0;

        Path beforeFile = ROUTING.resolve(
                "alu_access_best_routes.csv");

        Path afterFile = OPTIMIZATION.resolve(
                "alu_resource_final_routes.csv");

        byte[] originalBefore =
                Files.readAllBytes(beforeFile);

        byte[] originalAfter =
                Files.readAllBytes(afterFile);

        AccessAwareRouter.Fixture fixture =
                AccessAwareRouter.loadFixture();

        AccessNetlist access = fixture.models()
                .stream()
                .filter(model ->

                        model.getPolicy()
                        == Policy.M3_M4_UPPER_VIAS)

                .findFirst()
                .orElseThrow();

        Map<BitRef, List<List<GridPoint>>> beforePaths =
                loadRoutes(beforeFile, access);

        Map<BitRef, List<List<GridPoint>>> afterPaths =
                loadRoutes(afterFile, access);

        Audit before =
                AccessAwareNetlistBuilder.audit(
                        access, beforePaths);

        Audit after =
                AccessAwareNetlistBuilder.audit(
                        access, afterPaths);

        List<RoundData> rounds = loadRounds();

        List<Map<String, String>> transactions =
                readCsv(OPTIMIZATION.resolve(
                        "alu_resource_transactions.csv"));

        Map<String, Long> counts =
                new LinkedHashMap<>();

        long restorationSearches = 0;

        for (var row : transactions) {

            counts.merge(
                    field(row, "Status"),
                    1L,
                    Long::sum);

            restorationSearches += number(
                    row, "Restoration_Searches");
        }

        int protectedCount =
                verifySinkRows(access, before, after);

        check(
                fixture.netlist().getGateCount() == 119
                && fixture.netlist().getNetCount() == 130
                && fixture.netlist().getPinCount() == 375,
                "ALU hardware identity");

        check(
                access.nodeCount() == 9843
                && access.relaxedNodeCount() == 2034,
                "Expanded routing geometry");

        check(
                before.isValid()
                && before.connectedSinks() == 147
                && before.fullyRoutedNets() == 57
                && before.wireLength() == 3789
                && before.vias() == 460,
                "Actual 60% routing seed independently audited");

        check(
                after.isValid()
                && after.connectedSinks() == 182
                && after.fullyRoutedNets() == 86
                && after.wireLength() == 4333
                && after.vias() == 638,
                "Actual 74.2857% optimized routing independently audited");

        check(
                after.connectedPins()
                .containsAll(before.connectedPins()),
                "All original 147 sink identities preserved");

        check(
                after.connectedSinks()
                - before.connectedSinks() == 35
                && after.disconnectedSinks() == 63
                && after.openNets() == 44,
                "Recovered and remaining connectivity");

        check(
                AccessAwareRouter.preservesPaths(
                        access.getSeedPaths(),
                        beforePaths),
                "V15 paths preserved in Step 5 seed");

        check(
                before.overCellWireNodes() == 131
                && after.overCellWireNodes() == 623,
                "Actual over-cell routing resource use");

        check(
                protectedCount == 181,
                "All sink comparison records verified");

        check(
                verifyNetRows(access, before, after),
                "All electrical net comparison records verified");

        check(
                rounds.size() == 10,
                "Ten convergence rounds loaded");

        int previous = before.connectedSinks();

        boolean continuous = true;

        for (RoundData round : rounds) {

            if (round.before() != previous
                    || round.after() < previous) {

                continuous = false;
            }

            previous = round.after();
        }

        check(
                continuous
                && previous == after.connectedSinks(),
                "Continuous nonregressive convergence");

        int[] expected = {
                166, 170, 176, 180, 181,
                181, 182, 182, 182, 182
        };

        boolean matches = true;

        for (int i = 0; i < expected.length; i++) {

            if (rounds.get(i).after() != expected[i]) {

                matches = false;
            }
        }

        check(
                matches,
                "Actual optimization convergence reproduced");

        check(
                transactions.size() == 240,
                "240 optimization transactions loaded");

        check(
                counts.getOrDefault("ACCEPTED", 0L) == 25
                && counts.getOrDefault("REJECTED", 0L) == 166
                && counts.getOrDefault("BLOCKER_LIMIT", 0L) == 49,
                "Transaction outcome accounting");

        boolean roundAccounting = true;

        for (RoundData round : rounds) {

            List<Map<String, String>> matching =
                    transactions.stream()
                    .filter(row ->

                            field(row, "Mode")
                            .equals(round.mode())

                            && number(row, "Round")
                            == round.round())
                    .toList();

            long accepted = matching.stream()
                    .filter(row ->
                            field(row, "Status")
                            .equals("ACCEPTED"))
                    .count();

            long gain = matching.stream()
                    .mapToLong(row ->
                            longNumber(row, "Actual_Gain"))
                    .sum();

            if (matching.size() != round.transactions()
                    || accepted != round.accepted()
                    || matching.size() - accepted
                    != round.rejected()
                    || gain + round.cleanup()
                    != round.gain()) {

                roundAccounting = false;
            }
        }

        check(
                roundAccounting,
                "Per-round transaction accounting");

        long cleanup = rounds.stream()
                .mapToLong(RoundData::cleanup)
                .sum();

        long transactionGain = transactions.stream()
                .mapToLong(row ->
                        longNumber(row, "Actual_Gain"))
                .sum();

        check(
                cleanup == 7
                && transactionGain + cleanup == 35,
                "Cleanup and recovery gain accounting");

        check(
                restorationSearches == 1778,
                "Actual restoration search count");

        check(
                verifyLayers(access, before, after),
                "Layer resource exports independently verified");

        check(
                Arrays.equals(
                        originalBefore,
                        Files.readAllBytes(beforeFile))
                && Arrays.equals(
                        originalAfter,
                        Files.readAllBytes(afterFile)),
                "Previous routing exports unchanged");

        System.out.println();

        System.out.println(
                "ALL " + passedTests
                + " VISUALIZATION DATA TESTS PASSED!");

        return new Data(

                access,

                beforePaths,

                afterPaths,

                before,

                after,

                rounds,

                counts,

                protectedCount,

                restorationSearches
        );
    }

    // ==========================================
    // DRAWING UTILITIES
    // ==========================================

    private static void text(

            Graphics2D g,

            String value,

            double x,

            double y,

            int size,

            boolean bold,

            Color color
    ) {

        g.setFont(new Font(
                Font.SANS_SERIF,
                bold ? Font.BOLD : Font.PLAIN,
                size));

        g.setColor(color);

        g.drawString(
                value,
                (float) x,
                (float) y);
    }

    private static void rounded(

            Graphics2D g,

            double x,

            double y,

            double width,

            double height,

            Color color
    ) {

        g.setColor(color);

        g.fill(new RoundRectangle2D.Double(
                x, y, width, height, 16, 16));
    }

    private static Color alpha(
            Color color,
            int opacity
    ) {

        return new Color(
                color.getRed(),
                color.getGreen(),
                color.getBlue(),
                opacity);
    }

    private static String percentage(double value) {

        return String.format(
                Locale.US,
                "%.4f%%",
                value);
    }

    private static Map<BitRef, List<Edge>> createEdges(

            Map<BitRef, List<List<GridPoint>>> paths
    ) {

        Map<BitRef, List<Edge>> result =
                new LinkedHashMap<>();

        for (var entry : paths.entrySet()) {

            Set<Edge> edges =
                    new LinkedHashSet<>();

            for (List<GridPoint> path :
                    entry.getValue()) {

                for (int i = 1; i < path.size(); i++) {

                    edges.add(new Edge(
                            path.get(i - 1),
                            path.get(i)));
                }
            }

            result.put(
                    entry.getKey(),
                    List.copyOf(edges));
        }

        return Collections.unmodifiableMap(result);
    }

    // ==========================================
    // PHYSICAL VIEW COORDINATES
    // ==========================================

    private record GridTransform(

            double x,

            double y,

            double scale,

            int width,

            int height
    ) {

        private double centerX(int coordinate) {

            return x + (coordinate + 0.5) * scale;
        }

        private double centerY(int coordinate) {

            return y + (coordinate + 0.5) * scale;
        }

        private boolean contains(double px, double py) {

            return px >= x
                    && px < x + width * scale
                    && py >= y
                    && py < y + height * scale;
        }
    }

    // ==========================================
    // INTERACTIVE DASHBOARD CANVAS
    // ==========================================

    public static final class DashboardCanvas
            extends JPanel {

        private static final long serialVersionUID = 1L;

        private final Data data;

        private final Map<BitRef, List<Edge>> beforeEdges;

        private final Map<BitRef, List<Edge>> afterEdges;

        private final boolean[] visibleLayers = {
                true, true, true, true
        };

        private boolean showGates = true;

        private boolean showRoutes = true;

        private boolean showPins = false;

        private boolean showOverCell = true;

        private Heatmap heatmap =
                Heatmap.WIRE_OCCUPANCY;

        private BitRef selectedBit;

        private Consumer<BitRef> selectionListener;

        public DashboardCanvas(Data data) {

            this.data = Objects.requireNonNull(data);

            beforeEdges = createEdges(data.beforePaths());

            afterEdges = createEdges(data.afterPaths());

            setBackground(BACKGROUND);

            setPreferredSize(
                    new Dimension(1200, 900));

            addMouseListener(new MouseAdapter() {

                @Override
                public void mouseClicked(MouseEvent event) {

                    selectAt(
                            event.getX(),
                            event.getY());
                }
            });
        }

        private GridTransform transform(int panelX) {

            int width =
                    data.access().getConfig()
                    .getGridWidth();

            int height =
                    data.access().getConfig()
                    .getGridHeight();

            double scale = Math.min(

                    726.0 / width,

                    525.0 / height
            );

            double x = panelX + 20
                    + (726 - width * scale) / 2;

            double y = 270
                    + (525 - height * scale) / 2;

            return new GridTransform(
                    x, y, scale, width, height);
        }

        private void selectAt(int mouseX, int mouseY) {

            double scale = Math.min(

                    getWidth() / (double) DESIGN_WIDTH,

                    getHeight() / (double) DESIGN_HEIGHT
            );

            if (scale <= 0) {

                return;
            }

            double offsetX =
                    (getWidth()
                    - DESIGN_WIDTH * scale) / 2;

            double offsetY =
                    (getHeight()
                    - DESIGN_HEIGHT * scale) / 2;

            double logicalX =
                    (mouseX - offsetX) / scale;

            double logicalY =
                    (mouseY - offsetY) / scale;

            for (int i = 0; i < 2; i++) {

                GridTransform view =
                        transform(i == 0 ? 24 : 810);

                Audit audit = i == 0

                        ? data.before()

                        : data.after();

                if (!view.contains(
                        logicalX, logicalY)) {

                    continue;
                }

                int x = (int) (
                        (logicalX - view.x())
                        / view.scale());

                int y = (int) (
                        (logicalY - view.y())
                        / view.scale());

                BitRef found = null;

                for (int layer = 3;
                        layer >= 0;
                        layer--) {

                    if (!visibleLayers[layer]) {

                        continue;
                    }

                    GridPoint point =
                            new GridPoint(x, y, layer);

                    found = audit.owners().get(point);

                    if (found != null) {

                        break;
                    }

                    RoutingPin pin = data.access()
                            .getNetlist()
                            .getLocationIndex()
                            .get(point);

                    if (pin != null) {

                        found = pin.getBit();

                        break;
                    }
                }

                selectedBit = found;

                if (selectionListener != null) {

                    selectionListener.accept(found);
                }

                repaint();

                return;
            }
        }

        @Override
        protected void paintComponent(Graphics graphics) {

            super.paintComponent(graphics);

            render(
                    (Graphics2D) graphics,
                    getWidth(),
                    getHeight());
        }

        // ======================================
        // COMPLETE DASHBOARD RENDERER
        // ======================================

        public void render(
                Graphics2D graphics,
                int width,
                int height
        ) {

            Graphics2D g =
                    (Graphics2D) graphics.create();

            try {

                g.setColor(BACKGROUND);

                g.fillRect(0, 0, width, height);

                g.setRenderingHint(
                        RenderingHints.KEY_ANTIALIASING,
                        RenderingHints.VALUE_ANTIALIAS_ON);

                g.setRenderingHint(
                        RenderingHints.KEY_TEXT_ANTIALIASING,
                        RenderingHints.VALUE_TEXT_ANTIALIAS_ON);

                double scale = Math.min(

                        width / (double) DESIGN_WIDTH,

                        height / (double) DESIGN_HEIGHT
                );

                g.translate(

                        (width
                        - DESIGN_WIDTH * scale) / 2,

                        (height
                        - DESIGN_HEIGHT * scale) / 2
                );

                g.scale(scale, scale);

                drawHeader(g);

                drawLayout(
                        g,
                        24,
                        "Before resource optimization",
                        data.before(),
                        beforeEdges);

                drawLayout(
                        g,
                        810,
                        "After resource optimization",
                        data.after(),
                        afterEdges);

                drawConvergence(g);

                drawTransactions(g);

                drawFooter(g);

            } finally {

                g.dispose();
            }
        }

        private void metric(

                Graphics2D g,

                int x,

                String label,

                String value,

                Color color
        ) {

            rounded(g, x, 85, 376, 90, PANEL);

            text(
                    g, label,
                    x + 16, 111,
                    16, false, MUTED);

            text(
                    g, value,
                    x + 16, 151,
                    32, true, color);
        }

        private void drawHeader(Graphics2D g) {

            text(
                    g,
                    "SiliconRoute V16",
                    24, 40,
                    32, true, TEXT);

            text(
                    g,
                    "Pin access and routing resource optimization",
                    24, 66,
                    17, false, MUTED);

            metric(
                    g, 24,
                    "Initial V16 connectivity",
                    percentage(data.before().connectivity()),
                    TEXT);

            metric(
                    g, 416,
                    "Optimized connectivity",
                    percentage(data.after().connectivity()),
                    GREEN);

            metric(
                    g, 808,
                    "Connected sinks",
                    data.after().connectedSinks()
                    + " / " + data.after().totalSinks(),
                    GREEN);

            metric(
                    g, 1200,
                    "Fully routed nets",
                    data.after().fullyRoutedNets()
                    + " / 130",
                    GREEN);
        }

        // ======================================
        // RESOURCE HEATMAP
        // ======================================

        private void drawHeatmap(

                Graphics2D g,

                GridTransform view,

                Audit audit
        ) {

            if (heatmap == Heatmap.NONE) {

                return;
            }

            int tile = 4;

            int columns =
                    (view.width() + tile - 1) / tile;

            int rows =
                    (view.height() + tile - 1) / tile;

            int[][] capacity =
                    new int[rows][columns];

            int[][] demand =
                    new int[rows][columns];

            for (GridPoint point :
                    data.access().getNodes()) {

                if (!visibleLayers[point.layer()]) {

                    continue;
                }

                if (heatmap == Heatmap.OVER_CELL_OCCUPANCY
                        && !data.access()
                        .getRelaxedNodes()
                        .contains(point)) {

                    continue;
                }

                capacity[point.y() / tile]
                        [point.x() / tile]++;
            }

            for (GridPoint point :
                    audit.owners().keySet()) {

                if (!visibleLayers[point.layer()]) {

                    continue;
                }

                if (heatmap == Heatmap.OVER_CELL_OCCUPANCY
                        && !data.access()
                        .getRelaxedNodes()
                        .contains(point)) {

                    continue;
                }

                demand[point.y() / tile]
                        [point.x() / tile]++;
            }

            for (int row = 0; row < rows; row++) {

                for (int column = 0;
                        column < columns;
                        column++) {

                    if (capacity[row][column] == 0) {

                        continue;
                    }

                    double ratio =

                            demand[row][column]

                            / (double)
                                    capacity[row][column];

                    if (ratio <= 0) {

                        continue;
                    }

                    int opacity =

                            25 + (int) (125 * ratio);

                    Color color = new Color(

                            255,

                            Math.max(
                                    45,
                                    (int) (200 - 145 * ratio)),

                            35,

                            Math.min(180, opacity)
                    );

                    double x =
                            view.x()
                            + column * tile * view.scale();

                    double y =
                            view.y()
                            + row * tile * view.scale();

                    double w = Math.min(

                            tile,

                            view.width() - column * tile

                    ) * view.scale();

                    double h = Math.min(

                            tile,

                            view.height() - row * tile

                    ) * view.scale();

                    g.setColor(color);

                    g.fill(
                            new Rectangle2D.Double(
                                    x, y, w, h));
                }
            }
        }

        // ======================================
        // GATE DRAWING
        // ======================================

        private void drawGates(

                Graphics2D g,

                GridTransform view
        ) {

            for (PlacedGate gate :
                    data.access()
                    .getNetlist()
                    .getPlacedGates()) {

                int colorIndex = Math.floorMod(

                        gate.gateType().hashCode(),

                        GATE_COLORS.length
                );

                Color color = GATE_COLORS[colorIndex];

                double x =
                        view.x()
                        + gate.x() * view.scale();

                double y =
                        view.y()
                        + gate.y() * view.scale();

                Rectangle2D shape =
                        new Rectangle2D.Double(

                                x + 0.8,

                                y + 0.8,

                                gate.width()
                                * view.scale() - 1.6,

                                gate.height()
                                * view.scale() - 1.6
                        );

                g.setColor(alpha(color, 150));

                g.fill(shape);

                g.setStroke(new BasicStroke(1));

                g.setColor(alpha(color.brighter(), 210));

                g.draw(shape);
            }
        }

        // ======================================
        // MULTILAYER ROUTE DRAWING
        // ======================================

        private void drawNet(

                Graphics2D g,

                GridTransform view,

                BitRef bit,

                List<Edge> edges
        ) {

            boolean highlighted =
                    bit.equals(selectedBit);

            int opacity = selectedBit == null

                    ? 180

                    : highlighted ? 255 : 23;

            float thickness = highlighted

                    ? 3.1f

                    : 1.65f;

            g.setStroke(new BasicStroke(

                    thickness,

                    BasicStroke.CAP_ROUND,

                    BasicStroke.JOIN_ROUND
            ));

            for (Edge edge : edges) {

                GridPoint a = edge.first();

                GridPoint b = edge.second();

                if (!visibleLayers[a.layer()]
                        || !visibleLayers[b.layer()]) {

                    continue;
                }

                double x1 = view.centerX(a.x());

                double y1 = view.centerY(a.y());

                double x2 = view.centerX(b.x());

                double y2 = view.centerY(b.y());

                if (edge.isVia()) {

                    double size =
                            highlighted ? 7 : 4;

                    g.setColor(alpha(TEXT, opacity));

                    g.fill(new Ellipse2D.Double(

                            x1 - size / 2,

                            y1 - size / 2,

                            size,

                            size
                    ));

                } else {

                    g.setColor(alpha(
                            METALS[a.layer()],
                            opacity));

                    g.draw(new Line2D.Double(

                            x1, y1, x2, y2
                    ));
                }
            }
        }

        private void drawRoutes(

                Graphics2D g,

                GridTransform view,

                Map<BitRef, List<Edge>> routes
        ) {

            for (var entry : routes.entrySet()) {

                if (!entry.getKey().equals(selectedBit)) {

                    drawNet(
                            g,
                            view,
                            entry.getKey(),
                            entry.getValue());
                }
            }

            if (selectedBit != null) {

                drawNet(
                        g,
                        view,
                        selectedBit,
                        routes.getOrDefault(
                                selectedBit,
                                List.of()));
            }
        }

        // ======================================
        // USED OVER-CELL RESOURCES
        // ======================================

        private void drawOverCell(

                Graphics2D g,

                GridTransform view,

                Audit audit
        ) {

            for (var entry : audit.owners().entrySet()) {

                GridPoint point = entry.getKey();

                if (!visibleLayers[point.layer()]
                        || !data.access()
                        .getRelaxedNodes()
                        .contains(point)) {

                    continue;
                }

                if (selectedBit != null
                        && !selectedBit.equals(
                                entry.getValue())) {

                    continue;
                }

                g.setColor(alpha(AMBER, 210));

                double x = view.centerX(point.x());

                double y = view.centerY(point.y());

                g.fill(new Rectangle2D.Double(

                        x - 1.7,
                        y - 1.7,
                        3.4,
                        3.4
                ));
            }
        }

        // ======================================
        // PHYSICAL PIN DRAWING
        // ======================================

        private void drawPins(

                Graphics2D g,

                GridTransform view,

                Audit audit
        ) {

            for (RoutingPin pin :
                    data.access()
                    .getNetlist()
                    .getPins()) {

                GridPoint point = pin.getLocation();

                if (!visibleLayers[point.layer()]) {

                    continue;
                }

                if (selectedBit != null
                        && !selectedBit.equals(
                                pin.getBit())) {

                    continue;
                }

                Color color =

                        pin.isSink()

                        ? audit.connectedPins()
                        .contains(pin.getKey())

                        ? GREEN : RED

                        : new Color(115, 173, 255);

                double size =
                        pin.isExternal() ? 7 : 5;

                g.setColor(color);

                g.fill(new Ellipse2D.Double(

                        view.centerX(point.x())
                        - size / 2,

                        view.centerY(point.y())
                        - size / 2,

                        size,

                        size
                ));
            }
        }

        // ======================================
        // BEFORE / AFTER LAYOUT PANEL
        // ======================================

        private void drawLayout(

                Graphics2D g,

                int panelX,

                String title,

                Audit audit,

                Map<BitRef, List<Edge>> edges
        ) {

            rounded(
                    g,
                    panelX, 190,
                    766, 640,
                    PANEL);

            text(
                    g, title,
                    panelX + 18, 222,
                    23, true, TEXT);

            text(
                    g,
                    percentage(audit.connectivity())
                    + "   |   Nets "
                    + audit.fullyRoutedNets()
                    + "/130   |   Wire "
                    + audit.wireLength()
                    + "   |   Vias "
                    + audit.vias(),
                    panelX + 18, 248,
                    16, true, GREEN);

            GridTransform view =
                    transform(panelX);

            Rectangle2D frame =
                    new Rectangle2D.Double(

                            view.x(),

                            view.y(),

                            view.width() * view.scale(),

                            view.height() * view.scale()
                    );

            g.setColor(GRID_BACKGROUND);

            g.fill(frame);

            Shape oldClip = g.getClip();

            g.clip(frame);

            drawHeatmap(g, view, audit);

            g.setStroke(new BasicStroke(0.7f));

            g.setColor(alpha(BORDER, 100));

            for (int x = 0;
                    x <= view.width();
                    x += 8) {

                double gx =
                        view.x() + x * view.scale();

                g.draw(new Line2D.Double(

                        gx,

                        view.y(),

                        gx,

                        view.y()
                        + view.height() * view.scale()
                ));
            }

            for (int y = 0;
                    y <= view.height();
                    y += 8) {

                double gy =
                        view.y() + y * view.scale();

                g.draw(new Line2D.Double(

                        view.x(),

                        gy,

                        view.x()
                        + view.width() * view.scale(),

                        gy
                ));
            }

            if (showGates) {

                drawGates(g, view);
            }

            if (showRoutes) {

                drawRoutes(g, view, edges);
            }

            if (showOverCell) {

                drawOverCell(g, view, audit);
            }

            if (showPins) {

                drawPins(g, view, audit);
            }

            g.setClip(oldClip);

            g.setColor(BORDER);

            g.setStroke(new BasicStroke(1.5f));

            g.draw(frame);

            text(
                    g,
                    "119 gates | 64 x 45 die | Over-cell nodes used: "
                    + audit.overCellWireNodes(),
                    panelX + 18, 812,
                    15, false, MUTED);
        }

        // ======================================
        // CONVERGENCE CHART
        // ======================================

        private void drawConvergence(Graphics2D g) {

            rounded(
                    g,
                    24, 850,
                    920, 300,
                    PANEL);

            text(
                    g,
                    "Optimization convergence",
                    44, 882,
                    22, true, TEXT);

            double left = 86;

            double right = 918;

            double top = 905;

            double bottom = 1092;

            double minimum = Math.floor(

                    data.before().connectivity() / 5

            ) * 5 - 5;

            double maximum = Math.ceil(

                    data.after().connectivity() / 5

            ) * 5 + 5;

            for (double value = minimum;

                    value <= maximum;

                    value += 5) {

                double y = bottom -

                        (value - minimum)

                        / (maximum - minimum)

                        * (bottom - top);

                g.setColor(BORDER);

                g.setStroke(new BasicStroke(1));

                g.draw(new Line2D.Double(

                        left, y, right, y
                ));

                text(
                        g,
                        String.format(
                                Locale.US,
                                "%.0f%%",
                                value),
                        42, y + 5,
                        13, false, MUTED);
            }

            List<Integer> connected =
                    new ArrayList<>();

            connected.add(
                    data.before().connectedSinks());

            for (RoundData round : data.rounds()) {

                connected.add(round.after());
            }

            double spacing =

                    (right - left)

                    / (connected.size() - 1);

            double previousX = left;

            double previousY = bottom;

            for (int i = 0;
                    i < connected.size();
                    i++) {

                double value =

                        100.0 * connected.get(i)

                        / data.after().totalSinks();

                double x = left + spacing * i;

                double y = bottom -

                        (value - minimum)

                        / (maximum - minimum)

                        * (bottom - top);

                Color color = i <= 5

                        ? GREEN

                        : METALS[2];

                if (i > 0) {

                    g.setColor(color);

                    g.setStroke(new BasicStroke(3));

                    g.draw(new Line2D.Double(

                            previousX,

                            previousY,

                            x,

                            y
                    ));
                }

                g.setColor(color);

                g.fill(new Ellipse2D.Double(

                        x - 4,

                        y - 4,

                        8,

                        8
                ));

                text(
                        g,
                        String.valueOf(connected.get(i)),
                        x - 12, y - 11,
                        14, true, TEXT);

                String label = i == 0

                        ? "Seed"

                        : data.rounds().get(i - 1)
                        .label();

                text(
                        g, label,
                        x - 13, bottom + 20,
                        13, false, MUTED);

                previousX = x;

                previousY = y;
            }

            text(
                    g,
                    "Protected recovery",
                    44, 1135,
                    15, true, GREEN);

            text(
                    g,
                    "Aggregate recovery",
                    258, 1135,
                    15, true, METALS[2]);
        }

        // ======================================
        // TRANSACTION DASHBOARD
        // ======================================

        private void transactionBar(

                Graphics2D g,

                String label,

                long count,

                int y,

                Color color
        ) {

            text(
                    g, label,
                    980, y,
                    16, false, TEXT);

            text(
                    g,
                    Long.toString(count),
                    1500, y,
                    16, true, color);

            rounded(
                    g,
                    980, y + 10,
                    570, 12,
                    BORDER);

            double width = data.totalTransactions() == 0

                    ? 0

                    : 570.0 * count
                    / data.totalTransactions();

            if (width > 0) {

                rounded(
                        g,
                        980, y + 10,
                        width, 12,
                        color);
            }
        }

        private void drawTransactions(Graphics2D g) {

            rounded(
                    g,
                    960, 850,
                    616, 300,
                    PANEL);

            text(
                    g,
                    "Recovery transactions",
                    980, 882,
                    22, true, TEXT);

            transactionBar(

                    g,

                    "Accepted",

                    data.transactionCount("ACCEPTED"),

                    918,

                    GREEN
            );

            transactionBar(

                    g,

                    "Rejected and rolled back",

                    data.transactionCount("REJECTED"),

                    965,

                    RED
            );

            transactionBar(

                    g,

                    "Blocker budget limit",

                    data.transactionCount("BLOCKER_LIMIT"),

                    1012,

                    AMBER
            );

            text(
                    g,
                    "Restoration searches: "
                    + data.restorationSearches(),
                    980, 1064,
                    17, true, TEXT);

            text(
                    g,
                    "Recovered sinks: +"
                    + data.recoveredSinks(),
                    980, 1091,
                    18, true, GREEN);

            text(
                    g,
                    "Original sink identities lost: "
                    + data.lostOriginalSinks(),
                    980, 1118,
                    17, true, GREEN);

            text(
                    g,
                    "Shorts: " + data.after().shortCircuits()
                    + "  |  Integrity errors: "
                    + data.after().errors().size(),
                    980, 1140,
                    15, false, MUTED);
        }

        private void drawFooter(Graphics2D g) {

            int x = 24;

            for (int layer = 0;
                    layer < METALS.length;
                    layer++) {

                g.setColor(
                        visibleLayers[layer]

                        ? METALS[layer]

                        : alpha(METALS[layer], 50));

                g.fillRoundRect(
                        x, 1170,
                        14, 14, 4, 4);

                text(
                        g,
                        "M" + (layer + 1),
                        x + 20, 1183,
                        13, true, MUTED);

                x += 72;
            }

            String selected = selectedBit == null

                    ? "All electrical nets"

                    : data.access().getNetlist()
                    .getNetIndex().get(selectedBit)
                    .getName();

            text(
                    g,
                    selected,
                    330, 1183,
                    14, false, TEXT);

            text(
                    g,
                    "Abstract routing | Manufacturing sign-off not performed",
                    930, 1183,
                    14, false, MUTED);
        }

        // ======================================
        // HIGH-RESOLUTION PNG EXPORT
        // ======================================

        public Path exportPng(Path destination)
                throws IOException {

            Path parent = destination.toAbsolutePath()
                    .getParent();

            Files.createDirectories(parent);

            BufferedImage image = new BufferedImage(

                    EXPORT_WIDTH,

                    EXPORT_HEIGHT,

                    BufferedImage.TYPE_INT_RGB
            );

            Graphics2D g = image.createGraphics();

            try {

                render(
                        g,
                        EXPORT_WIDTH,
                        EXPORT_HEIGHT);

            } finally {

                g.dispose();
            }

            if (!ImageIO.write(
                    image,
                    "png",
                    destination.toFile())) {

                throw new IOException(
                        "PNG writer unavailable");
            }

            BufferedImage verified =
                    ImageIO.read(destination.toFile());

            if (verified == null

                    || verified.getWidth()
                    != EXPORT_WIDTH

                    || verified.getHeight()
                    != EXPORT_HEIGHT) {

                throw new IOException(
                        "PNG dimension verification failed");
            }

            System.out.println(

                    "PNG EXPORT VERIFIED: "

                    + verified.getWidth()

                    + " x "

                    + verified.getHeight()

                    + " pixels"
            );

            System.out.println(
                    "EXPORTED: " + destination);

            return destination;
        }
    }

    // ==========================================
    // NET SELECTION MODEL
    // ==========================================

    private record NetChoice(

            String name,

            BitRef bit
    ) {

        @Override
        public String toString() {

            return bit == null

                    ? name

                    : name + " | " + bit;
        }
    }

    // ==========================================
    // SWING CONTROL PANEL
    // ==========================================

    private static JCheckBox checkbox(

            String label,

            boolean selected,

            Color color
    ) {

        JCheckBox box =
                new JCheckBox(label, selected);

        box.setForeground(color);

        box.setOpaque(false);

        return box;
    }

    private static JPanel controls(

            DashboardCanvas canvas,

            Data data
    ) {

        JPanel container = new JPanel();

        container.setLayout(
                new BoxLayout(
                        container,
                        BoxLayout.Y_AXIS));

        container.setBackground(PANEL);

        JPanel first = new JPanel(
                new FlowLayout(
                        FlowLayout.LEFT,
                        12,
                        7));

        first.setBackground(PANEL);

        JLabel netLabel = new JLabel("Net:");

        netLabel.setForeground(TEXT);

        first.add(netLabel);

        List<NetChoice> choices =
                new ArrayList<>();

        choices.add(new NetChoice(

                "All electrical nets",

                null
        ));

        List<RoutingNet> nets =

                new ArrayList<>(

                        data.access()
                        .getNetlist()
                        .getNets()
                );

        nets.sort(
                Comparator.comparing(
                        RoutingNet::getName));

        for (RoutingNet net : nets) {

            choices.add(new NetChoice(

                    net.getName(),

                    net.getBit()
            ));
        }

        JComboBox<NetChoice> netSelector =
                new JComboBox<>(
                        choices.toArray(NetChoice[]::new));

        netSelector.setPreferredSize(
                new Dimension(310, 28));

        netSelector.addActionListener(event -> {

            NetChoice choice =
                    (NetChoice)
                    netSelector.getSelectedItem();

            canvas.selectedBit = choice == null

                    ? null

                    : choice.bit();

            canvas.repaint();
        });

        canvas.selectionListener = bit -> {

            for (int i = 0;
                    i < choices.size();
                    i++) {

                if (Objects.equals(
                        choices.get(i).bit(), bit)) {

                    netSelector.setSelectedIndex(i);

                    break;
                }
            }
        };

        first.add(netSelector);

        JCheckBox gates =
                checkbox("Gates", true, TEXT);

        gates.addActionListener(event -> {

            canvas.showGates = gates.isSelected();

            canvas.repaint();
        });

        first.add(gates);

        JCheckBox routes =
                checkbox("Routes", true, TEXT);

        routes.addActionListener(event -> {

            canvas.showRoutes = routes.isSelected();

            canvas.repaint();
        });

        first.add(routes);

        JCheckBox pins =
                checkbox("Pins", false, TEXT);

        pins.addActionListener(event -> {

            canvas.showPins = pins.isSelected();

            canvas.repaint();
        });

        first.add(pins);

        JCheckBox overCell =
                checkbox("Over-cell use", true, AMBER);

        overCell.addActionListener(event -> {

            canvas.showOverCell =
                    overCell.isSelected();

            canvas.repaint();
        });

        first.add(overCell);

        JPanel second = new JPanel(
                new FlowLayout(
                        FlowLayout.LEFT,
                        12,
                        7));

        second.setBackground(PANEL);

        for (int i = 0;
                i < METALS.length;
                i++) {

            final int layer = i;

            JCheckBox metal = checkbox(

                    "M" + (i + 1),

                    true,

                    METALS[i]
            );

            metal.addActionListener(event -> {

                canvas.visibleLayers[layer] =
                        metal.isSelected();

                canvas.repaint();
            });

            second.add(metal);
        }

        JLabel heatLabel =
                new JLabel("Heatmap:");

        heatLabel.setForeground(TEXT);

        second.add(heatLabel);

        JComboBox<Heatmap> heatSelector =
                new JComboBox<>(Heatmap.values());

        heatSelector.setSelectedItem(
                Heatmap.WIRE_OCCUPANCY);

        heatSelector.addActionListener(event -> {

            canvas.heatmap =

                    (Heatmap)
                    heatSelector.getSelectedItem();

            canvas.repaint();
        });

        second.add(heatSelector);

        JButton export = new JButton("Export PNG");

        export.addActionListener(event -> {

            try {

                Path destination = VISUALS.resolve(

                        "alu_pin_access_dashboard.png"
                );

                canvas.exportPng(destination);

                JOptionPane.showMessageDialog(

                        canvas,

                        "PNG exported successfully.\n"

                        + "Resolution: 2400 x 1800\n\n"

                        + destination,

                        "SiliconRoute PNG export",

                        JOptionPane.INFORMATION_MESSAGE
                );

            } catch (IOException exception) {

                JOptionPane.showMessageDialog(

                        canvas,

                        exception.getMessage(),

                        "Export failed",

                        JOptionPane.ERROR_MESSAGE
                );
            }
        });

        second.add(export);

        JLabel hint = new JLabel(
                "Click a routing node to highlight its net.");

        hint.setForeground(MUTED);

        second.add(hint);

        container.add(first);

        container.add(second);

        return container;
    }

    // ==========================================
    // DASHBOARD FRAME
    // ==========================================

    public static void showDashboard(Data data) {

        JFrame frame = new JFrame(

                "SiliconRoute V16 - Pin Access Optimization Dashboard"
        );

        DashboardCanvas canvas =
                new DashboardCanvas(data);

        frame.setLayout(new BorderLayout());

        frame.add(
                controls(canvas, data),
                BorderLayout.NORTH);

        frame.add(
                canvas,
                BorderLayout.CENTER);

        frame.setDefaultCloseOperation(
                JFrame.DISPOSE_ON_CLOSE);

        Dimension screen =
                Toolkit.getDefaultToolkit()
                .getScreenSize();

        frame.setSize(

                Math.min(1500, screen.width - 50),

                Math.min(1120, screen.height - 80)
        );

        frame.setMinimumSize(
                new Dimension(900, 680));

        frame.setLocationRelativeTo(null);

        frame.setVisible(true);
    }

    // ==========================================
    // REUSABLE DEFAULT IMAGE EXPORT
    // ==========================================

    public static Path exportDefault(Data data)
            throws IOException {

        return new DashboardCanvas(data)

                .exportPng(

                        VISUALS.resolve(

                                "alu_pin_access_dashboard.png"
                        )
                );
    }

    // ==========================================
    // MAIN APPLICATION
    // ==========================================

    public static void main(String[] args)
            throws Exception {

        System.out.println(
                "==========================================");

        System.out.println(
                "SILICONROUTE V16 - PIN ACCESS VISUALIZER");

        System.out.println(
                "DAY 17 - STEP 7");

        System.out.println(
                "==========================================");

        Data data = loadData();

        System.out.println(
                "\n==========================================");

        System.out.println(
                "ACTUAL ALU VISUALIZATION REFERENCE");

        System.out.println(
                "==========================================");

        System.out.println("PHYSICAL GATES: 119");

        System.out.println("ELECTRICAL NETS: 130");

        System.out.println("PHYSICAL PINS: 375");

        System.out.println(

                "INITIAL CONNECTIVITY: "

                + percentage(
                        data.before().connectivity()));

        System.out.println(

                "OPTIMIZED CONNECTIVITY: "

                + percentage(
                        data.after().connectivity()));

        System.out.println(

                "CONNECTED SINKS: "

                + data.after().connectedSinks()

                + " / 245");

        System.out.println(

                "RECOVERED SINKS: "

                + data.recoveredSinks());

        System.out.println(

                "FULLY ROUTED NETS: "

                + data.after().fullyRoutedNets()

                + " / 130");

        System.out.println(

                "USED OVER-CELL NODES: "

                + data.after().overCellWireNodes());

        System.out.println(

                "TRANSACTIONS: "

                + data.totalTransactions());

        System.out.println(

                "SHORT CIRCUITS: "

                + data.after().shortCircuits());

        System.out.println(

                "INTEGRITY ERRORS: "

                + data.after().errors().size());

        System.out.println(
                "INDEPENDENT ROUTING AUDIT: PASSED");

        System.out.println(
                "INTERACTIVE MULTILAYER VIEW: READY");

        System.out.println(
                "RESOURCE HEATMAP: READY");

        System.out.println(
                "CONVERGENCE CHART: READY");

        System.out.println(
                "NET HIGHLIGHTING: READY");

        System.out.println(
                "PNG EXPORT: READY - 2400 x 1800");

        System.out.println(
                "ACTUAL 74.2857% ALU REFERENCE: MATCHED");

        System.out.println(
                "DAY 17 STEP 7 READY FOR GUI VERIFICATION!");

        System.out.println(
                "NEXT: PinAccessOptimizationTest.java");

        SwingUtilities.invokeLater(

                () -> showDashboard(data)
        );
    }
}