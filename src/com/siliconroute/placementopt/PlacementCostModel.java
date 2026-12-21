package com.siliconroute.placementopt;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

import com.siliconroute.eda.YosysDesign;
import com.siliconroute.eda.YosysNetlistImporter;

import com.siliconroute.floorplan.FloorplanConfig;
import com.siliconroute.floorplan.RealGatePlacer;
import com.siliconroute.floorplan.RealGatePlacer.PlacedGate;
import com.siliconroute.floorplan.RealGatePlacer.GatePlacementResult;
import com.siliconroute.floorplan.RealGatePlacer.PlacementStrategy;

import com.siliconroute.realrouting.RoutingConfig;
import com.siliconroute.realrouting.RoutingGrid;
import com.siliconroute.realrouting.RoutingPin;
import com.siliconroute.realrouting.RoutingPin.GridPoint;
import com.siliconroute.realrouting.RoutingNet;

import com.siliconroute.realrouting.MultiLayerRouter;
import com.siliconroute.realrouting.MultiLayerRouter.DesignRoutingResult;

import com.siliconroute.realrouting.PhysicalNetlistBuilder;
import com.siliconroute.realrouting.PhysicalNetlistBuilder.PhysicalNetlist;

public final class PlacementCostModel {

    public static final String VERSION = "V15";

    private static final Path EDA_DIRECTORY = Path.of(

            System.getProperty("user.home"),

            "Documents",

            "SiliconRoute_EDA"
    );

    private static final Path REPORT_DIRECTORY =

            EDA_DIRECTORY.resolve("placement_cost_reports");

    private static int passedTests;

    // ==========================================
    // CONFIGURABLE PLACEMENT COST WEIGHTS
    // ==========================================

    public record Weights(

            double hpwl,

            double congestion,

            double historical,

            double density,

            double displacement

    ) {

        public Weights {

            double[] values = {

                    hpwl,

                    congestion,

                    historical,

                    density,

                    displacement
            };

            double sum = 0;

            for (double value : values) {

                if (!Double.isFinite(value) || value < 0) {

                    throw new IllegalArgumentException(

                            "Invalid placement cost weight"
                    );
                }

                sum += value;
            }

            if (Math.abs(sum - 1.0) > 0.000001) {

                throw new IllegalArgumentException(

                        "Placement cost weights must sum to 1"
                );
            }
        }

        public static Weights createDefault() {

            return new Weights(

                    0.40,

                    0.20,

                    0.20,

                    0.15,

                    0.05
            );
        }
    }

    public record Options(

            Weights weights,

            double targetRoutingDemand,

            double targetCellDensity,

            double failedNetWeight,

            double illegalPlacementPenalty

    ) {

        public Options {

            Objects.requireNonNull(weights);

            if (!Double.isFinite(targetRoutingDemand)

                    || !Double.isFinite(targetCellDensity)

                    || !Double.isFinite(failedNetWeight)

                    || !Double.isFinite(illegalPlacementPenalty)

                    || targetRoutingDemand <= 0

                    || targetRoutingDemand > 1

                    || targetCellDensity <= 0

                    || targetCellDensity > 1

                    || failedNetWeight < 0

                    || illegalPlacementPenalty <= 0) {

                throw new IllegalArgumentException(

                        "Invalid placement cost configuration"
                );
            }
        }

        public static Options createDefault() {

            return new Options(

                    Weights.createDefault(),

                    0.65,

                    0.85,

                    2.0,

                    1000.0
            );
        }
    }

    // ==========================================
    // IMMUTABLE PIN OFFSET MODEL
    // ==========================================

    public record PinTemplate(

            String identity,

            String owner,

            String electricalNet,

            boolean external,

            int offsetX,

            int offsetY,

            int layer

    ) {
    }

    private record PinPosition(

            int x,

            int y,

            int layer

    ) {
    }

    private record NetTemplate(

            String bit,

            String name,

            List<PinTemplate> pins,

            int connectedSinks,

            int failedSinks,

            double criticalityWeight

    ) {

        private NetTemplate {

            pins = List.copyOf(pins);
        }
    }

    // ==========================================
    // SPATIAL COST BIN
    // ==========================================

    private record Bin(

            String id,

            int x,

            int y,

            int width,

            int height,

            long placementCapacity,

            int routingCapacity,

            double historicalPressure

    ) {
    }

    public record TileCost(

            String tileId,

            int x,

            int y,

            int width,

            int height,

            long placementCapacity,

            long occupiedCellArea,

            int routingCapacity,

            double estimatedDemand,

            double demandRatio,

            double estimatedOverflow,

            double density,

            double historicalPressure

    ) {
    }

    public record NetCost(

            String electricalNet,

            String netName,

            int pins,

            long hpwl,

            double criticalityWeight,

            double weightedHPWL

    ) {
    }

    // ==========================================
    // RAW PLACEMENT COST METRICS
    // ==========================================

    public record RawMetrics(

            long hpwl,

            double weightedHPWL,

            double predictedDemand,

            double predictedOverflow,

            double peakDemandRatio,

            double congestionCost,

            double historicalCost,

            double densityCost,

            double peakDensity,

            long displacement,

            long totalCellArea

    ) {
    }

    private record Evaluation(

            RawMetrics metrics,

            List<TileCost> tiles,

            List<NetCost> nets,

            List<String> violations

    ) {
    }

    public record CostResult(

            RawMetrics metrics,

            double hpwlComponent,

            double congestionComponent,

            double historicalComponent,

            double densityComponent,

            double displacementComponent,

            double legalityPenalty,

            double totalCost,

            List<TileCost> tiles,

            List<NetCost> nets,

            List<String> violations

    ) {

        public CostResult {

            tiles = List.copyOf(tiles);

            nets = List.copyOf(nets);

            violations = List.copyOf(violations);
        }

        public boolean isLegal() {

            return violations.isEmpty();
        }
    }

    private record ResolvedPlacement(

            String strategy,

            List<PlacedGate> gates

    ) {
    }

    private record SwapTrial(

            int number,

            String first,

            String second,

            boolean legal,

            long hpwl,

            double congestion,

            double density,

            long displacement,

            double cost,

            double improvement

    ) {
    }

