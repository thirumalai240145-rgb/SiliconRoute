package com.siliconroute.timing;

import java.nio.file.Files;
import java.nio.file.Path;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import com.siliconroute.eda.YosysCell.BitRef;
import com.siliconroute.eda.YosysNetlistImporter;

import com.siliconroute.realrouting.PhysicalNetlistBuilder;
import com.siliconroute.realrouting.PhysicalNetlistBuilder.PhysicalNetlist;
import com.siliconroute.realrouting.RoutingPin;
import com.siliconroute.realrouting.RoutingPin.PinKey;

import com.siliconroute.closure.RoutingClosureValidator;

public final class TimingGraph {

    private static final Path ROOT = Path.of(
            System.getProperty("user.home"),
            "Documents",
            "SiliconRoute_EDA"
    );

    private static final Path OUTPUT =
            ROOT.resolve("timing_graph_reports");

    private static int passedTests = 0;

    // ==========================================
    // TIMING NODE TYPES
    // ==========================================

    public enum NodeType {

        PRIMARY_INPUT,

        PRIMARY_OUTPUT,

        CELL_INPUT,

        CELL_OUTPUT
    }

    // ==========================================
    // TIMING ARC TYPES
    // ==========================================

    public enum ArcType {

        CELL,

        NET
    }

    // ==========================================
    // PHYSICAL ROUTE STATUS
    // ==========================================

    public enum RouteStatus {

        CONNECTED_IN_V17,

        OPEN_IN_V17,

        NOT_CHECKED,

        NOT_APPLICABLE
    }

    // ==========================================
    // TIMING NODE
    // ==========================================

    public record Node(

            PinKey key,

            RoutingPin pin,

            NodeType type,

            String gateType,

            String ownerName

    ) {

        public String name() {

            return pin.getDisplayName();
        }

        public boolean isPrimaryInput() {

            return type == NodeType.PRIMARY_INPUT;
        }

        public boolean isPrimaryOutput() {

            return type == NodeType.PRIMARY_OUTPUT;
        }
    }

    // ==========================================
    // TIMING ARC
    // ==========================================

    public record Arc(

            PinKey from,

            PinKey to,

            ArcType type,

            BitRef bit,

            String gateType,

            String description,

            RouteStatus routeStatus

    ) {

        public boolean isCellArc() {

            return type == ArcType.CELL;
        }

        public boolean isNetArc() {

            return type == ArcType.NET;
        }
    }

    // ==========================================
    // IMMUTABLE GRAPH STATE
    // ==========================================

    private final PhysicalNetlist netlist;

    private final TimingLibrary library;

    private final Map<PinKey, Node> nodes;

    private final List<Arc> arcs;

    private final Map<PinKey, List<Arc>> outgoing;

    private final Map<PinKey, List<Arc>> incoming;

    private final Set<PinKey> primaryInputs;

    private final Set<PinKey> primaryOutputs;

    private final List<PinKey> topologicalOrder;

    private final Map<PinKey, Integer> logicDepth;

    private final boolean physicalStatusKnown;

    private TimingGraph(

            PhysicalNetlist netlist,

            TimingLibrary library,

            Map<PinKey, Node> nodes,

            List<Arc> arcs,

            boolean physicalStatusKnown

    ) {

        this.netlist = netlist;

        this.library = library;

        this.nodes = Collections.unmodifiableMap(
                new LinkedHashMap<>(nodes)
        );

        this.arcs = List.copyOf(arcs);

        this.physicalStatusKnown =
                physicalStatusKnown;

        Map<PinKey, List<Arc>> forward =
                new LinkedHashMap<>();

        Map<PinKey, List<Arc>> reverse =
                new LinkedHashMap<>();

        Set<PinKey> inputs =
                new LinkedHashSet<>();

        Set<PinKey> outputs =
                new LinkedHashSet<>();

        for (Node node : nodes.values()) {

            forward.put(
                    node.key(),
                    new ArrayList<>()
            );

            reverse.put(
                    node.key(),
                    new ArrayList<>()
            );

            if (node.isPrimaryInput()) {

                inputs.add(node.key());
            }

            if (node.isPrimaryOutput()) {

                outputs.add(node.key());
            }
        }

        for (Arc arc : arcs) {

            if (!forward.containsKey(arc.from())

                    || !reverse.containsKey(arc.to())) {

                throw new IllegalArgumentException(
                        "Unknown timing arc endpoint"
                );
            }

            forward.get(arc.from()).add(arc);

            reverse.get(arc.to()).add(arc);
        }

        this.outgoing = freezeAdjacency(forward);

        this.incoming = freezeAdjacency(reverse);

        this.primaryInputs =
                Collections.unmodifiableSet(inputs);

        this.primaryOutputs =
                Collections.unmodifiableSet(outputs);

        this.topologicalOrder =
                topologicalSort(
                        this.nodes.keySet(),
                        this.arcs
                );

        this.logicDepth =
                calculateLogicDepth();
    }

