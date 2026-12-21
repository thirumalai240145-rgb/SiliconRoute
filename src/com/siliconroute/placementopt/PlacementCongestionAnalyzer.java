package com.siliconroute.placementopt;

import java.io.IOException;

import java.nio.file.Files;
import java.nio.file.Path;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

import com.siliconroute.eda.YosysCell.BitRef;
import com.siliconroute.eda.YosysDesign;
import com.siliconroute.eda.YosysNetlistImporter;

import com.siliconroute.realrouting.RoutingConfig;
import com.siliconroute.realrouting.RoutingGrid;
import com.siliconroute.realrouting.RoutingNet;
import com.siliconroute.realrouting.RoutingPin;
import com.siliconroute.realrouting.RoutingPin.GridPoint;
import com.siliconroute.realrouting.RoutingPin.PinKey;

import com.siliconroute.realrouting.MultiLayerRouter;
import com.siliconroute.realrouting.MultiLayerRouter.DesignRoutingResult;

import com.siliconroute.realrouting.PhysicalNetlistBuilder;
import com.siliconroute.realrouting.PhysicalNetlistBuilder.PhysicalNetlist;

public final class PlacementCongestionAnalyzer {

    public static final String VERSION = "V15";

    private static final Path EDA_DIRECTORY = Path.of(

            System.getProperty("user.home"),

            "Documents",

            "SiliconRoute_EDA"
    );

    private static final Path SOURCE_DIRECTORY =

            EDA_DIRECTORY.resolve("negotiated_reports");

    private static final Path REPORT_DIRECTORY =

            EDA_DIRECTORY.resolve("placement_congestion_reports");

    private static int passedTests;

    // ==========================================
    // ANALYSIS CONFIGURATION
    // ==========================================

    public record Options(

            int tileSize,

            int neighborhoodRadius

    ) {

        public Options {

            if (tileSize < 1

                    || neighborhoodRadius < 0

                    || neighborhoodRadius > 32) {

                throw new IllegalArgumentException(

                        "Invalid placement analysis configuration"
                );
            }
        }

        public static Options createDefault() {

            return new Options(8, 4);
        }
    }

    private final Options options;

    public PlacementCongestionAnalyzer() {

        this(Options.createDefault());
    }

    public PlacementCongestionAnalyzer(Options options) {

        this.options = java.util.Objects.requireNonNull(options);
    }

    // ==========================================
    // RESOURCE HISTORY MODEL
    // ==========================================

    public record Resource(

            int historicalCost,

            int observations,

            int peakDemand,

            int finalDemand

    ) {

        public Resource {

            if (historicalCost < 0

                    || observations < 0

                    || peakDemand < 0

                    || finalDemand < 0) {

                throw new IllegalArgumentException(

                        "Negative congestion resource value"
                );
            }
        }

        public int excessDemand() {

            return Math.max(0, finalDemand - 1);
        }

        public boolean overused() {

            return finalDemand > 1;
        }
    }

    // ==========================================
    // PHYSICAL ROUTING AUDIT MODELS
    // ==========================================

    private record PathKey(

            BitRef bit,

            int pathIndex

    ) {
    }

    private record EdgeKey(

            BitRef bit,

            GridPoint first,

            GridPoint second

    ) {
    }

    private record FailedKey(

            String electricalNet,

            String identity,

            GridPoint location

    ) {
    }

    public record NetPressure(

            String electricalNet,

            String netName,

            int fanout,

            long hpwl,

            int connectedSinks,

            int failedSinks,

            long wireLength,

            long vias,

            double pressureScore

    ) {
    }

    private record RoutingAudit(

            Map<GridPoint, BitRef> owners,

            Set<PinKey> failedPins,

            Set<FailedKey> failedRows,

            Map<BitRef, NetPressure> netMetrics,

            int connectedSinks,

            int failedSinks,

            int completeNets,

            long wireLength,

            long vias

    ) {

        private RoutingAudit {

            owners = Map.copyOf(owners);

            failedPins = Set.copyOf(failedPins);

            failedRows = Set.copyOf(failedRows);

            netMetrics = Map.copyOf(netMetrics);
        }
    }

    // ==========================================
    // CONGESTION PRESSURE MODEL
    // ==========================================

    public record Pressure(

            int capacity,

            int blockedNodes,

            int occupiedNodes,

            long temporaryDemand,

            int overusedNodes,

            long excessDemand,

            long historicalCost,

            int resourceRecords,

            int maximumDemand,

            int pins,

            int sinkPins,

            int failedPins,

            int gateAnchors,

            double score

    ) {
    }

    private static final class Counter {

        int capacity;

        int blockedNodes;

        int occupiedNodes;

        long temporaryDemand;

        int overusedNodes;

        long excessDemand;

        long historicalCost;

        int resourceRecords;

        int maximumDemand;

        int pins;

        int sinkPins;

        int failedPins;

        int gateAnchors;

        void addPoint(

                boolean blocked,

                boolean occupied,

                Resource resource) {

            if (blocked) {

                blockedNodes++;

            } else {

                capacity++;
            }

            if (occupied) {

                occupiedNodes++;
            }

            if (resource != null) {

                resourceRecords++;

                temporaryDemand += resource.finalDemand();

                historicalCost += resource.historicalCost();

                maximumDemand = Math.max(

                        maximumDemand,

                        resource.peakDemand()
                );

                if (resource.overused()) {

                    overusedNodes++;

                    excessDemand += resource.excessDemand();
                }
            }
        }

        void addPin(

                RoutingPin pin,

                boolean failed) {

            pins++;

            if (pin.isSink()) {

                sinkPins++;

                if (failed) {

                    failedPins++;
                }
            }
        }

        Pressure freeze() {

            return new Pressure(

                    capacity,

                    blockedNodes,

                    occupiedNodes,

                    temporaryDemand,

                    overusedNodes,

                    excessDemand,

                    historicalCost,

                    resourceRecords,

                    maximumDemand,

                    pins,

                    sinkPins,

                    failedPins,

                    gateAnchors,

                    pressureScore(

                            capacity,

                            occupiedNodes,

                            overusedNodes,

                            excessDemand,

                            historicalCost,

                            failedPins,

                            sinkPins
                    )
            );
        }
    }

    // ==========================================
    // TILE AND LAYER STATISTICS
    // ==========================================

    public record TilePressure(

            String tileId,

            int x,

            int y,

            int width,

            int height,

            Pressure pressure

    ) {
    }

    public record LayerPressure(

            int layer,

            Pressure pressure

    ) {
    }

    // ==========================================
    // CELL CONGESTION MODEL
    // ==========================================

    public record CellPressure(

            String instanceName,

            double anchorX,

            double anchorY,

            int minimumPinX,

            int minimumPinY,

            int maximumPinX,

            int maximumPinY,

            int pinCount,

            int ownSinkPins,

            int ownFailedSinks,

            int incidentNets,

            int incidentSinkCount,

            int incidentFailedSinks,

            long incidentHPWL,

            Pressure neighborhood,

            double score

    ) {
    }