    // ==========================================
    // MODEL FIELDS
    // ==========================================

    private final Options options;

    private final FloorplanConfig floorplan;

    private final RoutingConfig routingConfig;

    private final PlacementCongestionAnalyzer.Result analysis;

    private final List<PlacedGate> originalPlacement;

    private final Map<String, PlacedGate> originalIndex;

    private final List<PinTemplate> pinTemplates;

    private final List<NetTemplate> netTemplates;

    private final List<Bin> bins;

    private final String originalStrategy;

    private final RawMetrics referenceMetrics;

    private final CostResult baseline;

    // ==========================================
    // CONSTRUCTOR
    // ==========================================

    public PlacementCostModel(

            YosysDesign design,

            PhysicalNetlist netlist,

            PlacementCongestionAnalyzer.Result analysis) {

        this(

                design,

                netlist,

                analysis,

                Options.createDefault()
        );
    }

    public PlacementCostModel(

            YosysDesign design,

            PhysicalNetlist netlist,

            PlacementCongestionAnalyzer.Result analysis,

            Options options) {

        this.options = Objects.requireNonNull(options);

        this.analysis = Objects.requireNonNull(analysis);

        this.routingConfig = netlist.getConfig();

        this.floorplan = routingConfig.getFloorplan();

        if (!analysis.module().equals(netlist.getModuleName())

                || analysis.width() != routingConfig.getGridWidth()

                || analysis.height() != routingConfig.getGridHeight()

                || analysis.layers() != routingConfig.getLayerCount()

                || analysis.gates() != netlist.getGateCount()) {

            throw new IllegalArgumentException(

                    "Placement analysis geometry mismatch"
            );
        }

        ResolvedPlacement resolved = resolveOriginalPlacement(

                design,

                netlist,

                floorplan
        );

        this.originalStrategy = resolved.strategy();

        this.originalPlacement = List.copyOf(resolved.gates());

        this.originalIndex = Map.copyOf(

                indexGates(originalPlacement)
        );

        Map<String, PlacementCongestionAnalyzer.NetPressure>

                pressureIndex = new HashMap<>();

        for (var pressure : analysis.nets()) {

            pressureIndex.put(

                    pressure.electricalNet(),

                    pressure
            );
        }

        List<PinTemplate> allPins = new ArrayList<>();

        List<NetTemplate> allNets = new ArrayList<>();

        for (RoutingNet net : netlist.getNetIndex().values()) {

            List<PinTemplate> pins = new ArrayList<>();

            for (RoutingPin pin : net.getPins()) {

                int x = pin.getX();

                int y = pin.getY();

                if (!pin.isExternal()) {

                    PlacedGate gate = originalIndex.get(

                            pin.getOwnerName()
                    );

                    if (gate == null) {

                        throw new IllegalArgumentException(

                                "Missing physical gate for pin"
                        );
                    }

                    x -= gate.x();

                    y -= gate.y();
                }

                PinTemplate template = new PinTemplate(

                        pin.getKey().toString(),

                        pin.getOwnerName(),

                        pin.getBit().toString(),

                        pin.isExternal(),

                        x,

                        y,

                        pin.getLayer()
                );

                pins.add(template);

                allPins.add(template);
            }

            var pressure = pressureIndex.get(

                    net.getBit().toString()
            );

            if (pressure == null) {

                throw new IllegalArgumentException(

                        "Missing electrical net pressure"
                );
            }

            int totalSinks =

                    pressure.connectedSinks()

                    + pressure.failedSinks();

            double fraction = totalSinks == 0

                    ? 0

                    : pressure.failedSinks()

                            / (double) totalSinks;

            double weight = 1.0

                    + options.failedNetWeight() * fraction;

            allNets.add(

                    new NetTemplate(

                            net.getBit().toString(),

                            net.getName(),

                            pins,

                            pressure.connectedSinks(),

                            pressure.failedSinks(),

                            weight
                    )
            );
        }

        this.pinTemplates = List.copyOf(allPins);

        this.netTemplates = List.copyOf(allNets);

        this.bins = createBins();

        Evaluation originalEvaluation =

                calculate(originalPlacement);

        if (!originalEvaluation.violations().isEmpty()) {

            throw new IllegalStateException(

                    "Original placement failed legality verification: "

                    + originalEvaluation.violations()
            );
        }

        this.referenceMetrics = originalEvaluation.metrics();

        this.baseline = normalize(originalEvaluation);
    }

    // ==========================================
    // ORIGINAL PLACEMENT RECONSTRUCTION
    // ==========================================

    private static Map<String, PlacedGate> indexGates(

            List<PlacedGate> gates) {

        Map<String, PlacedGate> result =

                new LinkedHashMap<>();

        for (PlacedGate gate : gates) {

            if (result.put(gate.instanceName(), gate) != null) {

                throw new IllegalArgumentException(

                        "Duplicate gate: " + gate.instanceName()
                );
            }
        }

        return result;
    }

    private static long geometryMatchScore(

            GatePlacementResult placement,

            PhysicalNetlist netlist,

            RoutingGrid staticGrid) {

        if (!placement.isSuccessful()

                || placement.getPlacedGateCount()

                    != netlist.getGateCount()) {

            return -1;
        }

        Map<String, PlacedGate> gates =

                indexGates(placement.getPlacedGates());

        long containedPins = 0;

        HashSet<String> seen = new HashSet<>();

        for (RoutingNet net : netlist.getNetIndex().values()) {

            for (RoutingPin pin : net.getPins()) {

                if (pin.isExternal()) {

                    continue;
                }

                PlacedGate gate = gates.get(pin.getOwnerName());

                if (gate == null) {

                    return -1;
                }

                seen.add(gate.instanceName());

                int dx = Math.max(

                        0,

                        Math.max(

                                gate.x() - pin.getX(),

                                pin.getX() - (gate.getRight() - 1)
                        )
                );

                int dy = Math.max(

                        0,

                        Math.max(

                                gate.y() - pin.getY(),

                                pin.getY() - (gate.getBottom() - 1)
                        )
                );

                // Permit a pin immediately outside a gate boundary.

                if (dx + dy > 1) {

                    return -1;
                }

                if (dx == 0 && dy == 0) {

                    containedPins++;
                }
            }
        }

        if (seen.size() != gates.size()) {

            return -1;
        }

        long blockedSupport = 0;

        for (PlacedGate gate : gates.values()) {

            for (int y = gate.y();

                    y < gate.getBottom();

                    y++) {

                for (int x = gate.x();

                        x < gate.getRight();

                        x++) {

                    for (int layer = 0;

                            layer < netlist.getConfig().getLayerCount();

                            layer++) {

                        GridPoint point =

                                new GridPoint(x, y, layer);

                        if (staticGrid.isBlocked(point)) {

                            blockedSupport++;
                        }
                    }
                }
            }
        }

        return containedPins * 1_000_000L + blockedSupport;
    }