    private static Map<PinKey, List<Arc>>
            freezeAdjacency(

                    Map<PinKey, List<Arc>> source

            ) {

        Map<PinKey, List<Arc>> result =
                new LinkedHashMap<>();

        for (var entry : source.entrySet()) {

            result.put(
                    entry.getKey(),
                    List.copyOf(entry.getValue())
            );
        }

        return Collections.unmodifiableMap(result);
    }

    // ==========================================
    // GRAPH BUILDING
    // ==========================================

    public static TimingGraph build(

            PhysicalNetlist netlist,

            TimingLibrary library

    ) {

        return build(
                netlist,
                library,
                null
        );
    }

    public static TimingGraph build(

            PhysicalNetlist netlist,

            TimingLibrary library,

            Set<PinKey> connectedSinkPins

    ) {

        if (!netlist.isValid()) {

            throw new IllegalArgumentException(
                    "Invalid physical netlist"
            );
        }

        boolean physicalStatusKnown =
                connectedSinkPins != null;

        Set<PinKey> drivers =
                new LinkedHashSet<>();

        Set<PinKey> sinks =
                new LinkedHashSet<>();

        List<Arc> arcs =
                new ArrayList<>();

        // ======================================
        // EXTRACT ELECTRICAL NET ARCS
        // ======================================

        for (var net : netlist.getNets()) {

            if (!net.isRoutable()) {

                throw new IllegalArgumentException(
                        "Unsupported timing net: "
                        + net.getName()
                );
            }

            RoutingPin driver =
                    net.getPrimaryDriver()
                            .orElseThrow();

            if (!drivers.add(driver.getKey())) {

                throw new IllegalArgumentException(
                        "Duplicate driver pin"
                );
            }

            for (RoutingPin sink : net.getSinks()) {

                if (!sinks.add(sink.getKey())) {

                    throw new IllegalArgumentException(
                            "Duplicate electrical sink"
                    );
                }

                RouteStatus status;

                if (!physicalStatusKnown) {

                    status =
                            RouteStatus.NOT_CHECKED;

                } else if (
                        connectedSinkPins.contains(
                                sink.getKey()
                        )
                ) {

                    status =
                            RouteStatus.CONNECTED_IN_V17;

                } else {

                    status =
                            RouteStatus.OPEN_IN_V17;
                }

                arcs.add(
                        new Arc(

                                driver.getKey(),

                                sink.getKey(),

                                ArcType.NET,

                                net.getBit(),

                                "",

                                net.getName(),

                                status
                        )
                );
            }
        }

        if (physicalStatusKnown

                && !sinks.containsAll(
                        connectedSinkPins
                )) {

            throw new IllegalArgumentException(
                    "Connected sink inventory mismatch"
            );
        }

        // ======================================
        // MAP GATE INSTANCE TYPES
        // ======================================

        Map<String, String> gateTypes =
                new LinkedHashMap<>();

        for (var gate : netlist.getPlacedGates()) {

            library.getModel(gate.gateType());

            if (gateTypes.putIfAbsent(
                    gate.instanceName(),
                    gate.gateType()
            ) != null) {

                throw new IllegalArgumentException(
                        "Duplicate gate instance"
                );
            }
        }

        // ======================================
        // CLASSIFY ALL PHYSICAL PINS
        // ======================================

        Map<PinKey, Node> nodes =
                new LinkedHashMap<>();

        Map<String, List<Node>> gateInputs =
                new LinkedHashMap<>();

        Map<String, List<Node>> gateOutputs =
                new LinkedHashMap<>();

        for (RoutingPin pin : netlist.getPins()) {

            PinKey key = pin.getKey();

            boolean driver =
                    drivers.contains(key);

            boolean sink =
                    sinks.contains(key);

            if (driver == sink) {

                throw new IllegalArgumentException(
                        "Ambiguous timing direction: "
                        + pin.getDisplayName()
                );
            }

            String owner = pin.getOwnerName();

            String gateType = "";

            NodeType type;

            if (pin.isExternal()) {

                type = driver

                        ? NodeType.PRIMARY_INPUT

                        : NodeType.PRIMARY_OUTPUT;

            } else {

                gateType = gateTypes.get(owner);

                if (gateType == null) {

                    throw new IllegalArgumentException(
                            "Unknown gate owner: "
                            + owner
                    );
                }

                type = driver

                        ? NodeType.CELL_OUTPUT

                        : NodeType.CELL_INPUT;
            }

            Node node = new Node(
                    key,
                    pin,
                    type,
                    gateType,
                    owner
            );

            if (nodes.putIfAbsent(
                    key,
                    node
            ) != null) {

                throw new IllegalArgumentException(
                        "Duplicate timing node"
                );
            }

            if (type == NodeType.CELL_INPUT) {

                gateInputs.computeIfAbsent(
                        owner,
                        ignored -> new ArrayList<>()
                ).add(node);
            }

            if (type == NodeType.CELL_OUTPUT) {

                gateOutputs.computeIfAbsent(
                        owner,
                        ignored -> new ArrayList<>()
                ).add(node);
            }
        }

        // ======================================
        // BUILD INTERNAL GATE TIMING ARCS
        // ======================================

        for (var gate : netlist.getPlacedGates()) {

            String instance =
                    gate.instanceName();

            String gateType =
                    gate.gateType();

            var model =
                    library.getModel(gateType);

            List<Node> inputs =
                    gateInputs.getOrDefault(
                            instance,
                            List.of()
                    );

            List<Node> outputs =
                    gateOutputs.getOrDefault(
                            instance,
                            List.of()
                    );

            if (inputs.size()
                    != model.inputCount()

                    || outputs.size() != 1) {

                throw new IllegalArgumentException(
                        "Unexpected cell pin inventory: "
                        + instance
                );
            }

            Node output = outputs.get(0);

            for (Node input : inputs) {

                arcs.add(
                        new Arc(

                                input.key(),

                                output.key(),

                                ArcType.CELL,

                                null,

                                gateType,

                                instance,

                                RouteStatus.NOT_APPLICABLE
                        )
                );
            }
        }

        return new TimingGraph(

                netlist,

                library,

                nodes,

                arcs,

                physicalStatusKnown
        );
    }