    public record PinPressure(

            String identity,

            String owner,

            String pinName,

            String electricalNet,

            boolean external,

            boolean sink,

            boolean failed,

            int x,

            int y,

            int layer

    ) {
    }

    // ==========================================
    // COMPLETE ANALYSIS RESULT
    // ==========================================

    public record Result(

            String module,

            int width,

            int height,

            int layers,

            int gates,

            int electricalNets,

            int physicalPins,

            int connectedSinks,

            int failedSinks,

            int completeNets,

            long wireLength,

            long vias,

            int historicalResourceRecords,

            int tileSize,

            int neighborhoodRadius,

            List<TilePressure> tiles,

            List<LayerPressure> layerStatistics,

            List<CellPressure> cells,

            List<NetPressure> nets,

            List<PinPressure> pins,

            double elapsedMilliseconds

    ) {

        public Result {

            tiles = List.copyOf(tiles);

            layerStatistics = List.copyOf(layerStatistics);

            cells = List.copyOf(cells);

            nets = List.copyOf(nets);

            pins = List.copyOf(pins);
        }

        public double connectivityPercentage() {

            int total = connectedSinks + failedSinks;

            return total == 0

                    ? 100.0

                    : connectedSinks * 100.0 / total;
        }

        public long totalCapacity() {

            return tiles.stream()

                    .mapToLong(

                            tile -> tile.pressure().capacity()
                    )

                    .sum();
        }

        public long totalOverusedNodes() {

            return tiles.stream()

                    .mapToLong(

                            tile -> tile.pressure().overusedNodes()
                    )

                    .sum();
        }

        public long totalExcessDemand() {

            return tiles.stream()

                    .mapToLong(

                            tile -> tile.pressure().excessDemand()
                    )

                    .sum();
        }
    }

    // ==========================================
    // PRESSURE SCORING FUNCTIONS
    // ==========================================

    private static double ratio(

            double numerator,

            double denominator) {

        if (denominator <= 0) {

            return 0;
        }

        return Math.max(

                0,

                Math.min(1.0, numerator / denominator)
        );
    }

    private static double pressureScore(

            int capacity,

            int occupied,

            int overused,

            long excess,

            long historical,

            int failed,

            int sinks) {

        return 100.0 * (

                0.30 * ratio(overused, capacity)

                + 0.25 * ratio(excess, capacity)

                + 0.20 * ratio(historical, capacity * 500.0)

                + 0.15 * ratio(failed, sinks)

                + 0.10 * ratio(occupied, capacity)
        );
    }

    private static double cellScore(

            Pressure local,

            int ownFailed,

            int ownSinks,

            int incidentFailed,

            int incidentSinks) {

        return 0.60 * local.score()

                + 25.0 * ratio(incidentFailed, incidentSinks)

                + 15.0 * ratio(ownFailed, ownSinks);
    }

    // ==========================================
    // CSV INPUT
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