    private static ResolvedPlacement resolveOriginalPlacement(

            YosysDesign design,

            PhysicalNetlist netlist,

            FloorplanConfig floorplan) {

        GatePlacementResult first = RealGatePlacer.place(

                design,

                floorplan,

                PlacementStrategy.FIRST_FIT_DECREASING
        );

        GatePlacementResult second = RealGatePlacer.place(

                design,

                floorplan,

                PlacementStrategy.BEST_FIT_DECREASING
        );

        RoutingGrid staticGrid =

                RoutingGrid.fromPhysicalNetlist(netlist);

        long firstScore = geometryMatchScore(

                first,

                netlist,

                staticGrid
        );

        long secondScore = geometryMatchScore(

                second,

                netlist,

                staticGrid
        );

        if (firstScore < 0 && secondScore < 0) {

            throw new IllegalStateException(

                    "Neither existing placement matches "

                    + "the reconstructed physical pin locations"
            );
        }

        if (firstScore == secondScore

                && !indexGates(first.getPlacedGates()).equals(

                        indexGates(second.getPlacedGates()))) {

            throw new IllegalStateException(

                    "Ambiguous original placement geometry"
            );
        }

        if (firstScore >= secondScore) {

            return new ResolvedPlacement(

                    "FIRST_FIT_DECREASING",

                    first.getPlacedGates()
            );
        }

        return new ResolvedPlacement(

                "BEST_FIT_DECREASING",

                second.getPlacedGates()
        );
    }

    // ==========================================
    // RECTANGLE INTERSECTION AREA
    // ==========================================

    private static long intersectionArea(

            int ax,

            int ay,

            int aw,

            int ah,

            int bx,

            int by,

            int bw,

            int bh) {

        long width = Math.max(

                0L,

                Math.min(

                        (long) ax + aw,

                        (long) bx + bw

                ) - Math.max(ax, bx)
        );

        long height = Math.max(

                0L,

                Math.min(

                        (long) ay + ah,

                        (long) by + bh

                ) - Math.max(ay, by)
        );

        return width * height;
    }

    // ==========================================
    // CREATE REFERENCE COST BINS
    // ==========================================

    private List<Bin> createBins() {

        List<Bin> result = new ArrayList<>();

        for (var tile : analysis.tiles()) {

            long placementCapacity = 0;

            for (var row : floorplan.getPlacementRows()) {

                placementCapacity += intersectionArea(

                        tile.x(),

                        tile.y(),

                        tile.width(),

                        tile.height(),

                        row.x(),

                        row.y(),

                        row.width(),

                        row.height()
                );
            }

            result.add(

                    new Bin(

                            tile.tileId(),

                            tile.x(),

                            tile.y(),

                            tile.width(),

                            tile.height(),

                            placementCapacity,

                            tile.pressure().capacity(),

                            tile.pressure().score() / 100.0
                    )
            );
        }

        return List.copyOf(result);
    }

    // ==========================================
    // CANDIDATE PLACEMENT INVENTORY
    // ==========================================

    private Map<String, PlacedGate> validateInventory(

            List<PlacedGate> gates) {

        Map<String, PlacedGate> candidate = indexGates(gates);

        if (!candidate.keySet().equals(originalIndex.keySet())) {

            throw new IllegalArgumentException(

                    "Candidate gate inventory differs from original"
            );
        }

        for (PlacedGate gate : candidate.values()) {

            PlacedGate original =

                    originalIndex.get(gate.instanceName());

            if (gate.width() != original.width()

                    || gate.height() != original.height()

                    || !gate.gateType().equals(original.gateType())) {

                throw new IllegalArgumentException(

                        "Gate dimensions or type changed: "

                        + gate.instanceName()
                );
            }
        }

        return candidate;
    }

    // ==========================================
    // RELOCATE LOGICAL PIN COORDINATES
    // ==========================================

    private static PinPosition locate(

            PinTemplate template,

            Map<String, PlacedGate> placement) {

        if (template.external()) {

            return new PinPosition(

                    template.offsetX(),

                    template.offsetY(),

                    template.layer()
            );
        }

        PlacedGate gate = placement.get(template.owner());

        return new PinPosition(

                gate.x() + template.offsetX(),

                gate.y() + template.offsetY(),

                template.layer()
        );
    }

    // ==========================================
    // COMPLETE CANDIDATE COST CALCULATION
    // ==========================================