    // ==========================================
    // TOPOLOGICAL SORT - KAHN ALGORITHM
    // ==========================================

    private static List<PinKey> topologicalSort(

            Set<PinKey> keys,

            List<Arc> arcs

    ) {

        Map<PinKey, Integer> indegree =
                new LinkedHashMap<>();

        Map<PinKey, List<PinKey>> adjacency =
                new LinkedHashMap<>();

        for (PinKey key : keys) {

            indegree.put(key, 0);

            adjacency.put(
                    key,
                    new ArrayList<>()
            );
        }

        for (Arc arc : arcs) {

            if (!indegree.containsKey(arc.from())

                    || !indegree.containsKey(arc.to())) {

                throw new IllegalArgumentException(
                        "Unknown graph endpoint"
                );
            }

            indegree.merge(
                    arc.to(),
                    1,
                    Integer::sum
            );

            adjacency.get(
                    arc.from()
            ).add(arc.to());
        }

        ArrayDeque<PinKey> queue =
                new ArrayDeque<>();

        for (var entry : indegree.entrySet()) {

            if (entry.getValue() == 0) {

                queue.addLast(
                        entry.getKey()
                );
            }
        }

        List<PinKey> order =
                new ArrayList<>();

        while (!queue.isEmpty()) {

            PinKey current =
                    queue.removeFirst();

            order.add(current);

            for (PinKey next :
                    adjacency.get(current)) {

                int remaining =
                        indegree.get(next) - 1;

                indegree.put(
                        next,
                        remaining
                );

                if (remaining == 0) {

                    queue.addLast(next);
                }
            }
        }

        if (order.size() != keys.size()) {

            throw new IllegalArgumentException(
                    "Combinational timing cycle detected"
            );
        }

        return List.copyOf(order);
    }

    // ==========================================
    // LOGIC DEPTH
    // ==========================================

    private Map<PinKey, Integer>
            calculateLogicDepth() {

        Map<PinKey, Integer> depth =
                new LinkedHashMap<>();

        for (PinKey key : nodes.keySet()) {

            depth.put(key, -1);
        }

        for (PinKey input : primaryInputs) {

            depth.put(input, 0);
        }

        for (PinKey current : topologicalOrder) {

            int currentDepth =
                    depth.get(current);

            if (currentDepth < 0) {

                continue;
            }

            for (Arc arc : getOutgoing(current)) {

                int candidate = currentDepth

                        + (arc.isCellArc() ? 1 : 0);

                depth.merge(

                        arc.to(),

                        candidate,

                        Math::max
                );
            }
        }

        return Collections.unmodifiableMap(depth);
    }