                    "Empty CSV file: " + file
            );
        }

        List<String> headers = rows.get(0);

        List<Map<String, String>> result = new ArrayList<>();

        for (int i = 1; i < rows.size(); i++) {

            List<String> values = rows.get(i);

            if (values.size() != headers.size()) {

                throw new IOException(

                        "CSV column count mismatch: " + file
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

            result.add(Map.copyOf(record));
        }

        return List.copyOf(result);
    }

    private static Map<String, String> readSummary(Path file)

            throws IOException {

        Map<String, String> result = new HashMap<>();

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

            String key) {

        String value = row.get(key);

        if (value == null) {

            throw new IllegalArgumentException(

                    "Missing report field: " + key
            );
        }

        return value;
    }

    private static int number(

            Map<String, String> row,

            String key) {

        return Integer.parseInt(

                required(row, key).trim()
        );
    }

    private static long longNumber(

            Map<String, String> row,

            String key) {

        return Long.parseLong(

                required(row, key).trim()
        );
    }

    private static GridPoint point(

            Map<String, String> row) {

        return new GridPoint(

                number(row, "X"),

                number(row, "Y"),

                number(row, "Layer")
        );
    }

    // ==========================================
    // GEOMETRY VALIDATION
    // ==========================================

    private static boolean validPoint(

            RoutingConfig config,

            GridPoint point) {

        return config.isValidNode(

                point.x(),

                point.y(),

                point.layer()
        );
    }

    private static boolean legalStep(

            RoutingConfig config,

            GridPoint a,

            GridPoint b) {

        return config.canMove(

                a.x(),

                a.y(),

                a.layer(),

                b.x(),

                b.y(),

                b.layer()
        );
    }

    private static final Comparator<GridPoint> POINT_ORDER =

            Comparator.comparingInt(GridPoint::layer)

                    .thenComparingInt(GridPoint::x)

                    .thenComparingInt(GridPoint::y);

    private static EdgeKey edge(

            BitRef bit,

            GridPoint a,

            GridPoint b) {

        return POINT_ORDER.compare(a, b) <= 0

                ? new EdgeKey(bit, a, b)

                : new EdgeKey(bit, b, a);
    }

    private static Set<GridPoint> reachable(

            Map<GridPoint, Set<GridPoint>> graph,

            GridPoint driver) {

        Set<GridPoint> visited = new HashSet<>();

        ArrayDeque<GridPoint> queue = new ArrayDeque<>();

        visited.add(driver);

        queue.add(driver);

        while (!queue.isEmpty()) {

            GridPoint current = queue.removeFirst();

            for (GridPoint next : graph.getOrDefault(

                    current,

                    Set.of())) {

                if (visited.add(next)) {

                    queue.addLast(next);
                }
            }
        }

        return visited;
    }

    // ==========================================
    // INDEPENDENT LEGAL ROUTE RECONSTRUCTION
    // ==========================================

    private static RoutingAudit auditRoutes(

            PhysicalNetlist netlist,

            Path source) throws IOException {

        RoutingConfig config = netlist.getConfig();

        RoutingGrid staticGrid =

                RoutingGrid.fromPhysicalNetlist(netlist);

        RoutingGrid replayGrid =

                RoutingGrid.fromPhysicalNetlist(netlist);

        Map<String, BitRef> bitIndex = new HashMap<>();

        for (BitRef bit : netlist.getNetIndex().keySet()) {

            bitIndex.put(bit.toString(), bit);
        }

        Map<PathKey, TreeMap<Integer, GridPoint>> paths =

                new LinkedHashMap<>();

        for (var row : readCSV(

                source.resolve(

                        "alu_negotiated_final_routes.csv"

                ))) {

            BitRef bit = bitIndex.get(

                    required(row, "Electrical_Net")
            );

            if (bit == null) {

                throw new IOException(

                        "Export references an unknown net"
                );
            }

            GridPoint point = point(row);

            if (!validPoint(config, point)

                    || !staticGrid.canTraverse(point, bit)) {

                throw new IOException(

                        "Exported route violates physical geometry"
                );
            }

            PathKey key = new PathKey(

                    bit,

                    number(row, "Path_Index")
            );

            TreeMap<Integer, GridPoint> ordered =

                    paths.computeIfAbsent(

                            key,

                            ignored -> new TreeMap<>()
                    );

            if (ordered.put(

                    number(row, "Point_Index"),

                    point) != null) {

                throw new IOException(

                        "Duplicate route point index"
                );
            }
        }

        Map<GridPoint, BitRef> owners = new HashMap<>();

        Map<BitRef, Map<GridPoint, Set<GridPoint>>> graphs =

                new HashMap<>();

        Map<BitRef, Set<EdgeKey>> edges = new HashMap<>();

        for (var entry : paths.entrySet()) {

            BitRef bit = entry.getKey().bit();

            List<GridPoint> path = new ArrayList<>();

            int expected = 0;

            for (var indexed : entry.getValue().entrySet()) {

                if (indexed.getKey() != expected++) {

                    throw new IOException(

                            "Non-contiguous route point indices"
                    );
                }

                path.add(indexed.getValue());
            }

            Map<GridPoint, Set<GridPoint>> graph =

                    graphs.computeIfAbsent(

                            bit,

                            ignored -> new HashMap<>()
                    );

            Set<EdgeKey> netEdges = edges.computeIfAbsent(

                    bit,

                    ignored -> new HashSet<>()
            );

            for (int i = 0; i < path.size(); i++) {

                GridPoint current = path.get(i);

                BitRef previousOwner = owners.putIfAbsent(

                        current,

                        bit
                );

                if (previousOwner != null

                        && !previousOwner.equals(bit)) {

                    throw new IOException(

                            "Cross-net short detected in final routes"
                    );
                }

                graph.computeIfAbsent(

                        current,

                        ignored -> new HashSet<>()
                );

                if (i > 0) {

                    GridPoint previous = path.get(i - 1);

                    if (!legalStep(config, previous, current)) {

                        throw new IOException(

                                "Illegal exported routing movement"
                        );
                    }

                    graph.get(current).add(previous);

                    graph.get(previous).add(current);

                    netEdges.add(edge(bit, previous, current));
                }
            }

            if (!replayGrid.reservePath(bit, path)) {

                throw new IOException(

                        "Exported route replay failed"
                );
            }
        }

        if (!owners.equals(replayGrid.getWireOwners())

                || !replayGrid.isValid()) {

            throw new IOException(

                    "Reconstructed grid ownership mismatch"
            );
        }

        // Verify actual driver-to-sink connectivity.

        Set<PinKey> failedPins = new HashSet<>();

        Set<FailedKey> failedRows = new HashSet<>();

        Map<BitRef, NetPressure> netMetrics =

                new LinkedHashMap<>();

        int connected = 0;

        int failed = 0;

        int complete = 0;

        long totalWire = 0;

        long totalVias = 0;

        for (RoutingNet net : netlist.getNetIndex().values()) {

            BitRef bit = net.getBit();

            Map<GridPoint, Set<GridPoint>> graph =

                    graphs.getOrDefault(bit, Map.of());

            int netConnected = 0;

            int netFailed = 0;

            if (net.isRoutable()) {

                GridPoint driver = net.getPrimaryDriver()

                        .orElseThrow()

                        .getLocation();

                Set<GridPoint> connectedPoints =

                        reachable(graph, driver);

                if (!connectedPoints.containsAll(graph.keySet())) {

                    throw new IOException(

                            "Disconnected wire fragment: "

                            + net.getName()
                    );
                }

                for (RoutingPin sink : net.getSinks()) {

                    if (connectedPoints.contains(

                            sink.getLocation())) {

                        netConnected++;

                    } else {

                        netFailed++;

                        failedPins.add(sink.getKey());

                        failedRows.add(

                                new FailedKey(

                                        bit.toString(),

                                        sink.getKey().toString(),

                                        sink.getLocation()
                                )
                        );
                    }
                }

                if (netFailed == 0) {

                    complete++;
                }

            } else if (!graph.isEmpty()) {

                throw new IOException(

                        "Unsupported net contains wires"
                );
            }

            Set<EdgeKey> netEdges = edges.getOrDefault(

                    bit,

                    Set.of()
            );

            long vias = netEdges.stream()

                    .filter(e ->

                            e.first().layer()

                                    != e.second().layer()
                    )

                    .count();

            long wire = netEdges.size() - vias;

            long hpwl = net.calculateHPWL();

            double score =

                    70.0 * ratio(

                            netFailed,

                            netConnected + netFailed
                    )

                    + 30.0 * ratio(

                            hpwl,

                            config.getGridWidth()

                            + config.getGridHeight()
                    );

            netMetrics.put(

                    bit,

                    new NetPressure(

                            bit.toString(),

                            net.getName(),

                            net.getFanOut(),

                            hpwl,

                            netConnected,

                            netFailed,

                            wire,

                            vias,

                            score
                    )
            );

            connected += netConnected;

            failed += netFailed;

            totalWire += wire;

            totalVias += vias;
        }

        return new RoutingAudit(

                owners,

                failedPins,

                failedRows,

                netMetrics,

                connected,

                failed,

                complete,

                totalWire,

                totalVias
        );
    }

    // ==========================================
    // REFERENCE REPORT VERIFICATION
    // ==========================================

    private static void verifyReference(

            PhysicalNetlist netlist,

            RoutingAudit audit,

            Path source) throws IOException {

        Map<String, String> summary = readSummary(

                source.resolve(

                        "alu_negotiated_summary.txt"
                )
        );

        if (!required(summary, "Module")

                    .equals(netlist.getModuleName())

                || number(summary, "Electrical nets")

                    != netlist.getNetCount()

                || number(summary, "Metal layers")

                    != netlist.getConfig().getLayerCount()

                || number(summary, "Final connected sinks")

                    != audit.connectedSinks()

                || number(summary, "Remaining disconnected sinks")

                    != audit.failedSinks()

                || number(summary, "Final complete nets")

                    != audit.completeNets()

                || longNumber(summary, "Final wire length")

                    != audit.wireLength()

                || longNumber(summary, "Final vias")

                    != audit.vias()

                || number(summary, "Total sinks")

                    != audit.connectedSinks() + audit.failedSinks()) {

            throw new IOException(

                    "V14 routing summary does not match "

                    + "reconstructed physical connectivity"
            );
        }

        Set<FailedKey> exportedFailed = new HashSet<>();

        for (var row : readCSV(

                source.resolve(

                        "alu_negotiated_failed_sinks.csv"

                ))) {

            FailedKey key = new FailedKey(

                    required(row, "Electrical_Net"),

                    required(row, "Sink_Identity"),

                    point(row)
            );

            if (!exportedFailed.add(key)) {

                throw new IOException(

                        "Duplicate exported failed sink"
                );
            }
        }

        if (!exportedFailed.equals(audit.failedRows())) {

            throw new IOException(

                    "Actual failed sink identities or locations differ"
            );
        }

        Map<String, NetPressure> index = new HashMap<>();

        for (NetPressure net : audit.netMetrics().values()) {

            index.put(net.electricalNet(), net);
        }

        Set<String> verified = new HashSet<>();

        for (var row : readCSV(

                source.resolve(

                        "alu_negotiated_net_comparison.csv"

                ))) {

            String bit = required(row, "Electrical_Net");

            NetPressure net = index.get(bit);

            if (net == null

                    || !verified.add(bit)

                    || number(row, "Global_Final_Connected")

                        != net.connectedSinks()

                    || number(row, "Final_Failed")

                        != net.failedSinks()

                    || longNumber(row, "Final_Wire_Length")

                        != net.wireLength()

                    || longNumber(row, "Final_Vias")

                        != net.vias()) {

                throw new IOException(

                        "Per-net routing report mismatch: " + bit
                );
            }
        }

        if (verified.size() != netlist.getNetCount()) {

            throw new IOException(

                    "Incomplete per-net reference verification"
            );
        }
    }

    // ==========================================
    // ACTUAL HISTORICAL CONGESTION IMPORT
    // ==========================================

    private static Map<GridPoint, Resource> loadResources(

            RoutingConfig config,

            Path source) throws IOException {

        Map<GridPoint, Resource> result = new HashMap<>();

        for (var row : readCSV(

                source.resolve(

                        "alu_negotiated_resource_history.csv"

                ))) {

            GridPoint point = point(row);

            if (!validPoint(config, point)) {

                throw new IOException(

                        "Resource outside routing grid"
                );
            }

            Resource resource = new Resource(

                    number(row, "Historical_Cost"),

                    number(row, "Overuse_Observations"),

                    number(row, "Peak_Demand"),

                    number(row, "Final_Temporary_Demand")
            );

            if (result.put(point, resource) != null) {

                throw new IOException(

                        "Duplicate congestion resource record"
                );
            }
        }

        List<Map<String, String>> convergence = readCSV(

                source.resolve(

                        "alu_negotiated_convergence.csv"
                )
        );

        if (convergence.isEmpty()) {

            throw new IOException(

                    "No negotiation convergence rounds"
            );
        }

        Map<String, String> last = convergence.get(

                convergence.size() - 1
        );

        long overused = result.values().stream()

                .filter(Resource::overused)

                .count();

        long excess = result.values().stream()

                .mapToLong(Resource::excessDemand)

                .sum();

        if (overused != number(last, "Overused_Nodes")

                || excess != longNumber(last, "Excess_Demand")) {

            throw new IOException(

                    "Historical congestion accounting mismatch"
            );
        }

        return Map.copyOf(result);
    }

    // ==========================================
    // MAIN PLACEMENT CONGESTION ANALYSIS
    // ==========================================

    public Result analyze(

            PhysicalNetlist netlist,

            Path source) throws IOException {

        long start = System.nanoTime();

        RoutingConfig config = netlist.getConfig();

        int width = config.getGridWidth();

        int height = config.getGridHeight();

        int layers = config.getLayerCount();

        RoutingGrid staticGrid =

                RoutingGrid.fromPhysicalNetlist(netlist);

        RoutingAudit audit = auditRoutes(netlist, source);

        verifyReference(netlist, audit, source);

        Map<GridPoint, Resource> resources =

                loadResources(config, source);

        // ======================================
        // CREATE SPATIAL CONGESTION TILES
        // ======================================

        int tileColumns =

                (width + options.tileSize() - 1)

                / options.tileSize();

        int tileRows =

                (height + options.tileSize() - 1)

                / options.tileSize();

        Counter[][] tileCounters =

                new Counter[tileRows][tileColumns];

        Counter[] layerCounters = new Counter[layers];

        for (int y = 0; y < tileRows; y++) {

            for (int x = 0; x < tileColumns; x++) {

                tileCounters[y][x] = new Counter();
            }
        }

        for (int layer = 0; layer < layers; layer++) {

            layerCounters[layer] = new Counter();
        }

        // ======================================
        // ANALYZE EVERY PHYSICAL ROUTING RESOURCE
        // ======================================

        for (int layer = 0; layer < layers; layer++) {

            for (int y = 0; y < height; y++) {

                for (int x = 0; x < width; x++) {

                    GridPoint point =

                            new GridPoint(x, y, layer);

                    boolean blocked = staticGrid.isBlocked(point);

                    boolean occupied =

                            audit.owners().containsKey(point);

                    Resource resource = resources.get(point);

                    Counter tile = tileCounters

                            [y / options.tileSize()]

                            [x / options.tileSize()];

                    tile.addPoint(

                            blocked,

                            occupied,

                            resource
                    );

                    layerCounters[layer].addPoint(

                            blocked,

                            occupied,

                            resource
                    );
                }
            }
        }

        // ======================================
        // PHYSICAL PIN AND CELL INVENTORY
        // ======================================

        Map<String, List<RoutingPin>> gatePins =

                new LinkedHashMap<>();

        Map<PinKey, RoutingPin> allPins =

                new LinkedHashMap<>();

        List<PinPressure> pinReports = new ArrayList<>();

        for (RoutingNet net : netlist.getNetIndex().values()) {

            for (RoutingPin pin : net.getPins()) {

                RoutingPin previous = allPins.putIfAbsent(

                        pin.getKey(),

                        pin
                );

                if (previous != null) {

                    if (!previous.equals(pin)) {

                        throw new IOException(

                                "Conflicting physical pin identity"
                        );
                    }

                    continue;
                }

                boolean failed = audit.failedPins()

                        .contains(pin.getKey());

                GridPoint location = pin.getLocation();

                tileCounters

                        [location.y() / options.tileSize()]

                        [location.x() / options.tileSize()]

                        .addPin(pin, failed);

                layerCounters[location.layer()]

                        .addPin(pin, failed);

                if (pin.isGatePin()) {

                    gatePins.computeIfAbsent(

                            pin.getOwnerName(),

                            ignored -> new ArrayList<>()

                    ).add(pin);
                }

                pinReports.add(

                        new PinPressure(

                                pin.getKey().toString(),

                                pin.getOwnerName(),

                                pin.getPinName(),

                                pin.getBit().toString(),

                                pin.isExternal(),

                                pin.isSink(),

                                failed,

                                location.x(),

                                location.y(),

                                location.layer()
                        )
                );
            }
        }

        if (allPins.size() != netlist.getPinCount()

                || gatePins.size() != netlist.getGateCount()) {

            throw new IOException(

                    "Physical gate/pin inventory mismatch"
            );
        }

        // ======================================
        // CELL-SPECIFIC NEIGHBORHOOD ANALYSIS
        // ======================================

        List<CellPressure> cells = new ArrayList<>();

        for (var entry : gatePins.entrySet()) {

            String instanceName = entry.getKey();

            List<RoutingPin> pins = entry.getValue();

            Set<GridPoint> neighborhood = new HashSet<>();

            Set<BitRef> incident = new HashSet<>();

            int minimumX = Integer.MAX_VALUE;

            int minimumY = Integer.MAX_VALUE;

            int maximumX = Integer.MIN_VALUE;

            int maximumY = Integer.MIN_VALUE;

            double sumX = 0;

            double sumY = 0;

            int ownSinks = 0;

            int ownFailed = 0;

            for (RoutingPin pin : pins) {

                GridPoint location = pin.getLocation();

                sumX += location.x();

                sumY += location.y();

                minimumX = Math.min(minimumX, location.x());

                minimumY = Math.min(minimumY, location.y());

                maximumX = Math.max(maximumX, location.x());

                maximumY = Math.max(maximumY, location.y());

                incident.add(pin.getBit());

                if (pin.isSink()) {

                    ownSinks++;

                    if (audit.failedPins().contains(pin.getKey())) {

                        ownFailed++;
                    }
                }

                // Unique Manhattan neighborhood across all layers.

                int radius = options.neighborhoodRadius();

                for (int dy = -radius; dy <= radius; dy++) {

                    for (int dx = -radius; dx <= radius; dx++) {

                        if (Math.abs(dx) + Math.abs(dy) > radius) {

                            continue;
                        }

                        int x = location.x() + dx;

                        int y = location.y() + dy;

                        if (x < 0 || x >= width

                                || y < 0 || y >= height) {

                            continue;
                        }

                        for (int layer = 0;

                                layer < layers;

                                layer++) {

                            neighborhood.add(

                                    new GridPoint(x, y, layer)
                            );
                        }
                    }
                }
            }

            double anchorX = sumX / pins.size();

            double anchorY = sumY / pins.size();

            tileCounters

                    [(int) anchorY / options.tileSize()]

                    [(int) anchorX / options.tileSize()]

                    .gateAnchors++;

            Counter local = new Counter();

            for (GridPoint location : neighborhood) {

                local.addPoint(

                        staticGrid.isBlocked(location),

                        audit.owners().containsKey(location),

                        resources.get(location)
                );
            }

            for (RoutingPin pin : pins) {

                local.addPin(

                        pin,

                        audit.failedPins().contains(pin.getKey())
                );
            }

            int incidentSinks = 0;

            int incidentFailed = 0;

            long incidentHPWL = 0;

            for (BitRef bit : incident) {

                NetPressure net = audit.netMetrics().get(bit);

                if (net != null) {

                    incidentSinks +=

                            net.connectedSinks()

                            + net.failedSinks();

                    incidentFailed += net.failedSinks();

                    incidentHPWL += net.hpwl();
                }
            }

            Pressure localPressure = local.freeze();

            double score = cellScore(

                    localPressure,

                    ownFailed,

                    ownSinks,

                    incidentFailed,

                    incidentSinks
            );

            cells.add(

                    new CellPressure(

                            instanceName,

                            anchorX,

                            anchorY,

                            minimumX,

                            minimumY,

                            maximumX,

                            maximumY,

                            pins.size(),

                            ownSinks,

                            ownFailed,

                            incident.size(),

                            incidentSinks,

                            incidentFailed,

                            incidentHPWL,

                            localPressure,

                            score
                    )
            );
        }

        cells.sort(

                Comparator.comparingDouble(

                        CellPressure::score

                ).reversed()

                .thenComparing(CellPressure::instanceName)
        );

        // ======================================
        // FINAL TILE RANKING
        // ======================================

        List<TilePressure> tiles = new ArrayList<>();

        for (int row = 0; row < tileRows; row++) {

            for (int column = 0;

                    column < tileColumns;

                    column++) {

                int x = column * options.tileSize();

                int y = row * options.tileSize();

                tiles.add(

                        new TilePressure(

                                "T" + column + "_" + row,

                                x,

                                y,

                                Math.min(

                                        options.tileSize(),

                                        width - x
                                ),

                                Math.min(

                                        options.tileSize(),

                                        height - y
                                ),

                                tileCounters[row][column].freeze()
                        )
                );
            }
        }

        tiles.sort(

                Comparator.comparingDouble(

                        (TilePressure tile) ->

                                tile.pressure().score()

                ).reversed()

                .thenComparing(TilePressure::tileId)
        );

        List<LayerPressure> layerReports = new ArrayList<>();

        for (int layer = 0; layer < layers; layer++) {

            layerReports.add(

                    new LayerPressure(

                            layer,

                            layerCounters[layer].freeze()
                    )
            );
        }

        List<NetPressure> netReports =

                new ArrayList<>(audit.netMetrics().values());

        netReports.sort(

                Comparator.comparingDouble(

                        NetPressure::pressureScore

                ).reversed()

                .thenComparing(NetPressure::electricalNet)
        );

        pinReports.sort(

                Comparator.comparing(PinPressure::identity)
        );

        return new Result(

                netlist.getModuleName(),

                width,

                height,

                layers,

                netlist.getGateCount(),

                netlist.getNetCount(),

                allPins.size(),

                audit.connectedSinks(),

                audit.failedSinks(),

                audit.completeNets(),

                audit.wireLength(),

                audit.vias(),

                resources.size(),

                options.tileSize(),

                options.neighborhoodRadius(),

                tiles,

                layerReports,

                cells,

                netReports,

                pinReports,

                (System.nanoTime() - start) / 1_000_000.0
        );
    }

    // ==========================================
    // SUMMARY AND CSV UTILITIES
    // ==========================================

    private static String format(double value) {

        return String.format(

                Locale.US,

                "%.4f",

                value
        );
    }

    private static String csv(Object... values) {

        StringBuilder result = new StringBuilder();

        for (int i = 0; i < values.length; i++) {

            if (i > 0) {

                result.append(',');
            }

            Object value = values[i];

            if (value instanceof Number

                    || value instanceof Boolean) {

                result.append(value);

            } else {

                result.append('"')

                        .append(

                                String.valueOf(value)

                                        .replace("\"", "\"\"")

                        )

                        .append('"');
            }
        }

        return result.append('\n').toString();
    }

    private static String summary(Result result) {

        StringBuilder report = new StringBuilder();

        report.append("""

                ==========================================

                SILICONROUTE V15 - PLACEMENT CONGESTION ANALYSIS

                DAY 16 - STEP 1

                ==========================================
                """);

        report.append("\nModule: ")

                .append(result.module());

        report.append("\nRouting grid: ")

                .append(result.width())

                .append(" x ")

                .append(result.height());

        report.append("\nMetal layers: ")

                .append(result.layers());

        report.append("\nPhysical gates: ")

                .append(result.gates());

        report.append("\nElectrical nets: ")

                .append(result.electricalNets());

        report.append("\nPhysical pins: ")

                .append(result.physicalPins());

        report.append("\nConnected sinks: ")

                .append(result.connectedSinks());

        report.append("\nDisconnected sinks: ")

                .append(result.failedSinks());

        report.append("\nComplete nets: ")

                .append(result.completeNets());

        report.append("\nReference connectivity: ")

                .append(format(result.connectivityPercentage()))

                .append("%");

        report.append("\nLegal wire length: ")

                .append(result.wireLength());

        report.append("\nLegal vias: ")

                .append(result.vias());

        report.append("\nResource history records: ")

                .append(result.historicalResourceRecords());

        report.append("\nTile size: ")

                .append(result.tileSize())

                .append(" x ")

                .append(result.tileSize());

        report.append("\nSpatial tiles: ")

                .append(result.tiles().size());

        report.append("\nAnalyzed cells: ")

                .append(result.cells().size());

        report.append("\nNonblocked routing nodes: ")

                .append(result.totalCapacity());

        report.append("\nTemporary overused nodes: ")

                .append(result.totalOverusedNodes());

        report.append("\nTemporary excess demand: ")

                .append(result.totalExcessDemand());

        report.append("\nPin neighborhood radius: ")

                .append(result.neighborhoodRadius());

        report.append("\n\nTOP 10 CELL CONGESTION PRIORITIES\n");

        report.append("------------------------------------------\n");

        int rank = 1;

        for (CellPressure cell : result.cells()) {

            if (rank > 10) {

                break;
            }

            report.append(rank++)

                    .append(". ")

                    .append(cell.instanceName())

                    .append(" | Score: ")

                    .append(format(cell.score()))

                    .append(" | Own failed sinks: ")

                    .append(cell.ownFailedSinks())

                    .append(" | Incident failed sinks: ")

                    .append(cell.incidentFailedSinks())

                    .append('\n');
        }

        report.append("\nTOP 10 CONGESTED TILES\n");

        report.append("------------------------------------------\n");

        rank = 1;

        for (TilePressure tile : result.tiles()) {

            if (rank > 10) {

                break;
            }

            report.append(rank++)

                    .append(". ")

                    .append(tile.tileId())

                    .append(" | Origin: (")

                    .append(tile.x())

                    .append(",")

                    .append(tile.y())

                    .append(") | Score: ")

                    .append(format(tile.pressure().score()))

                    .append(" | Overused nodes: ")

                    .append(tile.pressure().overusedNodes())

                    .append('\n');
        }

        report.append("\nLAYER PRESSURE\n");

        report.append("------------------------------------------\n");

        for (LayerPressure layer : result.layerStatistics()) {

            report.append("M")

                    .append(layer.layer() + 1)

                    .append(" | Occupied nodes: ")

                    .append(layer.pressure().occupiedNodes())

                    .append(" | Temporary overuse: ")

                    .append(layer.pressure().overusedNodes())

                    .append(" | Historical cost: ")

                    .append(layer.pressure().historicalCost())

                    .append('\n');
        }

        report.append("\nCell anchor: pin-coordinate centroid");

        report.append("\nPressure scores: heuristic priorities");

        report.append("\nTemporary overuse is not a legal-layout short");

        report.append("\nPlacement relocation: NOT PERFORMED");

        report.append("\nPrevious routing: PRESERVED");

        report.append("\nManufacturing sign-off: NOT PERFORMED");

        report.append("\nAnalysis time: ")

                .append(format(result.elapsedMilliseconds()))

                .append(" ms\n");

        return report.toString();
    }

    private static Path write(

            String filename,

            String content) throws IOException {

        Path file = REPORT_DIRECTORY.resolve(filename);

        Files.writeString(file, content);

        return file;
    }

    // ==========================================
    // SIX PLACEMENT ANALYSIS REPORTS
    // ==========================================

    public static List<Path> exportReports(Result result)

            throws IOException {

        Files.createDirectories(REPORT_DIRECTORY);

        List<Path> files = new ArrayList<>();

        // REPORT 1: MAIN ANALYSIS SUMMARY

        files.add(

                write(

                        "alu_placement_congestion_summary.txt",

                        summary(result)
                )
        );

        // REPORT 2: TILE CONGESTION MAP

        StringBuilder tiles = new StringBuilder(

                "Rank,Tile,X,Y,Width,Height,Capacity,"

                + "Blocked_Nodes,Occupied_Nodes,"

                + "Temporary_Demand,Overused_Nodes,"

                + "Excess_Demand,Historical_Cost,"

                + "Resource_Records,Peak_Demand,"

                + "Pins,Sink_Pins,Failed_Pins,"

                + "Gate_Anchors,Pressure_Score\n"
        );

        int rank = 1;

        for (TilePressure tile : result.tiles()) {

            Pressure p = tile.pressure();

            tiles.append(csv(

                    rank++,

                    tile.tileId(),

                    tile.x(),

                    tile.y(),

                    tile.width(),

                    tile.height(),

                    p.capacity(),

                    p.blockedNodes(),

                    p.occupiedNodes(),

                    p.temporaryDemand(),

                    p.overusedNodes(),

                    p.excessDemand(),

                    p.historicalCost(),

                    p.resourceRecords(),

                    p.maximumDemand(),

                    p.pins(),

                    p.sinkPins(),

                    p.failedPins(),

                    p.gateAnchors(),

                    p.score()
            ));
        }

        files.add(

                write(

                        "alu_placement_tile_congestion.csv",

                        tiles.toString()
                )
        );

        // REPORT 3: CELL CONGESTION PRIORITIES

        StringBuilder cells = new StringBuilder(

                "Rank,Instance_Name,Anchor_X,Anchor_Y,"

                + "Min_Pin_X,Min_Pin_Y,Max_Pin_X,Max_Pin_Y,"

                + "Pin_Count,Own_Sink_Count,Own_Failed_Sinks,"

                + "Incident_Nets,Incident_Sink_Count,"

                + "Incident_Failed_Sinks,Incident_HPWL,"

                + "Local_Capacity,Local_Occupied_Nodes,"

                + "Local_Overused_Nodes,Local_Excess_Demand,"

                + "Local_Historical_Cost,Local_Pressure,"

                + "Cell_Pressure_Score\n"
        );

        rank = 1;

        for (CellPressure cell : result.cells()) {

            Pressure p = cell.neighborhood();

            cells.append(csv(

                    rank++,

                    cell.instanceName(),

                    cell.anchorX(),

                    cell.anchorY(),

                    cell.minimumPinX(),

                    cell.minimumPinY(),

                    cell.maximumPinX(),

                    cell.maximumPinY(),

                    cell.pinCount(),

                    cell.ownSinkPins(),

                    cell.ownFailedSinks(),

                    cell.incidentNets(),

                    cell.incidentSinkCount(),

                    cell.incidentFailedSinks(),

                    cell.incidentHPWL(),

                    p.capacity(),

                    p.occupiedNodes(),

                    p.overusedNodes(),

                    p.excessDemand(),

                    p.historicalCost(),

                    p.score(),

                    cell.score()
            ));
        }

        files.add(

                write(

                        "alu_cell_congestion_ranking.csv",

                        cells.toString()
                )
        );

        // REPORT 4: ELECTRICAL NET PLACEMENT PRESSURE

        StringBuilder nets = new StringBuilder(

                "Rank,Electrical_Net,Net_Name,Fanout,HPWL,"

                + "Connected_Sinks,Failed_Sinks,"

                + "Wire_Length,Vias,Pressure_Score\n"
        );

        rank = 1;

        for (NetPressure net : result.nets()) {

            nets.append(csv(

                    rank++,

                    net.electricalNet(),

                    net.netName(),

                    net.fanout(),

                    net.hpwl(),

                    net.connectedSinks(),

                    net.failedSinks(),

                    net.wireLength(),

                    net.vias(),

                    net.pressureScore()
            ));
        }

        files.add(

                write(

                        "alu_net_placement_pressure.csv",

                        nets.toString()
                )
        );

        // REPORT 5: LAYER CONGESTION ANALYSIS

        StringBuilder layers = new StringBuilder(

                "Layer,Capacity,Blocked_Nodes,Occupied_Nodes,"

                + "Temporary_Demand,Overused_Nodes,"

                + "Excess_Demand,Historical_Cost,"

                + "Resource_Records,Peak_Demand,"

                + "Pins,Failed_Pins,Pressure_Score\n"
        );

        for (LayerPressure layer : result.layerStatistics()) {

            Pressure p = layer.pressure();

            layers.append(csv(

                    "M" + (layer.layer() + 1),

                    p.capacity(),

                    p.blockedNodes(),

                    p.occupiedNodes(),

                    p.temporaryDemand(),

                    p.overusedNodes(),

                    p.excessDemand(),

                    p.historicalCost(),

                    p.resourceRecords(),

                    p.maximumDemand(),

                    p.pins(),

                    p.failedPins(),

                    p.score()
            ));
        }

        files.add(

                write(

                        "alu_placement_layer_pressure.csv",

                        layers.toString()
                )
        );

        // REPORT 6: PHYSICAL PIN MAP

        StringBuilder pins = new StringBuilder(

                "Pin_Identity,Owner,Pin_Name,Electrical_Net,"

                + "External,Sink,Failed,X,Y,Layer\n"
        );

        for (PinPressure pin : result.pins()) {

            pins.append(csv(

                    pin.identity(),

                    pin.owner(),

                    pin.pinName(),

                    pin.electricalNet(),

                    pin.external(),

                    pin.sink(),

                    pin.failed(),

                    pin.x(),

                    pin.y(),

                    pin.layer()
            ));
        }

        files.add(

                write(

                        "alu_placement_pin_map.csv",

                        pins.toString()
                )
        );

        return List.copyOf(files);
    }

    // ==========================================
    // PREVIOUS REPORT INTEGRITY
    // ==========================================

    private static Map<String, String> sourceChecksums()

            throws IOException {

        List<String> names = List.of(

                "alu_negotiated_summary.txt",

                "alu_negotiated_final_routes.csv",

                "alu_negotiated_failed_sinks.csv",

                "alu_negotiated_net_comparison.csv",

                "alu_negotiated_resource_history.csv",

                "alu_negotiated_convergence.csv"
        );

        Map<String, String> snapshot =

                new LinkedHashMap<>();

        try {

            for (String name : names) {

                MessageDigest digest =

                        MessageDigest.getInstance("SHA-256");

                byte[] bytes = Files.readAllBytes(

                        SOURCE_DIRECTORY.resolve(name)
                );

                snapshot.put(

                        name,

                        HexFormat.of().formatHex(

                                digest.digest(bytes)
                        )
                );
            }

        } catch (NoSuchAlgorithmException exception) {

            throw new IOException(exception);
        }

        return Map.copyOf(snapshot);
    }

    // ==========================================
    // TEST UTILITIES
    // ==========================================

    private static void check(

            String name,

            boolean condition) {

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

    private static void syntheticTests() {

        check(

                "Default tile configuration",

                Options.createDefault().tileSize() == 8
        );

        check(

                "Default neighborhood radius",

                Options.createDefault().neighborhoodRadius() == 4
        );

        boolean rejected = false;

        try {

            new Options(0, 4);

        } catch (IllegalArgumentException exception) {

            rejected = true;
        }

        check("Invalid tile dimensions rejected", rejected);

        check(

                "Empty region has zero congestion pressure",

                pressureScore(100, 0, 0, 0, 0, 0, 0) == 0
        );

        check(

                "Resource overuse increases placement pressure",

                pressureScore(100, 20, 10, 15, 100, 0, 10)

                    > pressureScore(100, 20, 0, 0, 100, 0, 10)
        );

        check(

                "Failed pins increase placement pressure",

                pressureScore(100, 20, 10, 10, 100, 5, 10)

                    > pressureScore(100, 20, 10, 10, 100, 0, 10)
        );

        check(

                "Zero-capacity region handled safely",

                Double.isFinite(

                        pressureScore(0, 0, 0, 0, 0, 0, 0)
                )
        );

        check(

                "Pressure remains within normalized range",

                pressureScore(

                        100,

                        1000,

                        1000,

                        10000,

                        1000000,

                        100,

                        10

                ) <= 100.000001
        );
    }

    // ==========================================
    // MAIN PROGRAM
    // ==========================================

    public static void main(String[] args)

            throws IOException {

        passedTests = 0;

        long totalStart = System.nanoTime();

        System.out.println(

                "=========================================="
        );

        System.out.println(

                "SILICONROUTE V15 - PLACEMENT CONGESTION ANALYZER"
        );

        System.out.println(

                "DAY 16 - STEP 1"
        );

        System.out.println(

                "=========================================="
        );

        // ======================================
        // PHASE 1: SYNTHETIC TESTS
        // ======================================

        System.out.println(

                "\nPHASE 1: CONGESTION PRESSURE TESTS"
        );

        syntheticTests();

        // ======================================
        // PHASE 2: PROTECT V14 REPORTS
        // ======================================

        System.out.println(

                "\nPHASE 2: V14 SOURCE REPORT VERIFICATION"
        );

        Map<String, String> initialChecksums =

                sourceChecksums();

        check(

                "All six V14 source reports captured",

                initialChecksums.size() == 6
        );

        // ======================================
        // PHASE 3: RECONSTRUCT ALU PHYSICAL MODEL
        // ======================================

        System.out.println(

                "\nPHASE 3: ACTUAL ALU PHYSICAL GEOMETRY"
        );

        YosysDesign alu =

                new YosysNetlistImporter()

                        .importNetlist(

                                EDA_DIRECTORY.resolve(

                                        "alu_4bit.json"
                                )
                        );

        // Reproduce the original physical configuration.

        DesignRoutingResult baseline =

                new MultiLayerRouter().route(alu);

        RoutingConfig config = baseline.getNetlist()

                .getConfig()

                .withLayerCount(4)

                .withSearchLimits(250000, 4);

        PhysicalNetlist netlist =

                PhysicalNetlistBuilder.build(

                        alu,

                        config
                );

        check(

                "119 physical gates reconstructed",

                netlist.getGateCount() == 119
        );

        check(

                "130 electrical nets reconstructed",

                netlist.getNetCount() == 130
        );

        check(

                "375 physical pins reconstructed",

                netlist.getPinCount() == 375
        );

        check(

                "Four metal layers reconstructed",

                config.getLayerCount() == 4
        );

        // ======================================
        // PHASE 4: ACTUAL CONGESTION ANALYSIS
        // ======================================

        System.out.println(

                "\nPHASE 4: ACTUAL ALU CONGESTION ANALYSIS"
        );

        System.out.println(

                "Replaying V14 final legal routes..."
        );

        PlacementCongestionAnalyzer analyzer =

                new PlacementCongestionAnalyzer();

        Result result = analyzer.analyze(

                netlist,

                SOURCE_DIRECTORY
        );

        check(

                "Actual 113 connected sinks verified by graph traversal",

                result.connectedSinks() == 113
        );

        check(

                "Actual 132 disconnected sinks verified",

                result.failedSinks() == 132
        );

        check(

                "Actual 46.1224 percent ALU reference verified",

                format(result.connectivityPercentage())

                        .equals("46.1224")
        );

        check(

                "Actual 39 complete nets verified",

                result.completeNets() == 39
        );

        check(

                "Actual 2851 wire length verified",

                result.wireLength() == 2851
        );

        check(

                "Actual 314 vias verified",

                result.vias() == 314
        );

        check(

                "7509 actual resource history records imported",

                result.historicalResourceRecords() == 7509
        );

        check(

                "1337 temporary overused nodes verified",

                result.totalOverusedNodes() == 1337
        );

        check(

                "1380 temporary excess demand verified",

                result.totalExcessDemand() == 1380
        );

        // ======================================
        // PHASE 5: SPATIAL ACCOUNTING TESTS
        // ======================================

        System.out.println(

                "\nPHASE 5: SPATIAL ACCOUNTING TESTS"
        );

        long totalGridNodes =

                (long) result.width()

                * result.height()

                * result.layers();

        long countedNodes = result.tiles().stream()

                .mapToLong(

                        tile ->

                                (long) tile.pressure().capacity()

                                + tile.pressure().blockedNodes()
                )

                .sum();

        check(

                "Every routing grid node accounted for",

                countedNodes == totalGridNodes
        );

        check(

                "All 119 cells ranked",

                result.cells().size() == 119
        );

        check(

                "All 130 electrical nets ranked",

                result.nets().size() == 130
        );

        check(

                "All 375 physical pins exported to analysis model",

                result.pins().size() == 375
        );

        check(

                "All 18 external terminals preserved",

                result.pins().stream()

                        .filter(PinPressure::external)

                        .count() == 18
        );

        check(

                "Every cell assigned to a spatial tile",

                result.tiles().stream()

                        .mapToInt(

                                tile -> tile.pressure().gateAnchors()
                        )

                        .sum() == 119
        );

        check(

                "All physical pins accounted for in tiles",

                result.tiles().stream()

                        .mapToInt(

                                tile -> tile.pressure().pins()
                        )

                        .sum() == 375
        );

        check(

                "All failed sink positions accounted for",

                result.tiles().stream()

                        .mapToInt(

                                tile -> tile.pressure().failedPins()
                        )

                        .sum() == 132
        );

        check(

                "All historical resource nodes accounted for",

                result.tiles().stream()

                        .mapToInt(

                                tile -> tile.pressure().resourceRecords()
                        )

                        .sum() == result.historicalResourceRecords()
        );

        check(

                "Four layer-wise pressure records generated",

                result.layerStatistics().size() == 4
        );

        check(

                "Layer and tile congestion accounting agree",

                result.layerStatistics().stream()

                        .mapToLong(

                                layer -> layer.pressure().overusedNodes()
                        )

                        .sum() == result.totalOverusedNodes()
        );

        check(

                "All cell scores finite and normalized",

                result.cells().stream()

                        .allMatch(

                                cell -> Double.isFinite(cell.score())

                                        && cell.score() >= 0

                                        && cell.score() <= 100.000001
                        )
        );

        boolean sorted = true;

        for (int i = 1; i < result.cells().size(); i++) {

            if (result.cells().get(i).score()

                    > result.cells().get(i - 1).score()) {

                sorted = false;
            }
        }

        check(

                "Cell congestion ranking descending",

                sorted
        );

        check(

                "Net-level connectivity matches reconstructed routes",

                result.nets().stream()

                        .mapToInt(NetPressure::connectedSinks)

                        .sum() == 113
        );

        boolean immutable = false;

        try {

            result.cells().clear();

        } catch (UnsupportedOperationException exception) {

            immutable = true;
        }

        check(

                "Cell congestion result collection immutable",

                immutable
        );

        // ======================================
        // PHASE 6: EXPORT SIX REPORTS
        // ======================================

        System.out.println(

                "\nPHASE 6: PLACEMENT ANALYSIS REPORT EXPORT"
        );

        List<Path> exports = exportReports(result);

        check(

                "Six placement congestion reports exported",

                exports.size() == 6
        );

        boolean filesValid = true;

        for (Path file : exports) {

            if (!Files.isRegularFile(file)

                    || Files.size(file) == 0) {

                filesValid = false;
            }

            System.out.println(

                    "EXPORTED: " + file.getFileName()
            );
        }

        check(

                "All exported placement reports contain data",

                filesValid
        );

        check(

                "V14 source reports remain byte-for-byte unchanged",

                sourceChecksums().equals(initialChecksums)
        );

        // ======================================
        // FINAL SUMMARY
        // ======================================

        System.out.println(summary(result));

        System.out.println(

                "=========================================="
        );

        System.out.println(

                "ALL " + passedTests

                    + " PLACEMENT CONGESTION TESTS PASSED!"
        );

        System.out.println(

                "=========================================="
        );

        System.out.println(

                "119 ALU CELL NEIGHBORHOODS ANALYZED!"
        );

        System.out.println(

                "130 ELECTRICAL NET PRESSURES ANALYZED!"
        );

        System.out.println(

                "7509 HISTORICAL RESOURCE RECORDS VERIFIED!"
        );

        System.out.println(

                "ACTUAL 46.1224% ALU REFERENCE VERIFIED!"
        );

        System.out.println(

                "CELL CONGESTION RANKING: READY"
        );

        System.out.println(

                "SPATIAL CONGESTION ANALYSIS: READY"
        );

        System.out.println(

                "PLACEMENT RELOCATION: NOT PERFORMED"
        );

        System.out.println(

                "PREVIOUS V14 REPORTS: PRESERVED"
        );

        System.out.println(

                "REPORT DIRECTORY: " + REPORT_DIRECTORY
        );

        System.out.println(

                "TOTAL EXECUTION TIME: "

                + format(

                        (System.nanoTime() - totalStart)

                        / 1_000_000_000.0
                )

                + " seconds"
        );

        System.out.println(

                "DAY 16 STEP 1 COMPLETE!"
        );

        System.out.println(

                "NEXT: PlacementCostModel.java"
        );

        System.out.println(

                "=========================================="
        );
    }
}