    private Evaluation calculate(List<PlacedGate> gates) {

        Map<String, PlacedGate> candidate =

                validateInventory(gates);

        List<String> violations = new ArrayList<>(

                RealGatePlacer.validateGeometry(

                        floorplan,

                        gates
                )
        );

        long totalArea = 0;

        long displacement = 0;

        long[] cellArea = new long[bins.size()];

        double[] demand = new double[bins.size()];

        // ======================================
        // PHYSICAL CELL DENSITY
        // ======================================

        for (PlacedGate gate : gates) {

            totalArea += gate.getArea();

            PlacedGate origin = originalIndex.get(

                    gate.instanceName()
            );

            displacement +=

                    Math.abs((long) gate.x() - origin.x())

                    + Math.abs((long) gate.y() - origin.y());

            for (int i = 0; i < bins.size(); i++) {

                Bin bin = bins.get(i);

                cellArea[i] += intersectionArea(

                        gate.x(),

                        gate.y(),

                        gate.width(),

                        gate.height(),

                        bin.x(),

                        bin.y(),

                        bin.width(),

                        bin.height()
                );
            }
        }

        // ======================================
        // PIN GEOMETRY AND COLLISION VALIDATION
        // ======================================

        Map<String, PinPosition> pinPositions =

                new HashMap<>();

        Map<PinPosition, String> pinOwners =

                new HashMap<>();

        for (PinTemplate pin : pinTemplates) {

            PinPosition position = locate(pin, candidate);

            pinPositions.put(pin.identity(), position);

            if (!routingConfig.isValidNode(

                    position.x(),

                    position.y(),

                    position.layer())) {

                violations.add(

                        "Pin outside routing grid: " + pin.identity()
                );
            }

            String previous = pinOwners.putIfAbsent(

                    position,

                    pin.electricalNet()
            );

            if (previous != null

                    && !previous.equals(pin.electricalNet())) {

                violations.add(

                        "Foreign-net pin collision: " + pin.identity()
                );
            }
        }

        // ======================================
        // WEIGHTED HPWL AND RUDY-LIKE DEMAND
        // ======================================

        long totalHPWL = 0;

        double weightedHPWL = 0;

        List<NetCost> netCosts = new ArrayList<>();

        for (NetTemplate net : netTemplates) {

            if (net.pins().isEmpty()) {

                continue;
            }

            int minimumX = Integer.MAX_VALUE;

            int minimumY = Integer.MAX_VALUE;

            int maximumX = Integer.MIN_VALUE;

            int maximumY = Integer.MIN_VALUE;

            for (PinTemplate pin : net.pins()) {

                PinPosition position =

                        pinPositions.get(pin.identity());

                minimumX = Math.min(minimumX, position.x());

                minimumY = Math.min(minimumY, position.y());

                maximumX = Math.max(maximumX, position.x());

                maximumY = Math.max(maximumY, position.y());
            }

            long hpwl =

                    (long) maximumX - minimumX

                    + (long) maximumY - minimumY;

            double weighted = hpwl * net.criticalityWeight();

            totalHPWL += hpwl;

            weightedHPWL += weighted;

            netCosts.add(

                    new NetCost(

                            net.bit(),

                            net.name(),

                            net.pins().size(),

                            hpwl,

                            net.criticalityWeight(),

                            weighted
                    )
            );

            int boundingWidth = maximumX - minimumX + 1;

            int boundingHeight = maximumY - minimumY + 1;

            double boundingArea =

                    (double) boundingWidth * boundingHeight;

            // Distribute weighted HPWL across intersecting tiles.

            for (int i = 0; i < bins.size(); i++) {

                Bin bin = bins.get(i);

                long intersect = intersectionArea(

                        minimumX,

                        minimumY,

                        boundingWidth,

                        boundingHeight,

                        bin.x(),

                        bin.y(),

                        bin.width(),

                        bin.height()
                );

                if (intersect > 0) {

                    demand[i] +=

                            weighted * intersect / boundingArea;
                }
            }
        }

        // ======================================
        // CONGESTION AND HISTORICAL PENALTIES
        // ======================================

        double predictedDemand = 0;

        double predictedOverflow = 0;

        double peakDemand = 0;

        double congestionCost = 0;

        double historicalCost = 0;

        double densityCost = 0;

        double peakDensity = 0;

        List<TileCost> tileCosts = new ArrayList<>();

        for (int i = 0; i < bins.size(); i++) {

            Bin bin = bins.get(i);

            double routingCapacity = Math.max(

                    1.0,

                    bin.routingCapacity()
            );

            double demandRatio =

                    demand[i] / routingCapacity;

            double overflow = Math.max(

                    0,

                    demand[i]

                        - bin.routingCapacity()

                            * options.targetRoutingDemand()
            );

            congestionCost +=

                    demand[i] * demand[i] / routingCapacity

                    + overflow * overflow / routingCapacity;

            historicalCost +=

                    demand[i] * bin.historicalPressure();

            predictedDemand += demand[i];

            predictedOverflow += overflow;

            peakDemand = Math.max(

                    peakDemand,

                    demandRatio
            );

            // ==================================
            // CELL DENSITY PENALTY
            // ==================================

            double rowCapacity = Math.max(

                    1.0,

                    bin.placementCapacity()
            );

            double density = cellArea[i] / rowCapacity;

            double excessDensity = Math.max(

                    0,

                    density - options.targetCellDensity()
            );

            densityCost += rowCapacity * (

                    density * density

                    + 4.0 * excessDensity * excessDensity
            );

            peakDensity = Math.max(

                    peakDensity,

                    density
            );

            tileCosts.add(

                    new TileCost(

                            bin.id(),

                            bin.x(),

                            bin.y(),

                            bin.width(),

                            bin.height(),

                            bin.placementCapacity(),

                            cellArea[i],

                            bin.routingCapacity(),

                            demand[i],

                            demandRatio,

                            overflow,

                            density,

                            bin.historicalPressure()
                    )
            );
        }

        netCosts.sort(

                Comparator.comparingDouble(

                        NetCost::weightedHPWL

                ).reversed()

                .thenComparing(NetCost::electricalNet)
        );

        tileCosts.sort(

                Comparator.comparingDouble(

                        TileCost::demandRatio

                ).reversed()

                .thenComparing(TileCost::tileId)
        );

        return new Evaluation(

                new RawMetrics(

                        totalHPWL,

                        weightedHPWL,

                        predictedDemand,

                        predictedOverflow,

                        peakDemand,

                        congestionCost,

                        historicalCost,

                        densityCost,

                        peakDensity,

                        displacement,

                        totalArea
                ),

                List.copyOf(tileCosts),

                List.copyOf(netCosts),

                List.copyOf(violations)
        );
    }

    // ==========================================
    // NORMALIZED MULTI-OBJECTIVE COST
    // ==========================================