    public int maximumLogicDepth() {

        return primaryOutputs.stream()

                .mapToInt(
                        key -> logicDepth.get(key)
                )

                .max()

                .orElse(0);
    }

    // ==========================================
    // GRAPH ACCESS METHODS
    // ==========================================

    public PhysicalNetlist getNetlist() {

        return netlist;
    }

    public TimingLibrary getLibrary() {

        return library;
    }

    public String getModuleName() {

        return netlist.getModuleName();
    }

    public Map<PinKey, Node> getNodes() {

        return nodes;
    }

    public List<Arc> getArcs() {

        return arcs;
    }

    public Node getNode(PinKey key) {

        Node node = nodes.get(key);

        if (node == null) {

            throw new IllegalArgumentException(
                    "Unknown timing node: " + key
            );
        }

        return node;
    }

    public List<Arc> getOutgoing(PinKey key) {

        return outgoing.getOrDefault(
                key,
                List.of()
        );
    }

    public List<Arc> getIncoming(PinKey key) {

        return incoming.getOrDefault(
                key,
                List.of()
        );
    }

    public Set<PinKey> getPrimaryInputs() {

        return primaryInputs;
    }

    public Set<PinKey> getPrimaryOutputs() {

        return primaryOutputs;
    }

    public List<PinKey> getTopologicalOrder() {

        return topologicalOrder;
    }

    public Map<PinKey, Integer> getLogicDepth() {

        return logicDepth;
    }

    public boolean isPhysicalStatusKnown() {

        return physicalStatusKnown;
    }

    public int nodeCount() {

        return nodes.size();
    }

    public int arcCount() {

        return arcs.size();
    }

    public long cellArcCount() {

        return arcs.stream()

                .filter(Arc::isCellArc)

                .count();
    }

    public long netArcCount() {

        return arcs.stream()

                .filter(Arc::isNetArc)

                .count();
    }

    public long count(RouteStatus status) {

        return arcs.stream()

                .filter(
                        arc -> arc.routeStatus() == status
                )

                .count();
    }

    public long count(NodeType type) {

        return nodes.values().stream()

                .filter(
                        node -> node.type() == type
                )

                .count();
    }

    // ==========================================
    // GRAPH INTEGRITY
    // ==========================================

    public boolean isTopologicallyValid() {

        if (topologicalOrder.size()
                != nodes.size()) {

            return false;
        }

        Map<PinKey, Integer> positions =
                new HashMap<>();

        for (int i = 0;
                i < topologicalOrder.size();
                i++) {

            positions.put(
                    topologicalOrder.get(i),
                    i
            );
        }

        for (Arc arc : arcs) {

            if (positions.get(arc.from())

                    >= positions.get(arc.to())) {

                return false;
            }
        }

        return true;
    }

    public Set<PinKey> logicallyReachableNodes() {

        Set<PinKey> reachable =
                new LinkedHashSet<>();

        ArrayDeque<PinKey> queue =
                new ArrayDeque<>();

        for (PinKey input : primaryInputs) {

            reachable.add(input);

            queue.addLast(input);
        }

        while (!queue.isEmpty()) {

            PinKey current =
                    queue.removeFirst();

            for (Arc arc : getOutgoing(current)) {

                if (reachable.add(arc.to())) {

                    queue.addLast(arc.to());
                }
            }
        }

        return Collections.unmodifiableSet(
                reachable
        );
    }

    public boolean allOutputsLogicallyReachable() {

        return logicallyReachableNodes()
                .containsAll(primaryOutputs);
    }

    // ==========================================
    // EXPORT HELPERS
    // ==========================================

    private static String quote(Object value) {

        if (value == null) {

            return "\"\"";
        }

        return "\""
                + value.toString()
                        .replace("\"", "\"\"")
                + "\"";
    }

    private String nodesCSV() {

        StringBuilder csv =
                new StringBuilder();

        csv.append(
                "Pin_Key,Pin_Name,Node_Type,"
                + "Gate_Type,Owner,Logic_Depth,"
                + "Incoming_Arcs,Outgoing_Arcs\n"
        );

        for (Node node : nodes.values()) {

            csv.append(quote(node.key())).append(',')
                    .append(quote(node.name())).append(',')
                    .append(node.type()).append(',')
                    .append(quote(node.gateType())).append(',')
                    .append(quote(node.ownerName())).append(',')
                    .append(logicDepth.get(node.key())).append(',')
                    .append(
                            getIncoming(node.key()).size()
                    ).append(',')
                    .append(
                            getOutgoing(node.key()).size()
                    ).append('\n');
        }

        return csv.toString();
    }