    private static double referenceRatio(

            double value,

            double reference) {

        return value / (

                reference > 0.000000001

                        ? reference

                        : 1.0
        );
    }

    private CostResult normalize(Evaluation evaluation) {

        RawMetrics m = evaluation.metrics();

        Weights weights = options.weights();

        double hpwl = weights.hpwl()

                * referenceRatio(

                        m.weightedHPWL(),

                        referenceMetrics.weightedHPWL()
                );

        double congestion = weights.congestion()

                * referenceRatio(

                        m.congestionCost(),

                        referenceMetrics.congestionCost()
                );

        double historical = weights.historical()

                * referenceRatio(

                        m.historicalCost(),

                        referenceMetrics.historicalCost()
                );

        double density = weights.density()

                * referenceRatio(

                        m.densityCost(),

                        referenceMetrics.densityCost()
                );

        double displacement = weights.displacement()

                * m.displacement()

                / Math.max(

                        1.0,

                        originalPlacement.size()

                            * (double) analysis.tileSize()
                );

        double penalty =

                evaluation.violations().size()

                    * options.illegalPlacementPenalty();

        double total =

                hpwl

                + congestion

                + historical

                + density

                + displacement

                + penalty;

        return new CostResult(

                m,

                hpwl,

                congestion,

                historical,

                density,

                displacement,

                penalty,

                total,

                evaluation.tiles(),

                evaluation.nets(),

                evaluation.violations()
        );
    }

    // ==========================================
    // PUBLIC COST ENGINE API
    // ==========================================

    public CostResult evaluate(List<PlacedGate> placement) {

        return normalize(calculate(placement));
    }

    public CostResult getBaseline() {

        return baseline;
    }

    public List<PlacedGate> getOriginalPlacement() {

        return originalPlacement;
    }

    public List<PinTemplate> getPinTemplates() {

        return pinTemplates;
    }

    public FloorplanConfig getFloorplan() {

        return floorplan;
    }

    public String getOriginalStrategy() {

        return originalStrategy;
    }

    public Options getOptions() {

        return options;
    }

    // ==========================================
    // IMMUTABLE GATE RELOCATION
    // ==========================================

    public static List<PlacedGate> moveGate(

            List<PlacedGate> placement,

            String instanceName,

            int x,

            int y,

            int rowIndex) {

        List<PlacedGate> result = new ArrayList<>();

        boolean found = false;

        for (PlacedGate gate : placement) {

            if (gate.instanceName().equals(instanceName)) {

                result.add(

                        new PlacedGate(

                                gate.instanceName(),

                                gate.gateType(),

                                gate.width(),

                                gate.height(),

                                x,

                                y,

                                rowIndex
                        )
                );

                found = true;

            } else {

                result.add(gate);
            }
        }

        if (!found) {

            throw new IllegalArgumentException(

                    "Unknown gate: " + instanceName
            );
        }

        return List.copyOf(result);
    }

    // ==========================================
    // SAME-SIZE GATE SWAP
    // ==========================================

    public static List<PlacedGate> swapSameSize(

            List<PlacedGate> placement,

            String firstName,

            String secondName) {

        Map<String, PlacedGate> index = indexGates(placement);

        PlacedGate first = index.get(firstName);

        PlacedGate second = index.get(secondName);

        if (first == null || second == null) {

            throw new IllegalArgumentException("Unknown swap gate");
        }

        if (firstName.equals(secondName)) {

            throw new IllegalArgumentException(

                    "Cannot swap a gate with itself"
            );
        }

        if (first.width() != second.width()

                || first.height() != second.height()) {

            throw new IllegalArgumentException(

                    "Gate dimensions differ"
            );
        }

        List<PlacedGate> result = moveGate(

                placement,

                firstName,

                second.x(),

                second.y(),

                second.rowIndex()
        );

        return moveGate(

                result,

                secondName,

                first.x(),

                first.y(),

                first.rowIndex()
        );
    }

    // ==========================================
    // DIAGNOSTIC CANDIDATE EVALUATION
    // ==========================================

    private List<SwapTrial> evaluateSampleSwaps(

            int maximumTrials) {

        List<SwapTrial> trials = new ArrayList<>();

        List<PlacementCongestionAnalyzer.CellPressure>

                rankedCells = analysis.cells();

        for (int i = 0;

                i < rankedCells.size();

                i++) {

            PlacedGate first = originalIndex.get(

                    rankedCells.get(i).instanceName()
            );

            for (int j = i + 1;

                    j < rankedCells.size();

                    j++) {

                PlacedGate second = originalIndex.get(

                        rankedCells.get(j).instanceName()
                );

                if (first.width() != second.width()

                        || first.height() != second.height()) {

                    continue;
                }

                List<PlacedGate> candidate = swapSameSize(

                        originalPlacement,

                        first.instanceName(),

                        second.instanceName()
                );

                CostResult cost = evaluate(candidate);

                trials.add(

                        new SwapTrial(

                                trials.size() + 1,

                                first.instanceName(),

                                second.instanceName(),

                                cost.isLegal(),

                                cost.metrics().hpwl(),

                                cost.metrics().congestionCost(),

                                cost.metrics().densityCost(),

                                cost.metrics().displacement(),

                                cost.totalCost(),

                                baseline.totalCost()

                                    - cost.totalCost()
                        )
                );

                if (trials.size() >= maximumTrials) {

                    return List.copyOf(trials);
                }
            }
        }

        return List.copyOf(trials);
    }

    // ==========================================
    // REPORT FORMATTING
    // ==========================================

    private static String format(double value) {

        return String.format(

                Locale.US,

                "%.6f",

                value
        );
    }

    private static String csv(Object... values) {

        StringBuilder line = new StringBuilder();

        for (int i = 0; i < values.length; i++) {

            if (i > 0) {

                line.append(',');
            }

            Object value = values[i];

            if (value instanceof Number

                    || value instanceof Boolean) {

                line.append(value);

            } else {

                line.append('"')

                        .append(

                                String.valueOf(value)

                                        .replace("\"", "\"\"")

                        )

                        .append('"');
            }
        }

        return line.append('\n').toString();
    }