    private String arcsCSV() {

        StringBuilder csv =
                new StringBuilder();

        csv.append(
                "From_Pin,To_Pin,Arc_Type,"
                + "Electrical_Bit,Gate_Type,"
                + "Description,Physical_Route_Status\n"
        );

        for (Arc arc : arcs) {

            csv.append(quote(arc.from())).append(',')
                    .append(quote(arc.to())).append(',')
                    .append(arc.type()).append(',')
                    .append(quote(arc.bit())).append(',')
                    .append(quote(arc.gateType())).append(',')
                    .append(quote(arc.description())).append(',')
                    .append(arc.routeStatus()).append('\n');
        }

        return csv.toString();
    }

    private String topologicalCSV() {

        StringBuilder csv =
                new StringBuilder();

        csv.append(
                "Order,Pin_Key,Pin_Name,Node_Type,Logic_Depth\n"
        );

        for (int i = 0;
                i < topologicalOrder.size();
                i++) {

            PinKey key =
                    topologicalOrder.get(i);

            Node node = getNode(key);

            csv.append(i + 1).append(',')
                    .append(quote(key)).append(',')
                    .append(quote(node.name())).append(',')
                    .append(node.type()).append(',')
                    .append(logicDepth.get(key)).append('\n');
        }

        return csv.toString();
    }

    // ==========================================
    // TEST INFRASTRUCTURE
    // ==========================================

    private static void title(String name) {

        System.out.println();

        System.out.println(
                "=========================================="
        );

        System.out.println(name);

        System.out.println(
                "=========================================="
        );
    }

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

    private record Reference(

            String module,

            int cells,

            int nets,

            int pins,

            int netArcs,

            int cellArcs,

            int inputBits,

            int outputBits

    ) {
    }

    // ==========================================
    // MAIN VERIFICATION
    // ==========================================