    private String summary(List<SwapTrial> trials) {

        RawMetrics m = baseline.metrics();

        long legalTrials = trials.stream()

                .filter(SwapTrial::legal)

                .count();

        long improvingTrials = trials.stream()

                .filter(SwapTrial::legal)

                .filter(trial -> trial.improvement() > 0)

                .count();

        double bestCost = trials.stream()

                .filter(SwapTrial::legal)

                .mapToDouble(SwapTrial::cost)

                .min()

                .orElse(baseline.totalCost());

        return """

                ==========================================

                SILICONROUTE V15 - PLACEMENT COST MODEL

                DAY 16 - STEP 2

                ==========================================
                """

                + "\nModule: " + analysis.module()

                + "\nPhysical gates: " + originalPlacement.size()

                + "\nPhysical pins: " + pinTemplates.size()

                + "\nElectrical nets: " + netTemplates.size()

                + "\nOriginal placement strategy: " + originalStrategy

                + "\nReference connectivity: "

                + String.format(

                        Locale.US,

                        "%.4f",

                        analysis.connectivityPercentage()

                ) + "%"

                + "\nTotal HPWL: " + m.hpwl()

                + "\nWeighted HPWL: " + format(m.weightedHPWL())

                + "\nEstimated routing demand: "

                + format(m.predictedDemand())

                + "\nEstimated routing overflow: "

                + format(m.predictedOverflow())

                + "\nPeak demand ratio: "

                + format(m.peakDemandRatio())

                + "\nRaw congestion cost: "

                + format(m.congestionCost())

                + "\nRaw historical cost: "

                + format(m.historicalCost())

                + "\nRaw density cost: "

                + format(m.densityCost())

                + "\nPeak placement density: "

                + format(m.peakDensity())

                + "\nTotal cell area: " + m.totalCellArea()

                + "\nTotal displacement: " + m.displacement()

                + "\nHPWL component: "

                + format(baseline.hpwlComponent())

                + "\nCongestion component: "

                + format(baseline.congestionComponent())

                + "\nHistorical component: "

                + format(baseline.historicalComponent())

                + "\nDensity component: "

                + format(baseline.densityComponent())

                + "\nDisplacement component: "

                + format(baseline.displacementComponent())

                + "\nLegality penalty: "

                + format(baseline.legalityPenalty())

                + "\nBASELINE TOTAL PLACEMENT COST: "

                + format(baseline.totalCost())

                + "\nDiagnostic swaps evaluated: "

                + trials.size()

                + "\nLegal diagnostic swaps: " + legalTrials

                + "\nImproving diagnostic swaps: " + improvingTrials

                + "\nBest legal sampled swap cost: "

                + format(bestCost)

                + "\nCandidate placement committed: NO"

                + "\nActual routing of candidates: NOT PERFORMED"

                + "\nActual connectivity improvement: NOT MEASURED"

                + "\nReference routing capacities: FIXED"

                + "\nManufacturing sign-off: NOT PERFORMED\n";
    }

    private static Path write(

            String filename,

            String content) throws IOException {

        Path path = REPORT_DIRECTORY.resolve(filename);

        Files.writeString(path, content);

        return path;
    }

    // ==========================================
    // SIX PLACEMENT COST REPORTS
    // ==========================================

    private List<Path> exportReports(

            List<SwapTrial> trials) throws IOException {

        Files.createDirectories(REPORT_DIRECTORY);

        List<Path> files = new ArrayList<>();

        // REPORT 1: MAIN COST SUMMARY

        files.add(write(

                "alu_placement_cost_summary.txt",

                summary(trials)
        ));

        // REPORT 2: BASELINE TILE COSTS

        StringBuilder tiles = new StringBuilder(

                "Tile,X,Y,Width,Height,Placement_Capacity,"

                + "Occupied_Cell_Area,Routing_Capacity,"

                + "Estimated_Demand,Demand_Ratio,"

                + "Estimated_Overflow,Density,Historical_Pressure\n"
        );

        for (TileCost tile : baseline.tiles()) {

            tiles.append(csv(

                    tile.tileId(),

                    tile.x(),

                    tile.y(),

                    tile.width(),

                    tile.height(),

                    tile.placementCapacity(),

                    tile.occupiedCellArea(),

                    tile.routingCapacity(),

                    tile.estimatedDemand(),

                    tile.demandRatio(),

                    tile.estimatedOverflow(),

                    tile.density(),

                    tile.historicalPressure()
            ));
        }

        files.add(write(

                "alu_baseline_tile_costs.csv",

                tiles.toString()
        ));

        // REPORT 3: NET HPWL AND CRITICALITY

        StringBuilder nets = new StringBuilder(

                "Electrical_Net,Net_Name,Pins,HPWL,"

                + "Criticality_Weight,Weighted_HPWL\n"
        );

        for (NetCost net : baseline.nets()) {

            nets.append(csv(

                    net.electricalNet(),

                    net.netName(),

                    net.pins(),

                    net.hpwl(),

                    net.criticalityWeight(),

                    net.weightedHPWL()
            ));
        }

        files.add(write(

                "alu_baseline_net_costs.csv",

                nets.toString()
        ));

        // REPORT 4: ORIGINAL PHYSICAL GATE PLACEMENT

        StringBuilder gates = new StringBuilder(

                "Instance_Name,Gate_Type,X,Y,Width,Height,Row\n"
        );

        for (PlacedGate gate : originalPlacement) {

            gates.append(csv(

                    gate.instanceName(),

                    gate.gateType(),

                    gate.x(),

                    gate.y(),

                    gate.width(),

                    gate.height(),

                    gate.rowIndex()
            ));
        }

        files.add(write(

                "alu_original_placement.csv",

                gates.toString()
        ));

        // REPORT 5: IMMUTABLE PHYSICAL PIN OFFSETS

        StringBuilder pins = new StringBuilder(

                "Pin_Identity,Owner,Electrical_Net,External,"

                + "Offset_X,Offset_Y,Layer\n"
        );

        for (PinTemplate pin : pinTemplates) {

            pins.append(csv(

                    pin.identity(),

                    pin.owner(),

                    pin.electricalNet(),

                    pin.external(),

                    pin.offsetX(),

                    pin.offsetY(),

                    pin.layer()
            ));
        }

        files.add(write(

                "alu_placement_pin_offsets.csv",

                pins.toString()
        ));

        // REPORT 6: DIAGNOSTIC SWAP COMPARISON

        StringBuilder swaps = new StringBuilder(

                "Trial,First_Gate,Second_Gate,Legal,"

                + "HPWL,Congestion_Cost,Density_Cost,"

                + "Displacement,Total_Cost,Improvement\n"
        );

        for (SwapTrial trial : trials) {

            swaps.append(csv(

                    trial.number(),

                    trial.first(),

                    trial.second(),

                    trial.legal(),

                    trial.hpwl(),

                    trial.congestion(),

                    trial.density(),

                    trial.displacement(),

                    trial.cost(),

                    trial.improvement()
            ));
        }

        files.add(write(

                "alu_placement_swap_evaluation.csv",

                swaps.toString()
        ));

        return List.copyOf(files);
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

        Weights weights = Weights.createDefault();

        check(

                "Default HPWL weight",

                weights.hpwl() == 0.40
        );

        check(

                "Default weights normalized",

                Math.abs(

                        weights.hpwl()

                        + weights.congestion()

                        + weights.historical()

                        + weights.density()

                        + weights.displacement()

                        - 1.0

                ) < 0.000001
        );

        boolean rejected = false;

        try {

            new Weights(1, 1, 1, 1, 1);

        } catch (IllegalArgumentException exception) {

            rejected = true;
        }

        check(

                "Invalid cost weights rejected",

                rejected
        );

        check(

                "Rectangle intersection area verified",

                intersectionArea(

                        0, 0, 4, 4,

                        2, 2, 4, 4

                ) == 4
        );

        check(

                "Disjoint rectangles have zero intersection",

                intersectionArea(

                        0, 0, 2, 2,

                        5, 5, 2, 2

                ) == 0
        );

        check(

                "Touching rectangles have zero overlap",

                intersectionArea(

                        0, 0, 2, 2,

                        2, 0, 2, 2

                ) == 0
        );

        check(

                "Reference normalization verified",

                referenceRatio(50, 100) == 0.5
        );

        check(

                "Zero-reference normalization finite",

                Double.isFinite(referenceRatio(10, 0))
        );
    }