    public static void main(String[] args)
            throws Exception {

        Locale.setDefault(Locale.US);

        passedTests = 0;

        long started = System.nanoTime();

        title("SILICONROUTE V18 - TIMING GRAPH");

        System.out.println("DAY 19 - STEP 2");

        TimingLibrary library =
                TimingLibrary.defaults();

        // ======================================
        // PHASE 1: LOAD ACTUAL V17 ALU
        // ======================================

        title("ACTUAL V17 ALU REFERENCE");

        RoutingClosureValidator.Data v17 =
                RoutingClosureValidator.loadData();

        var finalResult = v17.finalResult();

        test(
                "Actual V17 routing integrity",

                finalResult.integrityPassed()
        );

        test(
                "Actual 195 connected sinks preserved",

                finalResult.connectedSinks() == 195

                        && finalResult.disconnectedSinks() == 50

                        && finalResult.totalSinks() == 245
        );

        test(
                "Actual 79.5918 percent connectivity",

                Math.abs(
                        finalResult.connectivity()
                        - 79.5918
                ) < 0.0001
        );

        // ======================================
        // PHASE 2: REAL HARDWARE GRAPHS
        // ======================================

        Reference[] references = {

                new Reference(
                        "simple_and",
                        1, 3, 6,
                        3, 2, 2, 1
                ),

                new Reference(
                        "half_adder",
                        2, 4, 10,
                        6, 4, 2, 2
                ),

                new Reference(
                        "full_adder",
                        5, 8, 20,
                        12, 10, 3, 2
                ),

                new Reference(
                        "ripple_carry_adder",
                        20, 29, 74,
                        45, 40, 9, 5
                ),

                new Reference(
                        "alu_4bit",
                        119, 130, 375,
                        245, 238, 11, 7
                )
        };

        Map<String, TimingGraph> graphs =
                new LinkedHashMap<>();

        StringBuilder designCSV =
                new StringBuilder();

        designCSV.append(
                "Module,Gates,Electrical_Nets,"
                + "Timing_Nodes,Net_Arcs,Cell_Arcs,"
                + "Total_Arcs,Primary_Inputs,"
                + "Primary_Outputs,Maximum_Logic_Depth,"
                + "Topological_Validation,"
                + "Physically_Checked_Net_Arcs\n"
        );

        int combinedCells = 0;

        int combinedNets = 0;

        int combinedNodes = 0;

        long combinedNetArcs = 0;

        long combinedCellArcs = 0;

        int combinedInputs = 0;

        int combinedOutputs = 0;

        title("FIVE REAL HARDWARE TIMING GRAPHS");

        for (Reference ref : references) {

            TimingGraph graph;

            if (ref.module().equals("alu_4bit")) {

                // Use actual optimized V17 placement,
                // pin identities and route status.

                graph = build(

                        v17.access().getNetlist(),

                        library,

                        finalResult.connectedPins()
                );

            } else {

                var design =
                        new YosysNetlistImporter()
                                .importNetlist(

                                        ROOT.resolve(
                                                ref.module()
                                                + ".json"
                                        )
                                );

                var physical =
                        PhysicalNetlistBuilder.build(
                                design
                        );

                graph = build(
                        physical,
                        library
                );
            }

            graphs.put(
                    ref.module(),
                    graph
            );

            System.out.println();

            System.out.println(
                    "MODULE: " + ref.module()
            );

            test(
                    ref.module()
                    + " module and physical inventory",

                    graph.getModuleName()
                            .equals(ref.module())

                            && graph.getNetlist()
                                    .getGateCount()
                            == ref.cells()

                            && graph.getNetlist()
                                    .getNetCount()
                            == ref.nets()
            );

            test(
                    ref.module()
                    + " timing node accounting",

                    graph.nodeCount() == ref.pins()
            );

            test(
                    ref.module()
                    + " electrical net arcs",

                    graph.netArcCount()
                            == ref.netArcs()
            );

            test(
                    ref.module()
                    + " internal cell arcs",

                    graph.cellArcCount()
                            == ref.cellArcs()
            );

            test(
                    ref.module()
                    + " total arc accounting",

                    graph.arcCount()

                            == ref.netArcs()
                            + ref.cellArcs()
            );

            test(
                    ref.module()
                    + " primary input and output inventory",

                    graph.getPrimaryInputs().size()
                            == ref.inputBits()

                            && graph.getPrimaryOutputs()
                                    .size()
                            == ref.outputBits()
            );

            test(
                    ref.module()
                    + " topological ordering",

                    graph.isTopologicallyValid()
            );

            boolean rolesValid = true;

            for (Arc arc : graph.getArcs()) {

                Node from =
                        graph.getNode(arc.from());

                Node to =
                        graph.getNode(arc.to());

                if (arc.isCellArc()) {

                    if (from.type()
                            != NodeType.CELL_INPUT

                            || to.type()
                            != NodeType.CELL_OUTPUT

                            || !from.ownerName().equals(
                                    to.ownerName()
                            )) {

                        rolesValid = false;
                    }

                } else {

                    boolean driverValid =

                            from.type()
                                    == NodeType.PRIMARY_INPUT

                            || from.type()
                                    == NodeType.CELL_OUTPUT;

                    boolean sinkValid =

                            to.type()
                                    == NodeType.PRIMARY_OUTPUT

                            || to.type()
                                    == NodeType.CELL_INPUT;

                    if (!driverValid || !sinkValid) {

                        rolesValid = false;
                    }
                }
            }

            test(
                    ref.module()
                    + " arc directions and logical reachability",

                    rolesValid

                            && graph
                                .allOutputsLogicallyReachable()

                            && graph.logicallyReachableNodes()
                                    .size()
                            == graph.nodeCount()
            );

            System.out.printf(
                    "%s | Nodes=%d"
                    + " | Net arcs=%d"
                    + " | Cell arcs=%d"
                    + " | Logic depth=%d%n",

                    ref.module(),

                    graph.nodeCount(),

                    graph.netArcCount(),

                    graph.cellArcCount(),

                    graph.maximumLogicDepth()
            );

            combinedCells += ref.cells();

            combinedNets += ref.nets();

            combinedNodes += graph.nodeCount();

            combinedNetArcs += graph.netArcCount();

            combinedCellArcs += graph.cellArcCount();

            combinedInputs +=
                    graph.getPrimaryInputs().size();

            combinedOutputs +=
                    graph.getPrimaryOutputs().size();

            designCSV
                    .append(ref.module()).append(',')
                    .append(ref.cells()).append(',')
                    .append(ref.nets()).append(',')
                    .append(graph.nodeCount()).append(',')
                    .append(graph.netArcCount()).append(',')
                    .append(graph.cellArcCount()).append(',')
                    .append(graph.arcCount()).append(',')
                    .append(
                            graph.getPrimaryInputs().size()
                    ).append(',')
                    .append(
                            graph.getPrimaryOutputs().size()
                    ).append(',')
                    .append(
                            graph.maximumLogicDepth()
                    ).append(',')
                    .append(
                            graph.isTopologicallyValid()
                    ).append(',')
                    .append(
                            graph.count(
                                    RouteStatus.CONNECTED_IN_V17
                            )

                            + graph.count(
                                    RouteStatus.OPEN_IN_V17
                            )
                    ).append('\n');
        }

        // ======================================
        // PHASE 3: COMBINED INVENTORY
        // ======================================

        title("COMBINED TIMING GRAPH INVENTORY");

        test(
                "All five hardware graphs constructed",

                graphs.size() == 5
        );

        test(
                "Combined physical inventory matched",

                combinedCells == 147

                        && combinedNets == 174

                        && combinedNodes == 485
        );

        test(
                "Combined timing arc accounting",

                combinedNetArcs == 311

                        && combinedCellArcs == 294

                        && combinedNetArcs
                        + combinedCellArcs == 605
        );

        test(
                "Combined primary port bit accounting",

                combinedInputs == 27

                        && combinedOutputs == 17
        );

        TimingGraph alu = graphs.get("alu_4bit");

        // ======================================
        // PHASE 4: ACTUAL ALU GRAPH
        // ======================================

        title("ACTUAL ALU TIMING GRAPH ANALYSIS");

        test(
                "375 ALU timing nodes",

                alu.nodeCount() == 375
        );

        test(
                "238 ALU cell timing arcs",

                alu.cellArcCount() == 238
        );

        test(
                "245 ALU electrical net arcs",

                alu.netArcCount() == 245
        );

        test(
                "483 total ALU timing arcs",

                alu.arcCount() == 483
        );

        test(
                "195 physically connected net arcs",

                alu.count(
                        RouteStatus.CONNECTED_IN_V17
                ) == 195
        );

        test(
                "50 physically disconnected net arcs",

                alu.count(
                        RouteStatus.OPEN_IN_V17
                ) == 50
        );

        test(
                "Physical opens remain in logical graph",

                alu.count(
                        RouteStatus.CONNECTED_IN_V17
                )

                + alu.count(
                        RouteStatus.OPEN_IN_V17
                )

                == alu.netArcCount()
        );

        test(
                "Physical sink identities matched",

                alu.getArcs().stream()

                        .filter(
                                arc -> arc.routeStatus()
                                == RouteStatus.CONNECTED_IN_V17
                        )

                        .map(Arc::to)

                        .collect(
                                java.util.stream.Collectors
                                        .toSet()
                        )

                        .equals(
                                finalResult.connectedPins()
                        )
        );

        test(
                "All ALU logic outputs reachable",

                alu.allOutputsLogicallyReachable()
        );

        // ======================================
        // PHASE 5: NEGATIVE AND SAFETY TESTS
        // ======================================

        title("GRAPH SAFETY VERIFICATION");

        PinKey sample =
                alu.getTopologicalOrder().get(0);

        Arc artificialCycle = new Arc(

                sample,

                sample,

                ArcType.CELL,

                null,

                "$_AND_",

                "Synthetic cycle",

                RouteStatus.NOT_APPLICABLE
        );

        boolean cycleRejected = false;

        try {

            topologicalSort(

                    Set.of(sample),

                    List.of(artificialCycle)
            );

        } catch (IllegalArgumentException exception) {

            cycleRejected = true;
        }

        test(
                "Synthetic combinational cycle rejected",

                cycleRejected
        );

        boolean nodesProtected = false;

        try {

            alu.getNodes().clear();

        } catch (UnsupportedOperationException exception) {

            nodesProtected = true;
        }

        test(
                "Timing node collection immutable",

                nodesProtected
        );

        boolean arcsProtected = false;

        try {

            alu.getArcs().clear();

        } catch (UnsupportedOperationException exception) {

            arcsProtected = true;
        }

        test(
                "Timing arc collection immutable",

                arcsProtected
        );

        test(
                "All timing node identities unique",

                new HashSet<>(
                        alu.getTopologicalOrder()
                ).size() == alu.nodeCount()
        );

        // ======================================
        // PHASE 6: FINAL SUMMARY
        // ======================================

        double elapsed =
                (System.nanoTime() - started)
                        / 1_000_000.0;

        String summary = String.format(

                Locale.US,

                """
                ==========================================
                SILICONROUTE V18 - TIMING GRAPH REPORT
                ==========================================

                COMBINED HARDWARE STATISTICS

                Real hardware designs: %d
                Physical gates: %d
                Electrical nets: %d
                Timing nodes: %d
                Electrical net arcs: %d
                Cell timing arcs: %d
                Total timing arcs: %d
                Primary input bits: %d
                Primary output bits: %d

                ACTUAL ALU TIMING GRAPH

                Module: alu_4bit
                Physical gates: 119
                Electrical nets: 130

                Timing nodes: %d
                Cell input nodes: %d
                Cell output nodes: %d
                Primary input nodes: %d
                Primary output nodes: %d

                Electrical net arcs: %d
                Cell timing arcs: %d
                Total timing arcs: %d

                Topological ordering: VALID
                Combinational cycles: NONE DETECTED
                Maximum logic depth: %d

                V17 PHYSICAL ROUTE STATUS

                Physically connected net arcs: %d
                Physically disconnected net arcs: %d

                Historical routing connectivity: 79.5918%%

                ROUTING AND TIMING STATUS

                Logical timing graph: COMPLETE
                Physical routing: INCOMPLETE
                Logical reachability is not physical connectivity.
                Open physical connections remain explicitly marked.

                Gate delay analysis: NOT PERFORMED
                Wire delay analysis: NOT PERFORMED
                Static timing analysis: NOT PERFORMED
                Critical path analysis: NOT PERFORMED
                Technology-specific sign-off: NOT PERFORMED

                Passed tests: %d
                Failed tests: 0

                Execution time: %.3f ms
                """,

                graphs.size(),

                combinedCells,

                combinedNets,

                combinedNodes,

                combinedNetArcs,

                combinedCellArcs,

                combinedNetArcs + combinedCellArcs,

                combinedInputs,

                combinedOutputs,

                alu.nodeCount(),

                alu.count(NodeType.CELL_INPUT),

                alu.count(NodeType.CELL_OUTPUT),

                alu.count(NodeType.PRIMARY_INPUT),

                alu.count(NodeType.PRIMARY_OUTPUT),

                alu.netArcCount(),

                alu.cellArcCount(),

                alu.arcCount(),

                alu.maximumLogicDepth(),

                alu.count(RouteStatus.CONNECTED_IN_V17),

                alu.count(RouteStatus.OPEN_IN_V17),

                passedTests,

                elapsed
        );

        System.out.println(summary);

        // ======================================
        // PHASE 7: REPORT EXPORT
        // ======================================

        title("TIMING GRAPH CSV EXPORT");

        Files.createDirectories(OUTPUT);

        Map<String, String> reports =
                new LinkedHashMap<>();

        reports.put(

                "timing_graph_summary.txt",

                summary
        );

        reports.put(

                "timing_graph_design_summary.csv",

                designCSV.toString()
        );

        reports.put(

                "alu_timing_nodes.csv",

                alu.nodesCSV()
        );

        reports.put(

                "alu_timing_arcs.csv",

                alu.arcsCSV()
        );

        reports.put(

                "alu_timing_topological_order.csv",

                alu.topologicalCSV()
        );

        for (var entry : reports.entrySet()) {

            Files.writeString(

                    OUTPUT.resolve(
                            entry.getKey()
                    ),

                    entry.getValue()
            );

            System.out.println(
                    "EXPORTED: " + entry.getKey()
            );
        }

        // ======================================
        // FINAL TEST REPORT
        // ======================================

        title("FINAL TIMING GRAPH VERIFICATION");

        System.out.println(
                "ALL " + passedTests
                + " TIMING GRAPH TESTS PASSED!"
        );

        System.out.println(
                "ALL FIVE REAL HARDWARE GRAPHS VERIFIED!"
        );

        System.out.println(
                "485 COMBINED TIMING NODES!"
        );

        System.out.println(
                "605 COMBINED TIMING ARCS!"
        );

        System.out.println(
                "375 ALU TIMING NODES!"
        );

        System.out.println(
                "483 ALU TIMING ARCS!"
        );

        System.out.println(
                "COMBINATIONAL CYCLE DETECTION: VERIFIED"
        );

        System.out.println(
                "ACTUAL V17 CONNECTIVITY: PRESERVED"
        );

        System.out.println(
                "FINAL REPORTS EXPORTED: "
                + reports.size()
        );

        System.out.println(
                "DAY 19 STEP 2 COMPLETE!"
        );

        System.out.println();

        System.out.println(
                "NEXT: WireDelayEstimator.java"
        );

        System.out.println(
                "=========================================="
        );
    }
}