    // ==========================================
    // MAIN INTEGRATION TEST PROGRAM
    // ==========================================

    public static void main(String[] args)

            throws IOException {

        passedTests = 0;

        long totalStart = System.nanoTime();

        System.out.println(

                "=========================================="
        );

        System.out.println(

                "SILICONROUTE V15 - PLACEMENT COST MODEL"
        );

        System.out.println(

                "DAY 16 - STEP 2"
        );

        System.out.println(

                "=========================================="
        );

        // ======================================
        // PHASE 1: SYNTHETIC TESTS
        // ======================================

        System.out.println(

                "\nPHASE 1: COST MODEL SYNTHETIC TESTS"
        );

        syntheticTests();

        // ======================================
        // PHASE 2: REFERENCE PHYSICAL MODEL
        // ======================================

        System.out.println(

                "\nPHASE 2: ACTUAL ALU PHYSICAL PLACEMENT"
        );

        YosysDesign alu =

                new YosysNetlistImporter()

                        .importNetlist(

                                EDA_DIRECTORY.resolve(

                                        "alu_4bit.json"
                                )
                        );

        DesignRoutingResult originalRouting =

                new MultiLayerRouter().route(alu);

        RoutingConfig config = originalRouting.getNetlist()

                .getConfig()

                .withLayerCount(4)

                .withSearchLimits(250000, 4);

        PhysicalNetlist netlist =

                PhysicalNetlistBuilder.build(

                        alu,

                        config
                );

        Map<GridPoint, ?> originalOwners = Map.copyOf(

                originalRouting.getGrid().getWireOwners()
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

        // ======================================
        // PHASE 3: IMPORT STEP 1 ANALYSIS
        // ======================================

        System.out.println(

                "\nPHASE 3: CONGESTION REFERENCE INTEGRATION"
        );

        Path previousCostInput = EDA_DIRECTORY.resolve(

                "placement_congestion_reports"

        ).resolve(

                "alu_cell_congestion_ranking.csv"
        );

        check(

                "Step 1 cell congestion report exists",

                Files.isRegularFile(previousCostInput)
        );

        PlacementCongestionAnalyzer.Result analysis =

                new PlacementCongestionAnalyzer()

                        .analyze(

                                netlist,

                                EDA_DIRECTORY.resolve(

                                        "negotiated_reports"
                                )
                        );

        check(

                "Actual 46.1224% ALU reference verified",

                analysis.connectedSinks() == 113

                        && analysis.failedSinks() == 132
        );

        check(

                "7509 congestion resource records available",

                analysis.historicalResourceRecords() == 7509
        );

        // ======================================
        // PHASE 4: BASELINE COST EVALUATION
        // ======================================

        System.out.println(

                "\nPHASE 4: BASELINE PHYSICAL COST CALCULATION"
        );

        PlacementCostModel model = new PlacementCostModel(

                alu,

                netlist,

                analysis
        );

        CostResult baseline = model.getBaseline();

        List<PlacedGate> original =

                model.getOriginalPlacement();

        check(

                "Original gate placement independently legal",

                baseline.isLegal()
        );

        check(

                "All physical gate rectangles reconstructed",

                original.size() == 119
        );

        check(

                "Physical pin offsets reconstructed",

                model.getPinTemplates().size() == 375
        );

        check(

                "18 external pins remain fixed",

                model.getPinTemplates().stream()

                        .filter(PinTemplate::external)

                        .count() == 18
        );

        check(

                "Original cell area reproduced",

                baseline.metrics().totalCellArea() == 1017
        );

        long expectedHPWL =

                netlist.getNetIndex().values().stream()

                        .mapToLong(RoutingNet::calculateHPWL)

                        .sum();

        check(

                "Original physical HPWL independently reproduced",

                baseline.metrics().hpwl() == expectedHPWL
        );

        check(

                "Weighted HPWL accounts for failed-net criticality",

                baseline.metrics().weightedHPWL()

                        >= baseline.metrics().hpwl()
        );

        check(

                "Estimated routing demand conserved",

                Math.abs(

                        baseline.metrics().predictedDemand()

                        - baseline.metrics().weightedHPWL()

                ) < 0.000001
        );

        check(

                "Cell area conserved across spatial tiles",

                baseline.tiles().stream()

                        .mapToLong(TileCost::occupiedCellArea)

                        .sum() == 1017
        );

        check(

                "Original placement displacement is zero",

                baseline.metrics().displacement() == 0
        );

        check(

                "Original placement penalty is zero",

                baseline.legalityPenalty() == 0
        );

        check(

                "Baseline cost finite and positive",

                Double.isFinite(baseline.totalCost())

                        && baseline.totalCost() > 0
        );

        // ======================================
        // PHASE 5: CANDIDATE LEGALITY TESTS
        // ======================================

        System.out.println(

                "\nPHASE 5: CANDIDATE PLACEMENT VALIDATION"
        );

        CostResult repeated = model.evaluate(original);

        check(

                "Repeated evaluation deterministic",

                repeated.metrics().equals(baseline.metrics())

                        && repeated.totalCost() == baseline.totalCost()
        );

        PlacedGate first = original.get(0);

        PlacedGate second = original.get(1);

        List<PlacedGate> overlapping = moveGate(

                original,

                first.instanceName(),

                second.x(),

                second.y(),

                second.rowIndex()
        );

        CostResult overlap = model.evaluate(overlapping);

        check(

                "Overlapping candidate detected",

                !overlap.isLegal()
        );

        check(

                "Illegal placement receives positive penalty",

                overlap.legalityPenalty() > 0
        );

        check(

                "Illegal overlap cost exceeds baseline",

                overlap.totalCost() > baseline.totalCost()
        );

        List<PlacedGate> outside = moveGate(

                original,

                first.instanceName(),

                0,

                first.y(),

                first.rowIndex()
        );

        check(

                "Outside-core candidate detected",

                !model.evaluate(outside).isLegal()
        );

        boolean missingRejected = false;

        try {

            model.evaluate(

                    original.subList(1, original.size())
            );

        } catch (IllegalArgumentException exception) {

            missingRejected = true;
        }

        check(

                "Missing-gate candidate rejected",

                missingRejected
        );

        // ======================================
        // PHASE 6: DIAGNOSTIC GATE SWAPS
        // ======================================

        System.out.println(

                "\nPHASE 6: SAMPLE PLACEMENT COST COMPARISON"
        );

        List<SwapTrial> trials =

                model.evaluateSampleSwaps(20);

        check(

                "Twenty diagnostic swaps evaluated",

                trials.size() == 20
        );

        check(

                "Legal same-size swaps identified",

                trials.stream().anyMatch(SwapTrial::legal)
        );

        check(

                "Candidate cost values are finite",

                trials.stream()

                        .allMatch(

                                trial ->

                                        Double.isFinite(trial.cost())
                        )
        );

        check(

                "Candidate displacement measured",

                trials.stream()

                        .allMatch(

                                trial -> trial.displacement() > 0
                        )
        );

        for (SwapTrial trial : trials) {

            System.out.println(

                    "SWAP " + trial.number()

                    + " | Legal: " + trial.legal()

                    + " | HPWL: " + trial.hpwl()

                    + " | Cost: " + format(trial.cost())

                    + " | Improvement: "

                    + format(trial.improvement())
            );
        }

        check(

                "Original placement remains unchanged",

                model.evaluate(original).metrics()

                        .equals(baseline.metrics())
        );

        check(

                "Original baseline routing remains unchanged",

                originalRouting.getGrid().getWireOwners()

                        .equals(originalOwners)
        );

        boolean immutable = false;

        try {

            model.getOriginalPlacement().clear();

        } catch (UnsupportedOperationException exception) {

            immutable = true;
        }

        check(

                "Original placement collection immutable",

                immutable
        );

        // ======================================
        // PHASE 7: EXPORT
        // ======================================

        System.out.println(

                "\nPHASE 7: PLACEMENT COST REPORT EXPORT"
        );

        List<Path> reports = model.exportReports(trials);

        check(

                "Six placement cost reports exported",

                reports.size() == 6
        );

        boolean validFiles = true;

        for (Path report : reports) {

            if (!Files.isRegularFile(report)

                    || Files.size(report) == 0) {

                validFiles = false;
            }

            System.out.println(

                    "EXPORTED: " + report.getFileName()
            );
        }

        check(

                "Exported placement cost reports verified",

                validFiles
        );

        // ======================================
        // FINAL REPORT
        // ======================================

        System.out.println(model.summary(trials));

        System.out.println(

                "=========================================="
        );

        System.out.println(

                "ALL " + passedTests

                    + " PLACEMENT COST MODEL TESTS PASSED!"
        );

        System.out.println(

                "=========================================="
        );

        System.out.println(

                "119 PHYSICAL GATE RECTANGLES VERIFIED!"
        );

        System.out.println(

                "375 PHYSICAL PIN OFFSETS VERIFIED!"
        );

        System.out.println(

                "WEIGHTED HPWL ENGINE: READY"
        );

        System.out.println(

                "CONGESTION COST ENGINE: READY"
        );

        System.out.println(

                "HISTORICAL PENALTY ENGINE: READY"
        );

        System.out.println(

                "CELL DENSITY ENGINE: READY"
        );

        System.out.println(

                "PLACEMENT LEGALITY VALIDATION: READY"
        );

        System.out.println(

                "20 DIAGNOSTIC SWAP EVALUATIONS COMPLETE!"
        );

        System.out.println(

                "CANDIDATE PLACEMENT COMMITTED: NO"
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

                "DAY 16 STEP 2 COMPLETE!"
        );

        System.out.println(

                "NEXT: CongestionAwareGatePlacer.java"
        );

        System.out.println(

                "=========================================="
        );
    }
}