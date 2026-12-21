package com.siliconroute.closure;

import java.awt.BasicStroke;
import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.Dimension;
import java.awt.FlowLayout;
import java.awt.Font;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.awt.GraphicsEnvironment;
import java.awt.RenderingHints;
import java.awt.Toolkit;

import java.awt.event.MouseEvent;

import java.awt.geom.Ellipse2D;
import java.awt.geom.Line2D;
import java.awt.geom.Rectangle2D;
import java.awt.geom.RoundRectangle2D;

import java.awt.image.BufferedImage;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import javax.imageio.ImageIO;

import javax.swing.BorderFactory;
import javax.swing.JButton;
import javax.swing.JCheckBox;
import javax.swing.JComboBox;
import javax.swing.JFrame;
import javax.swing.JLabel;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JScrollPane;
import javax.swing.JTabbedPane;
import javax.swing.JTable;
import javax.swing.JTextField;
import javax.swing.RowFilter;
import javax.swing.SwingUtilities;
import javax.swing.ToolTipManager;

import javax.swing.event.DocumentEvent;
import javax.swing.event.DocumentListener;

import javax.swing.table.DefaultTableModel;
import javax.swing.table.TableRowSorter;

import com.siliconroute.eda.YosysCell.BitRef;

import com.siliconroute.realrouting.RoutingNet;
import com.siliconroute.realrouting.RoutingPin;
import com.siliconroute.realrouting.RoutingPin.GridPoint;

import com.siliconroute.pinaccess.AccessAwareNetlistBuilder;
import com.siliconroute.pinaccess.AccessAwareNetlistBuilder.AccessNetlist;

import com.siliconroute.pinaccess.PinAccessVisualizer;

import com.siliconroute.closure.RoutingClosureValidator.Edge;
import com.siliconroute.closure.RoutingClosureValidator.Result;
import com.siliconroute.closure.RoutingClosureValidator.SinkResult;
import com.siliconroute.closure.RoutingClosureValidator.FailureType;

public final class RoutingClosureVisualizer {

    public static final String VERSION = "V17";

    public static final int PNG_WIDTH = 2400;

    public static final int PNG_HEIGHT = 1800;

    private static final int LOGICAL_WIDTH = 1600;

    private static final int LOGICAL_HEIGHT = 1200;

    private static final Path EDA_DIRECTORY = Path.of(
            System.getProperty("user.home"),
            "Documents",
            "SiliconRoute_EDA"
    );

    private static final Path EXPORT_DIRECTORY =
            EDA_DIRECTORY.resolve(
                    "closure_visuals"
            );

    private static final Color BACKGROUND =
            new Color(10, 18, 30);

    private static final Color PANEL =
            new Color(18, 31, 46);

    private static final Color BORDER =
            new Color(43, 62, 80);

    private static final Color TEXT =
            new Color(229, 237, 246);

    private static final Color MUTED =
            new Color(144, 164, 185);

    private static final Color GREEN =
            new Color(45, 212, 151);

    private static final Color RED =
            new Color(248, 104, 113);

    private static final Color AMBER =
            new Color(250, 190, 65);

    private static final Color[] METAL_COLORS = {

            new Color(56, 189, 248),

            new Color(52, 211, 153),

            new Color(192, 132, 252),

            new Color(250, 204, 80)
    };

    private static int passedTests;

    private RoutingClosureVisualizer() {
    }

    // ==========================================
    // DASHBOARD DATA MODELS
    // ==========================================

    public enum Heatmap {

        NONE,

        OCCUPANCY_DENSITY,

        FAILED_SINK_DENSITY,

        OVER_CELL_USAGE
    }

    public record Snapshot(
            String name,
            Map<BitRef, List<List<GridPoint>>> paths,
            Result validation
    ) {

        public Snapshot {

            paths =
                    ClosureNegotiatedRouter.immutablePaths(
                            paths
                    );
        }
    }

    public record ConvergencePoint(
            int round,
            int overusedNodes,
            long excessDemand,
            int legalConnected
    ) {
    }

    public record Data(
            AccessNetlist access,
            List<Snapshot> snapshots,
            List<ConvergencePoint> convergence
    ) {

        public Data {

            snapshots = List.copyOf(snapshots);

            convergence = List.copyOf(convergence);
        }

        public Snapshot finalSnapshot() {

            return snapshots.get(
                    snapshots.size() - 1
            );
        }

        public Result finalResult() {

            return finalSnapshot()
                    .validation();
        }
    }

    private record NetChoice(
            String label,
            BitRef bit
    ) {

        @Override
        public String toString() {

            return label;
        }
    }

    private record Viewport(
            double x,
            double y,
            double scale,
            int gridWidth,
            int gridHeight
    ) {

        double px(int gridX) {

            return x
                    + (gridX + 0.5)
                    * scale;
        }

        double py(int gridY) {

            return y
                    + (gridY + 0.5)
                    * scale;
        }

        boolean contains(
                double screenX,
                double screenY
        ) {

            return screenX >= x
                    && screenY >= y
                    && screenX < x
                            + gridWidth * scale
                    && screenY < y
                            + gridHeight * scale;
        }
    }

    // ==========================================
    // CSV READING
    // ==========================================

    private static List<String> parseCsv(
            String line
    ) {

        List<String> values =
                new ArrayList<>();

        StringBuilder current =
                new StringBuilder();

        boolean quoted = false;

        for (int index = 0;
                index < line.length();
                index++) {

            char character =
                    line.charAt(index);

            if (character == '"') {

                if (quoted
                        && index + 1 < line.length()
                        && line.charAt(index + 1)
                                == '"') {

                    current.append('"');

                    index++;

                } else {

                    quoted = !quoted;
                }

            } else if (character == ','
                    && !quoted) {

                values.add(
                        current.toString()
                );

                current.setLength(0);

            } else {

                current.append(character);
            }
        }

        values.add(
                current.toString()
        );

        return values;
    }

    private static long readSummaryValue(
            Path file,
            String label
    ) throws IOException {

        for (String line :
                Files.readAllLines(file)) {

            if (line.startsWith(label)) {

                return Long.parseLong(
                        line.substring(
                                label.length()
                        ).trim()
                );
            }
        }

        throw new IOException(
                "Missing summary field: "
                        + label
        );
    }

    private static List<ConvergencePoint>
            loadConvergence(
                    int referenceConnected
            ) throws IOException {

        Path directory =
                EDA_DIRECTORY.resolve(
                        "closure_negotiation_reports"
                );

        Path summary =
                directory.resolve(
                        "alu_closure_negotiation_summary.txt"
                );

        Path csv =
                directory.resolve(
                        "alu_closure_negotiation_convergence.csv"
                );

        List<ConvergencePoint> result =
                new ArrayList<>();

        result.add(
                new ConvergencePoint(
                        0,
                        (int) readSummaryValue(
                                summary,
                                "Initial overused nodes:"
                        ),
                        readSummaryValue(
                                summary,
                                "Initial excess demand:"
                        ),
                        referenceConnected
                )
        );

        List<String> lines =
                Files.readAllLines(csv);

        List<String> header =
                parseCsv(lines.get(0));

        int roundIndex =
                header.indexOf("Round");

        int overuseIndex =
                header.indexOf("Overused_Nodes");

        int excessIndex =
                header.indexOf("Excess_Demand");

        int legalIndex =
                header.indexOf(
                        "Best_Legal_Connected"
                );

        if (roundIndex < 0
                || overuseIndex < 0
                || excessIndex < 0
                || legalIndex < 0) {

            throw new IOException(
                    "Invalid convergence CSV header"
            );
        }

        for (int index = 1;
                index < lines.size();
                index++) {

            if (lines.get(index).isBlank()) {

                continue;
            }

            List<String> row =
                    parseCsv(
                            lines.get(index)
                    );

            result.add(
                    new ConvergencePoint(
                            Integer.parseInt(
                                    row.get(roundIndex)
                            ),
                            Integer.parseInt(
                                    row.get(overuseIndex)
                            ),
                            Long.parseLong(
                                    row.get(excessIndex)
                            ),
                            Integer.parseInt(
                                    row.get(legalIndex)
                            )
                    )
            );
        }

        return List.copyOf(result);
    }

    // ==========================================
    // LOAD ACTUAL VALIDATED ROUTING DATA
    // ==========================================

    public static Data loadData()
            throws Exception {

        RoutingClosureValidator.Data validation =
                RoutingClosureValidator.loadData();

        AccessNetlist access =
                validation.access();

        List<Snapshot> snapshots =
                new ArrayList<>();

        snapshots.add(
                new Snapshot(
                        "V16 resource optimizer",
                        PinAccessVisualizer.loadRoutes(
                                EDA_DIRECTORY.resolve(
                                        "resource_optimization_reports"
                                ).resolve(
                                        "alu_resource_final_routes.csv"
                                ),
                                access
                        ),
                        validation.v16()
                )
        );

        snapshots.add(
                new Snapshot(
                        "V17 negotiated closure",
                        PinAccessVisualizer.loadRoutes(
                                EDA_DIRECTORY.resolve(
                                        "closure_negotiation_reports"
                                ).resolve(
                                        "alu_closure_final_routes.csv"
                                ),
                                access
                        ),
                        validation.step3()
                )
        );

        snapshots.add(
                new Snapshot(
                        "V17 multi-net recovery",
                        PinAccessVisualizer.loadRoutes(
                                EDA_DIRECTORY.resolve(
                                        "multi_net_recovery_reports"
                                ).resolve(
                                        "alu_multi_net_final_routes.csv"
                                ),
                                access
                        ),
                        validation.step4()
                )
        );

        snapshots.add(
                new Snapshot(
                        "V17 final closure optimizer",
                        validation.finalPaths(),
                        validation.finalResult()
                )
        );

        return new Data(
                access,
                snapshots,
                loadConvergence(
                        validation.v16()
                                .connectedSinks()
                )
        );
    }

    // ==========================================
    // DRAWING UTILITIES
    // ==========================================

    private static void text(
            Graphics2D graphics,
            String value,
            double x,
            double y,
            int size,
            Color color,
            boolean bold
    ) {

        graphics.setColor(color);

        graphics.setFont(
                new Font(
                        Font.SANS_SERIF,
                        bold ? Font.BOLD : Font.PLAIN,
                        size
                )
        );

        graphics.drawString(
                value,
                (float) x,
                (float) y
        );
    }

    private static void card(
            Graphics2D graphics,
            double x,
            double y,
            double width,
            double height
    ) {

        RoundRectangle2D rectangle =
                new RoundRectangle2D.Double(
                        x,
                        y,
                        width,
                        height,
                        18,
                        18
                );

        graphics.setColor(PANEL);

        graphics.fill(rectangle);

        graphics.setColor(BORDER);

        graphics.setStroke(
                new BasicStroke(1)
        );

        graphics.draw(rectangle);
    }

    private static Color alpha(
            Color color,
            int alpha
    ) {

        return new Color(
                color.getRed(),
                color.getGreen(),
                color.getBlue(),
                Math.max(
                        0,
                        Math.min(255, alpha)
                )
        );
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

    // ==========================================
    // INTERACTIVE DASHBOARD CANVAS
    // ==========================================

    public static final class DashboardCanvas
            extends JPanel {

        private static final long serialVersionUID = 1L;

        private final Data data;

        private int comparisonIndex = 0;

        private BitRef selectedNet;

        private final boolean[] visibleLayers = {
                true,
                true,
                true,
                true
        };

        private boolean showGates = true;

        private boolean showRoutes = true;

        private boolean showPins = false;

        private boolean showVias = true;

        private boolean showFailures = true;

        private Heatmap heatmap =
                Heatmap.OCCUPANCY_DENSITY;

        public DashboardCanvas(
                Data data
        ) {

            this.data = data;

            setBackground(BACKGROUND);

            setPreferredSize(
                    new Dimension(
                            1440,
                            1080
                    )
            );

            ToolTipManager.sharedInstance()
                    .registerComponent(this);
        }

        public void setComparisonIndex(
                int index
        ) {

            comparisonIndex = index;

            repaint();
        }

        public void setSelectedNet(
                BitRef bit
        ) {

            selectedNet = bit;

            repaint();
        }

        public void setLayerVisible(
                int layer,
                boolean visible
        ) {

            visibleLayers[layer] = visible;

            repaint();
        }

        public void setHeatmap(
                Heatmap heatmap
        ) {

            this.heatmap = heatmap;

            repaint();
        }

        public void setShowGates(
                boolean visible
        ) {

            showGates = visible;

            repaint();
        }

        public void setShowRoutes(
                boolean visible
        ) {

            showRoutes = visible;

            repaint();
        }

        public void setShowPins(
                boolean visible
        ) {

            showPins = visible;

            repaint();
        }

        public void setShowVias(
                boolean visible
        ) {

            showVias = visible;

            repaint();
        }

        public void setShowFailures(
                boolean visible
        ) {

            showFailures = visible;

            repaint();
        }

        private boolean layerVisible(
                int layer
        ) {

            return layer >= 0
                    && layer < visibleLayers.length
                    && visibleLayers[layer];
        }

        @Override
        protected void paintComponent(
                Graphics graphics
        ) {

            super.paintComponent(graphics);

            render(
                    (Graphics2D) graphics,
                    getWidth(),
                    getHeight()
            );
        }

        // ======================================
        // COMPLETE DASHBOARD RENDERING
        // ======================================

        private void render(
                Graphics2D original,
                int width,
                int height
        ) {

            Graphics2D graphics =
                    (Graphics2D) original.create();

            graphics.setRenderingHint(
                    RenderingHints.KEY_ANTIALIASING,
                    RenderingHints.VALUE_ANTIALIAS_ON
            );

            graphics.setRenderingHint(
                    RenderingHints.KEY_TEXT_ANTIALIASING,
                    RenderingHints.VALUE_TEXT_ANTIALIAS_ON
            );

            graphics.setColor(BACKGROUND);

            graphics.fillRect(
                    0,
                    0,
                    width,
                    height
            );

            double scale = Math.min(
                    width / (double) LOGICAL_WIDTH,
                    height / (double) LOGICAL_HEIGHT
            );

            double offsetX =
                    (width
                            - LOGICAL_WIDTH * scale)
                            / 2.0;

            double offsetY =
                    (height
                            - LOGICAL_HEIGHT * scale)
                            / 2.0;

            graphics.translate(
                    offsetX,
                    offsetY
            );

            graphics.scale(
                    scale,
                    scale
            );

            drawHeader(graphics);

            drawMetrics(graphics);

            drawChip(
                    graphics,
                    data.snapshots()
                            .get(comparisonIndex),
                    30,
                    200,
                    760,
                    640
            );

            drawChip(
                    graphics,
                    data.finalSnapshot(),
                    810,
                    200,
                    760,
                    640
            );

            drawConvergence(
                    graphics,
                    30,
                    860,
                    500,
                    290
            );

            drawHistory(
                    graphics,
                    550,
                    860,
                    500,
                    290
            );

            drawDiagnostics(
                    graphics,
                    1070,
                    860,
                    500,
                    290
            );

            text(
                    graphics,
                    "Abstract routing model | "
                            + "Integrity validation passed | "
                            + "Routing incomplete | "
                            + "Manufacturing sign-off not performed",
                    32,
                    1182,
                    15,
                    MUTED,
                    false
            );

            graphics.dispose();
        }

        private void drawHeader(
                Graphics2D graphics
        ) {

            text(
                    graphics,
                    "SiliconRoute V17",
                    30,
                    44,
                    34,
                    TEXT,
                    true
            );

            text(
                    graphics,
                    "Routing closure and electrical integrity",
                    32,
                    72,
                    19,
                    MUTED,
                    false
            );

            text(
                    graphics,
                    data.finalResult().module()
                            + "  |  119 gates  |  4 metal layers",
                    1110,
                    48,
                    17,
                    MUTED,
                    true
            );
        }

        private void metric(
                Graphics2D graphics,
                double x,
                String label,
                String value,
                Color color
        ) {

            card(
                    graphics,
                    x,
                    95,
                    296,
                    85
            );

            text(
                    graphics,
                    label,
                    x + 16,
                    120,
                    16,
                    MUTED,
                    false
            );

            text(
                    graphics,
                    value,
                    x + 16,
                    158,
                    30,
                    color,
                    true
            );
        }

        private void drawMetrics(
                Graphics2D graphics
        ) {

            Result result =
                    data.finalResult();

            metric(
                    graphics,
                    30,
                    "Legal connectivity",
                    percentage(
                            result.connectivity()
                    ),
                    GREEN
            );

            metric(
                    graphics,
                    341,
                    "Connected sinks",
                    result.connectedSinks()
                            + " / "
                            + result.totalSinks(),
                    GREEN
            );

            metric(
                    graphics,
                    652,
                    "Fully routed nets",
                    result.completeNets()
                            + " / "
                            + result.totalNets(),
                    TEXT
            );

            metric(
                    graphics,
                    963,
                    "Disconnected sinks",
                    String.valueOf(
                            result.disconnectedSinks()
                    ),
                    AMBER
            );

            metric(
                    graphics,
                    1274,
                    "Shorts / integrity issues",
                    result.shortNodes()
                            + " / "
                            + result.issues().size(),
                    GREEN
            );
        }

        // ======================================
        // PHYSICAL CHIP VIEWPORT
        // ======================================

        private Viewport viewport(
                double x,
                double y,
                double width,
                double height
        ) {

            int gridWidth =
                    data.access()
                            .getConfig()
                            .getGridWidth();

            int gridHeight =
                    data.access()
                            .getConfig()
                            .getGridHeight();

            double scale = Math.min(
                    (width - 40)
                            / gridWidth,
                    (height - 120)
                            / gridHeight
            );

            double drawWidth =
                    gridWidth * scale;

            double drawHeight =
                    gridHeight * scale;

            return new Viewport(
                    x + (width - drawWidth) / 2.0,
                    y + 78
                            + (height - 120 - drawHeight)
                                    / 2.0,
                    scale,
                    gridWidth,
                    gridHeight
            );
        }

        private void drawChip(
                Graphics2D graphics,
                Snapshot snapshot,
                double x,
                double y,
                double width,
                double height
        ) {

            card(
                    graphics,
                    x,
                    y,
                    width,
                    height
            );

            text(
                    graphics,
                    snapshot.name(),
                    x + 18,
                    y + 32,
                    24,
                    TEXT,
                    true
            );

            Result result =
                    snapshot.validation();

            text(
                    graphics,
                    percentage(result.connectivity())
                            + "  |  Sinks "
                            + result.connectedSinks()
                            + "/"
                            + result.totalSinks()
                            + "  |  Nets "
                            + result.completeNets()
                            + "/"
                            + result.totalNets(),
                    x + 18,
                    y + 58,
                    16,
                    GREEN,
                    true
            );

            Viewport view = viewport(
                    x,
                    y,
                    width,
                    height
            );

            graphics.setColor(BACKGROUND);

            graphics.fill(
                    new Rectangle2D.Double(
                            view.x(),
                            view.y(),
                            view.gridWidth()
                                    * view.scale(),
                            view.gridHeight()
                                    * view.scale()
                    )
            );

            if (showGates) {

                drawGates(
                        graphics,
                        view
                );
            }

            if (heatmap != Heatmap.NONE) {

                drawHeatmap(
                        graphics,
                        view,
                        snapshot
                );
            }

            if (showRoutes) {

                drawRoutes(
                        graphics,
                        view,
                        snapshot
                );
            }

            if (showPins) {

                drawPins(
                        graphics,
                        view
                );
            }

            if (showFailures) {

                drawFailedSinks(
                        graphics,
                        view,
                        snapshot
                );
            }

            graphics.setColor(BORDER);

            graphics.setStroke(
                    new BasicStroke(1.8f)
            );

            graphics.draw(
                    new Rectangle2D.Double(
                            view.x(),
                            view.y(),
                            view.gridWidth()
                                    * view.scale(),
                            view.gridHeight()
                                    * view.scale()
                    )
            );

            text(
                    graphics,
                    "Wire length "
                            + result.wireLength()
                            + "   |   Vias "
                            + result.vias()
                            + "   |   Open nets "
                            + result.openNets(),
                    x + 18,
                    y + height - 18,
                    16,
                    MUTED,
                    false
            );
        }

        // ======================================
        // DRAW REAL PHYSICAL GATES
        // ======================================

        private void drawGates(
                Graphics2D graphics,
                Viewport view
        ) {

            Color[] gateColors = {

                    new Color(34, 91, 103),

                    new Color(72, 71, 135),

                    new Color(106, 78, 49),

                    new Color(52, 96, 78),

                    new Color(105, 64, 100)
            };

            for (var gate :
                    data.access()
                            .getNetlist()
                            .getPlacedGates()) {

                int colorIndex =
                        Math.floorMod(
                                gate.gateType().hashCode(),
                                gateColors.length
                        );

                Rectangle2D rectangle =
                        new Rectangle2D.Double(
                                view.x()
                                        + gate.x()
                                        * view.scale(),
                                view.y()
                                        + gate.y()
                                        * view.scale(),
                                gate.width()
                                        * view.scale(),
                                gate.height()
                                        * view.scale()
                        );

                graphics.setColor(
                        gateColors[colorIndex]
                );

                graphics.fill(rectangle);

                graphics.setColor(
                        alpha(MUTED, 125)
                );

                graphics.setStroke(
                        new BasicStroke(0.8f)
                );

                graphics.draw(rectangle);
            }
        }

        // ======================================
        // TRUE RESOURCE HEATMAP
        // ======================================

        private void drawHeatmap(
                Graphics2D graphics,
                Viewport view,
                Snapshot snapshot
        ) {

            int tileSize = 4;

            int columns =
                    (view.gridWidth()
                            + tileSize - 1)
                            / tileSize;

            int rows =
                    (view.gridHeight()
                            + tileSize - 1)
                            / tileSize;

            double[][] values =
                    new double[columns][rows];

            double[][] capacities =
                    new double[columns][rows];

            for (GridPoint point :
                    data.access().getNodes()) {

                if (!layerVisible(
                        point.layer()
                )) {

                    continue;
                }

                if (heatmap
                        == Heatmap.OVER_CELL_USAGE
                        && !data.access()
                                .getRelaxedNodes()
                                .contains(point)) {

                    continue;
                }

                int column =
                        point.x() / tileSize;

                int row =
                        point.y() / tileSize;

                capacities[column][row]++;
            }

            if (heatmap
                    == Heatmap.FAILED_SINK_DENSITY) {

                for (SinkResult sink :
                        snapshot.validation()
                                .sinks()) {

                    if (!sink.connected()
                            && layerVisible(
                                    sink.location()
                                            .layer()
                            )) {

                        values[
                                sink.location().x()
                                        / tileSize
                        ][
                                sink.location().y()
                                        / tileSize
                        ]++;
                    }
                }

            } else {

                for (GridPoint point :
                        snapshot.validation()
                                .owners()
                                .keySet()) {

                    if (!layerVisible(
                            point.layer()
                    )) {

                        continue;
                    }

                    if (heatmap
                            == Heatmap.OVER_CELL_USAGE
                            && !data.access()
                                    .getRelaxedNodes()
                                    .contains(point)) {

                        continue;
                    }

                    values[
                            point.x() / tileSize
                    ][
                            point.y() / tileSize
                    ]++;
                }
            }

            double maximum = 1.0;

            if (heatmap
                    == Heatmap.FAILED_SINK_DENSITY) {

                for (int column = 0;
                        column < columns;
                        column++) {

                    for (int row = 0;
                            row < rows;
                            row++) {

                        maximum = Math.max(
                                maximum,
                                values[column][row]
                        );
                    }
                }
            }

            for (int column = 0;
                    column < columns;
                    column++) {

                for (int row = 0;
                        row < rows;
                        row++) {

                    double intensity;

                    if (heatmap
                            == Heatmap.FAILED_SINK_DENSITY) {

                        intensity =
                                values[column][row]
                                        / maximum;

                    } else {

                        intensity =
                                capacities[column][row] == 0
                                        ? 0
                                        : values[column][row]
                                                / capacities[column][row];
                    }

                    if (intensity <= 0) {

                        continue;
                    }

                    intensity = Math.min(
                            1.0,
                            intensity
                    );

                    Color color =
                            new Color(
                                    255,
                                    (int) (
                                            205
                                            - 170 * intensity
                                    ),
                                    45,
                                    (int) (
                                            25
                                            + 135 * intensity
                                    )
                            );

                    int tileWidth =
                            Math.min(
                                    tileSize,
                                    view.gridWidth()
                                            - column * tileSize
                            );

                    int tileHeight =
                            Math.min(
                                    tileSize,
                                    view.gridHeight()
                                            - row * tileSize
                            );

                    graphics.setColor(color);

                    graphics.fill(
                            new Rectangle2D.Double(
                                    view.x()
                                            + column
                                            * tileSize
                                            * view.scale(),
                                    view.y()
                                            + row
                                            * tileSize
                                            * view.scale(),
                                    tileWidth
                                            * view.scale(),
                                    tileHeight
                                            * view.scale()
                            )
                    );
                }
            }
        }

        // ======================================
        // DRAW MULTILAYER ROUTING
        // ======================================

        private void drawRoutes(
                Graphics2D graphics,
                Viewport view,
                Snapshot snapshot
        ) {

            /*
             * Draw unselected nets first.
             * Highlighted nets are rendered above them.
             */

            for (int pass = 0;
                    pass < 2;
                    pass++) {

                for (var entry :
                        snapshot.paths().entrySet()) {

                    boolean selected =
                            selectedNet != null
                                    && selectedNet.equals(
                                            entry.getKey()
                                    );

                    if (pass == 0 && selected) {

                        continue;
                    }

                    if (pass == 1 && !selected) {

                        continue;
                    }

                    Set<Edge> edges =
                            new LinkedHashSet<>();

                    for (List<GridPoint> path :
                            entry.getValue()) {

                        for (int index = 1;
                                index < path.size();
                                index++) {

                            edges.add(
                                    new Edge(
                                            path.get(index - 1),
                                            path.get(index)
                                    )
                            );
                        }
                    }

                    for (Edge edge : edges) {

                        GridPoint first =
                                edge.first();

                        GridPoint second =
                                edge.second();

                        if (edge.isVia()) {

                            if (!showVias
                                    || !layerVisible(
                                            first.layer()
                                    )
                                    || !layerVisible(
                                            second.layer()
                                    )) {

                                continue;
                            }

                            Color viaColor =
                                    selected
                                            ? Color.WHITE
                                            : alpha(
                                                    TEXT,
                                                    selectedNet == null
                                                            ? 175
                                                            : 35
                                            );

                            double radius =
                                    selected
                                            ? 2.8
                                            : 1.7;

                            graphics.setColor(
                                    viaColor
                            );

                            graphics.fill(
                                    new Ellipse2D.Double(
                                            view.px(first.x())
                                                    - radius,
                                            view.py(first.y())
                                                    - radius,
                                            radius * 2,
                                            radius * 2
                                    )
                            );

                        } else {

                            if (!layerVisible(
                                    first.layer()
                            )) {

                                continue;
                            }

                            Color color =
                                    METAL_COLORS[
                                            first.layer()
                                    ];

                            int opacity =
                                    selected
                                            ? 255
                                            : selectedNet == null
                                                    ? 190
                                                    : 32;

                            graphics.setColor(
                                    alpha(
                                            color,
                                            opacity
                                    )
                            );

                            graphics.setStroke(
                                    new BasicStroke(
                                            selected ? 3.2f : 1.2f,
                                            BasicStroke.CAP_ROUND,
                                            BasicStroke.JOIN_ROUND
                                    )
                            );

                            graphics.draw(
                                    new Line2D.Double(
                                            view.px(first.x()),
                                            view.py(first.y()),
                                            view.px(second.x()),
                                            view.py(second.y())
                                    )
                            );
                        }
                    }
                }
            }
        }

        // ======================================
        // DRAW PHYSICAL PINS
        // ======================================

        private void drawPins(
                Graphics2D graphics,
                Viewport view
        ) {

            for (RoutingPin pin :
                    data.access()
                            .getNetlist()
                            .getPins()) {

                GridPoint point =
                        pin.getLocation();

                if (!layerVisible(
                        point.layer()
                )) {

                    continue;
                }

                boolean selected =
                        selectedNet != null
                                && selectedNet.equals(
                                        pin.getBit()
                                );

                graphics.setColor(
                        selected
                                ? Color.WHITE
                                : pin.isExternal()
                                        ? GREEN
                                        : alpha(TEXT, 155)
                );

                double radius =
                        selected ? 3.5 : 2.2;

                graphics.fill(
                        new Ellipse2D.Double(
                                view.px(point.x())
                                        - radius,
                                view.py(point.y())
                                        - radius,
                                radius * 2,
                                radius * 2
                        )
                );
            }
        }

        // ======================================
        // DRAW ACTUAL FAILED SINK MARKERS
        // ======================================

        private void drawFailedSinks(
                Graphics2D graphics,
                Viewport view,
                Snapshot snapshot
        ) {

            for (SinkResult sink :
                    snapshot.validation()
                            .sinks()) {

                if (sink.connected()
                        || !layerVisible(
                                sink.location()
                                        .layer()
                        )) {

                    continue;
                }

                if (selectedNet != null
                        && !selectedNet.equals(
                                sink.bit()
                        )) {

                    continue;
                }

                double x =
                        view.px(
                                sink.location().x()
                        );

                double y =
                        view.py(
                                sink.location().y()
                        );

                graphics.setColor(
                        alpha(RED, 210)
                );

                graphics.setStroke(
                        new BasicStroke(1.8f)
                );

                graphics.draw(
                        new Ellipse2D.Double(
                                x - 4,
                                y - 4,
                                8,
                                8
                        )
                );

                graphics.draw(
                        new Line2D.Double(
                                x - 2.5,
                                y - 2.5,
                                x + 2.5,
                                y + 2.5
                        )
                );

                graphics.draw(
                        new Line2D.Double(
                                x - 2.5,
                                y + 2.5,
                                x + 2.5,
                                y - 2.5
                        )
                );
            }
        }

        // ======================================
        // CONGESTION CONVERGENCE CHART
        // ======================================

        private void drawConvergence(
                Graphics2D graphics,
                double x,
                double y,
                double width,
                double height
        ) {

            card(
                    graphics,
                    x,
                    y,
                    width,
                    height
            );

            text(
                    graphics,
                    "Negotiated resource convergence",
                    x + 16,
                    y + 30,
                    19,
                    TEXT,
                    true
            );

            List<ConvergencePoint> points =
                    data.convergence();

            long maximum =
                    points.stream()
                            .mapToLong(
                                    ConvergencePoint::excessDemand
                            )
                            .max()
                            .orElse(1);

            maximum = Math.max(
                    maximum,
                    1
            );

            double left = x + 54;

            double top = y + 58;

            double plotWidth =
                    width - 80;

            double plotHeight =
                    height - 116;

            for (int tick = 0;
                    tick <= 4;
                    tick++) {

                double py =
                        top
                                + plotHeight
                                - plotHeight
                                        * tick / 4.0;

                graphics.setColor(BORDER);

                graphics.setStroke(
                        new BasicStroke(1)
                );

                graphics.draw(
                        new Line2D.Double(
                                left,
                                py,
                                left + plotWidth,
                                py
                        )
                );

                text(
                        graphics,
                        String.valueOf(
                                maximum * tick / 4
                        ),
                        left - 43,
                        py + 4,
                        12,
                        MUTED,
                        false
                );
            }

            for (int series = 0;
                    series < 2;
                    series++) {

                graphics.setColor(
                        series == 0
                                ? AMBER
                                : METAL_COLORS[0]
                );

                graphics.setStroke(
                        new BasicStroke(2.5f)
                );

                double previousX = 0;

                double previousY = 0;

                for (int index = 0;
                        index < points.size();
                        index++) {

                    ConvergencePoint point =
                            points.get(index);

                    double px =
                            left
                                    + plotWidth
                                            * index
                                            / Math.max(
                                                    1,
                                                    points.size() - 1
                                            );

                    double value =
                            series == 0
                                    ? point.excessDemand()
                                    : point.overusedNodes();

                    double py =
                            top + plotHeight
                                    - plotHeight
                                            * value
                                            / maximum;

                    if (index > 0) {

                        graphics.draw(
                                new Line2D.Double(
                                        previousX,
                                        previousY,
                                        px,
                                        py
                                )
                        );
                    }

                    graphics.fill(
                            new Ellipse2D.Double(
                                    px - 3,
                                    py - 3,
                                    6,
                                    6
                            )
                    );

                    previousX = px;

                    previousY = py;
                }
            }

            text(
                    graphics,
                    "Seed",
                    left - 10,
                    top + plotHeight + 18,
                    12,
                    MUTED,
                    false
            );

            text(
                    graphics,
                    "Round "
                            + points.get(
                                    points.size() - 1
                            ).round(),
                    left + plotWidth - 64,
                    top + plotHeight + 18,
                    12,
                    MUTED,
                    false
            );

            text(
                    graphics,
                    "Excess demand",
                    x + 24,
                    y + height - 15,
                    15,
                    AMBER,
                    true
            );

            text(
                    graphics,
                    "Overused nodes",
                    x + 250,
                    y + height - 15,
                    15,
                    METAL_COLORS[0],
                    true
            );
        }

        // ======================================
        // DEVELOPMENT HISTORY CHART
        // ======================================

        private void drawHistory(
                Graphics2D graphics,
                double x,
                double y,
                double width,
                double height
        ) {

            card(
                    graphics,
                    x,
                    y,
                    width,
                    height
            );

            text(
                    graphics,
                    "Legal connectivity progression",
                    x + 16,
                    y + 30,
                    19,
                    TEXT,
                    true
            );

            String[] names = {
                    "V16",
                    "Negotiated",
                    "Multi-net",
                    "Final"
            };

            double bottom =
                    y + height - 45;

            double chartHeight =
                    height - 100;

            double slot =
                    (width - 40)
                            / data.snapshots().size();

            for (int index = 0;
                    index < data.snapshots().size();
                    index++) {

                Result result =
                        data.snapshots()
                                .get(index)
                                .validation();

                double value =
                        result.connectivity();

                double barHeight =
                        chartHeight
                                * value / 100.0;

                double bx =
                        x + 20 + index * slot + 19;

                double barWidth =
                        slot - 38;

                graphics.setColor(
                        index == 3
                                ? GREEN
                                : METAL_COLORS[
                                        index
                                ]
                );

                graphics.fill(
                        new RoundRectangle2D.Double(
                                bx,
                                bottom - barHeight,
                                barWidth,
                                barHeight,
                                8,
                                8
                        )
                );

                text(
                        graphics,
                        String.format(
                                Locale.US,
                                "%.2f%%",
                                value
                        ),
                        bx + 3,
                        bottom - barHeight - 9,
                        15,
                        TEXT,
                        true
                );

                text(
                        graphics,
                        names[index],
                        x + 22 + index * slot,
                        bottom + 23,
                        14,
                        MUTED,
                        true
                );
            }
        }

        // ======================================
        // FAILURE AND LAYER DIAGNOSTICS
        // ======================================

        private void drawDiagnostics(
                Graphics2D graphics,
                double x,
                double y,
                double width,
                double height
        ) {

            card(
                    graphics,
                    x,
                    y,
                    width,
                    height
            );

            Result result =
                    data.finalResult();

            text(
                    graphics,
                    "Remaining failures",
                    x + 16,
                    y + 28,
                    19,
                    TEXT,
                    true
            );

            FailureType[] types = {

                    FailureType.SINK_ISOLATED,

                    FailureType.SOURCE_TREE_ISOLATED,

                    FailureType.BOTH_ENDPOINTS_ISOLATED,

                    FailureType.GLOBAL_OCCUPANCY_CONFLICT
            };

            String[] labels = {

                    "Sink isolated",

                    "Source tree isolated",

                    "Both endpoints isolated",

                    "Global occupancy"
            };

            double rowY = y + 55;

            for (int index = 0;
                    index < types.length;
                    index++) {

                long count =
                        result.count(
                                types[index]
                        );

                text(
                        graphics,
                        labels[index],
                        x + 16,
                        rowY,
                        14,
                        MUTED,
                        false
                );

                text(
                        graphics,
                        String.valueOf(count),
                        x + 216,
                        rowY,
                        15,
                        RED,
                        true
                );

                rowY += 23;
            }

            text(
                    graphics,
                    "Layer utilization",
                    x + 16,
                    y + 160,
                    18,
                    TEXT,
                    true
            );

            double layerY =
                    y + 183;

            for (var layer :
                    result.layers()) {

                text(
                        graphics,
                        "M"
                                + (layer.layer() + 1),
                        x + 16,
                        layerY,
                        14,
                        TEXT,
                        true
                );

                graphics.setColor(BACKGROUND);

                graphics.fill(
                        new RoundRectangle2D.Double(
                                x + 52,
                                layerY - 11,
                                320,
                                12,
                                6,
                                6
                        )
                );

                graphics.setColor(
                        METAL_COLORS[layer.layer()]
                );

                graphics.fill(
                        new RoundRectangle2D.Double(
                                x + 52,
                                layerY - 11,
                                320
                                        * layer.utilization()
                                        / 100.0,
                                12,
                                6,
                                6
                        )
                );

                text(
                        graphics,
                        String.format(
                                Locale.US,
                                "%.2f%%",
                                layer.utilization()
                        ),
                        x + 386,
                        layerY,
                        14,
                        MUTED,
                        true
                );

                layerY += 24;
            }
        }

        // ======================================
        // INTERACTIVE TOOLTIP
        // ======================================

        @Override
        public String getToolTipText(
                MouseEvent event
        ) {

            double scale = Math.min(
                    getWidth()
                            / (double) LOGICAL_WIDTH,
                    getHeight()
                            / (double) LOGICAL_HEIGHT
            );

            if (scale <= 0) {

                return null;
            }

            double offsetX =
                    (getWidth()
                            - LOGICAL_WIDTH * scale)
                            / 2.0;

            double offsetY =
                    (getHeight()
                            - LOGICAL_HEIGHT * scale)
                            / 2.0;

            double x =
                    (event.getX() - offsetX)
                            / scale;

            double y =
                    (event.getY() - offsetY)
                            / scale;

            Viewport left =
                    viewport(
                            30,
                            200,
                            760,
                            640
                    );

            Viewport right =
                    viewport(
                            810,
                            200,
                            760,
                            640
                    );

            Viewport view;

            Snapshot snapshot;

            if (left.contains(x, y)) {

                view = left;

                snapshot =
                        data.snapshots()
                                .get(comparisonIndex);

            } else if (
                    right.contains(x, y)
            ) {

                view = right;

                snapshot =
                        data.finalSnapshot();

            } else {

                return null;
            }

            int gridX =
                    (int) (
                            (x - view.x())
                                    / view.scale()
                    );

            int gridY =
                    (int) (
                            (y - view.y())
                                    / view.scale()
                    );

            StringBuilder description =
                    new StringBuilder(
                            "Grid "
                                    + gridX
                                    + ","
                                    + gridY
                    );

            for (int layer = 0;
                    layer < visibleLayers.length;
                    layer++) {

                if (!layerVisible(layer)) {

                    continue;
                }

                GridPoint point =
                        new GridPoint(
                                gridX,
                                gridY,
                                layer
                        );

                Set<BitRef> owners =
                        snapshot.validation()
                                .owners()
                                .get(point);

                if (owners == null) {

                    continue;
                }

                for (BitRef bit : owners) {

                    RoutingNet net =
                            data.access()
                                    .getNetlist()
                                    .getNetIndex()
                                    .get(bit);

                    description.append(
                            " | M"
                                    + (layer + 1)
                                    + ": "
                    );

                    description.append(
                            net == null
                                    ? bit
                                    : net.getName()
                    );
                }
            }

            return description.toString();
        }

        // ======================================
        // EXACT RESOLUTION PNG EXPORT
        // ======================================

        public Path exportPng(
                Path destination
        ) throws IOException {

            if (destination.getParent() != null) {

                Files.createDirectories(
                        destination.getParent()
                );
            }

            BufferedImage image =
                    new BufferedImage(
                            PNG_WIDTH,
                            PNG_HEIGHT,
                            BufferedImage.TYPE_INT_RGB
                    );

            Graphics2D graphics =
                    image.createGraphics();

            render(
                    graphics,
                    PNG_WIDTH,
                    PNG_HEIGHT
            );

            graphics.dispose();

            if (!ImageIO.write(
                    image,
                    "png",
                    destination.toFile()
            )) {

                throw new IOException(
                        "PNG encoder unavailable"
                );
            }

            return destination;
        }
    }

    // ==========================================
    // DEFAULT DASHBOARD EXPORT
    // ==========================================

    public static Path exportDefault(
            Data data
    ) throws IOException {

        DashboardCanvas canvas =
                new DashboardCanvas(data);

        return canvas.exportPng(
                EXPORT_DIRECTORY.resolve(
                        "alu_routing_closure_dashboard.png"
                )
        );
    }

    // ==========================================
    // SWING CONTROL PANEL
    // ==========================================

    private static JCheckBox checkbox(
            String label,
            boolean selected
    ) {

        JCheckBox box =
                new JCheckBox(
                        label,
                        selected
                );

        box.setForeground(TEXT);

        box.setOpaque(false);

        return box;
    }

    private static JLabel label(
            String text
    ) {

        JLabel label =
                new JLabel(text);

        label.setForeground(MUTED);

        return label;
    }

    private static void launch(
            Data data
    ) {

        JFrame frame =
                new JFrame(
                        "SiliconRoute V17 - Routing Closure Dashboard"
                );

        frame.setDefaultCloseOperation(
                JFrame.DISPOSE_ON_CLOSE
        );

        DashboardCanvas canvas =
                new DashboardCanvas(data);

        JPanel main =
                new JPanel(
                        new BorderLayout()
                );

        main.setBackground(BACKGROUND);

        JPanel controls =
                new JPanel(
                        new FlowLayout(
                                FlowLayout.LEFT,
                                9,
                                8
                        )
                );

        controls.setBackground(PANEL);

        JComboBox<String> comparison =
                new JComboBox<>();

        for (Snapshot snapshot :
                data.snapshots()) {

            comparison.addItem(
                    snapshot.name()
            );
        }

        comparison.addActionListener(
                event ->
                        canvas.setComparisonIndex(
                                comparison.getSelectedIndex()
                        )
        );

        controls.add(
                label("Compare:")
        );

        controls.add(comparison);

        JComboBox<NetChoice> netSelector =
                new JComboBox<>();

        netSelector.addItem(
                new NetChoice(
                        "All electrical nets",
                        null
                )
        );

        List<RoutingNet> nets =
                new ArrayList<>(
                        data.access()
                                .getNetlist()
                                .getRoutableNets()
                );

        nets.sort(
                Comparator.comparing(
                        RoutingNet::getName
                )
        );

        for (RoutingNet net : nets) {

            netSelector.addItem(
                    new NetChoice(
                            net.getName()
                                    + " | "
                                    + net.getBit(),
                            net.getBit()
                    )
            );
        }

        netSelector.setPrototypeDisplayValue(
                new NetChoice(
                        "Select electrical signal net",
                        null
                )
        );

        netSelector.addActionListener(
                event -> {

                    NetChoice choice =
                            (NetChoice) netSelector
                                    .getSelectedItem();

                    canvas.setSelectedNet(
                            choice == null
                                    ? null
                                    : choice.bit()
                    );
                }
        );

        controls.add(
                label("Net:")
        );

        controls.add(netSelector);

        for (int layer = 0;
                layer < 4;
                layer++) {

            final int index =
                    layer;

            JCheckBox layerBox =
                    checkbox(
                            "M" + (layer + 1),
                            true
                    );

            layerBox.setForeground(
                    METAL_COLORS[layer]
            );

            layerBox.addActionListener(
                    event ->
                            canvas.setLayerVisible(
                                    index,
                                    layerBox.isSelected()
                            )
            );

            controls.add(layerBox);
        }

        JCheckBox gates =
                checkbox("Gates", true);

        JCheckBox routes =
                checkbox("Routes", true);

        JCheckBox pins =
                checkbox("Pins", false);

        JCheckBox vias =
                checkbox("Vias", true);

        JCheckBox failures =
                checkbox("Failed sinks", true);

        gates.addActionListener(
                event ->
                        canvas.setShowGates(
                                gates.isSelected()
                        )
        );

        routes.addActionListener(
                event ->
                        canvas.setShowRoutes(
                                routes.isSelected()
                        )
        );

        pins.addActionListener(
                event ->
                        canvas.setShowPins(
                                pins.isSelected()
                        )
        );

        vias.addActionListener(
                event ->
                        canvas.setShowVias(
                                vias.isSelected()
                        )
        );

        failures.addActionListener(
                event ->
                        canvas.setShowFailures(
                                failures.isSelected()
                        )
        );

        controls.add(gates);

        controls.add(routes);

        controls.add(pins);

        controls.add(vias);

        controls.add(failures);

        JComboBox<Heatmap> heatmap =
                new JComboBox<>(
                        Heatmap.values()
                );

        heatmap.setSelectedItem(
                Heatmap.OCCUPANCY_DENSITY
        );

        heatmap.addActionListener(
                event ->
                        canvas.setHeatmap(
                                (Heatmap) heatmap
                                        .getSelectedItem()
                        )
        );

        controls.add(
                label("Heatmap:")
        );

        controls.add(heatmap);

        JButton export =
                new JButton(
                        "Export PNG"
                );

        export.addActionListener(
                event -> {

                    try {

                        Path file =
                                canvas.exportPng(
                                        EXPORT_DIRECTORY.resolve(
                                                "alu_routing_closure_current_view.png"
                                        )
                                );

                        JOptionPane.showMessageDialog(
                                frame,
                                "PNG exported:\n"
                                        + file
                                        + "\n2400 x 1800 pixels"
                        );

                        System.out.println(
                                "PNG EXPORTED: "
                                        + file
                        );

                    } catch (IOException exception) {

                        JOptionPane.showMessageDialog(
                                frame,
                                exception.getMessage(),
                                "PNG export failed",
                                JOptionPane.ERROR_MESSAGE
                        );
                    }
                }
        );

        controls.add(export);
        controls.setPreferredSize(new Dimension(1000, 95));

        JButton reset =
                new JButton("Reset view");

        reset.addActionListener(
                event -> {

                    comparison.setSelectedIndex(0);

                    netSelector.setSelectedIndex(0);

                    heatmap.setSelectedItem(
                            Heatmap.OCCUPANCY_DENSITY
                    );

                    gates.setSelected(true);

                    routes.setSelected(true);

                    pins.setSelected(false);

                    vias.setSelected(true);

                    failures.setSelected(true);

                    canvas.setShowGates(true);

                    canvas.setShowRoutes(true);

                    canvas.setShowPins(false);

                    canvas.setShowVias(true);

                    canvas.setShowFailures(true);

                    for (int layer = 0;
                            layer < 4;
                            layer++) {

                        canvas.setLayerVisible(
                                layer,
                                true
                        );
                    }

                    for (var component :
                            controls.getComponents()) {

                        if (component instanceof JCheckBox box
                                && box.getText()
                                        .matches("M[1-4]")) {

                            box.setSelected(true);
                        }
                    }
                }
        );

        controls.add(reset);

        JTabbedPane tabs =
                new JTabbedPane();

        JPanel dashboard =
                new JPanel(
                        new BorderLayout()
                );

        dashboard.add(
                controls,
                BorderLayout.NORTH
        );

        dashboard.add(
                canvas,
                BorderLayout.CENTER
        );

        tabs.addTab(
                "Routing dashboard",
                dashboard
        );

        tabs.addTab(
                "Failed sink inspector",
                createInspector(
                        data,
                        netSelector,
                        tabs
                )
        );

        main.add(
                tabs,
                BorderLayout.CENTER
        );

        frame.setContentPane(main);

        Dimension screen =
                Toolkit.getDefaultToolkit()
                        .getScreenSize();

        frame.setSize(
                Math.min(
                        1550,
                        screen.width - 60
                ),
                Math.min(
                        1100,
                        screen.height - 100
                )
        );

        frame.setLocationRelativeTo(null);

        frame.setVisible(true);

        System.out.println(
                "V17 ROUTING DASHBOARD LAUNCHED"
        );
    }

    // ==========================================
    // FAILED SINK INSPECTOR
    // ==========================================

    private static JPanel createInspector(
            Data data,
            JComboBox<NetChoice> netSelector,
            JTabbedPane tabs
    ) {

        JPanel panel =
                new JPanel(
                        new BorderLayout(
                                12,
                                12
                        )
                );

        panel.setBackground(PANEL);

        panel.setBorder(
                BorderFactory.createEmptyBorder(
                        18,
                        18,
                        18,
                        18
                )
        );

        List<SinkResult> failed =
                new ArrayList<>(
                        data.finalResult()
                                .sinks()
                                .stream()
                                .filter(
                                        sink ->
                                                !sink.connected()
                                )
                                .toList()
                );

        failed.sort(
                Comparator
                        .comparing(SinkResult::netName)
                        .thenComparing(
                                SinkResult::pinName
                        )
        );

        String[] columns = {

                "Electrical net",

                "Physical sink",

                "X",

                "Y",

                "Layer",

                "Failure classification"
        };

        DefaultTableModel tableModel =
                new DefaultTableModel(
                        columns,
                        0
                ) {

                    private static final long serialVersionUID =
                            1L;

                    @Override
                    public boolean isCellEditable(
                            int row,
                            int column
                    ) {

                        return false;
                    }
                };

        for (SinkResult sink : failed) {

            tableModel.addRow(
                    new Object[] {

                            sink.netName(),

                            sink.pinName(),

                            sink.location().x(),

                            sink.location().y(),

                            sink.location().layer() + 1,

                            sink.failure().name()
                    }
            );
        }

        JTable table =
                new JTable(tableModel);

        table.setRowHeight(26);

        table.setFont(
                new Font(
                        Font.MONOSPACED,
                        Font.PLAIN,
                        12
                )
        );

        table.getColumnModel()
                .getColumn(0)
                .setPreferredWidth(220);

        table.getColumnModel()
                .getColumn(1)
                .setPreferredWidth(300);

        table.getColumnModel()
                .getColumn(5)
                .setPreferredWidth(260);

        TableRowSorter<DefaultTableModel> sorter =
                new TableRowSorter<>(
                        tableModel
                );

        table.setRowSorter(sorter);

        JPanel searchPanel =
                new JPanel(
                        new FlowLayout(
                                FlowLayout.LEFT
                        )
                );

        searchPanel.setOpaque(false);

        JTextField search =
                new JTextField(28);

        Runnable updateFilter =
                () -> {

                    String query =
                            search.getText().trim();

                    sorter.setRowFilter(
                            query.isEmpty()
                                    ? null
                                    : RowFilter.regexFilter(
                                            "(?i)"
                                                    + Pattern.quote(query)
                                    )
                    );
                };

        search.getDocument()
                .addDocumentListener(
                        new DocumentListener() {

                            @Override
                            public void insertUpdate(
                                    DocumentEvent event
                            ) {

                                updateFilter.run();
                            }

                            @Override
                            public void removeUpdate(
                                    DocumentEvent event
                            ) {

                                updateFilter.run();
                            }

                            @Override
                            public void changedUpdate(
                                    DocumentEvent event
                            ) {

                                updateFilter.run();
                            }
                        }
                );

        JButton highlight =
                new JButton(
                        "Highlight selected net"
                );

        highlight.addActionListener(
                event -> {

                    int row =
                            table.getSelectedRow();

                    if (row < 0) {

                        return;
                    }

                    int modelRow =
                            table.convertRowIndexToModel(
                                    row
                            );

                    BitRef bit =
                            failed.get(modelRow)
                                    .bit();

                    for (int index = 0;
                            index < netSelector
                                    .getItemCount();
                            index++) {

                        NetChoice choice =
                                netSelector.getItemAt(
                                        index
                                );

                        if (bit.equals(
                                choice.bit()
                        )) {

                            netSelector.setSelectedIndex(
                                    index
                            );

                            break;
                        }
                    }

                    tabs.setSelectedIndex(0);
                }
        );

        searchPanel.add(
                label(
                        "Failed sinks: "
                                + failed.size()
                )
        );

        searchPanel.add(
                label("Search:")
        );

        searchPanel.add(search);

        searchPanel.add(highlight);

        panel.add(
                searchPanel,
                BorderLayout.NORTH
        );

        panel.add(
                new JScrollPane(table),
                BorderLayout.CENTER
        );

        return panel;
    }

    // ==========================================
    // VERIFICATION TEST FRAMEWORK
    // ==========================================

    private static void test(
            String name,
            boolean condition
    ) {

        if (!condition) {

            throw new AssertionError(
                    "FAILED: " + name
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
    // MAIN METHOD
    // ==========================================

    public static void main(
            String[] args
    ) throws Exception {

        Locale.setDefault(Locale.US);

        passedTests = 0;

        System.out.println(
                "=========================================="
        );

        System.out.println(
                "SILICONROUTE V17 - ROUTING CLOSURE VISUALIZER"
        );

        System.out.println(
                "DAY 18 - STEP 7"
        );

        System.out.println(
                "=========================================="
        );

        Data data =
                loadData();

        Result result =
                data.finalResult();

        test(
                "Four historical route snapshots loaded",
                data.snapshots().size() == 4
        );

        test(
                "Actual V16 182 connected sinks",
                data.snapshots()
                        .get(0)
                        .validation()
                        .connectedSinks() == 182
        );

        test(
                "Actual V17 negotiated 185 connected sinks",
                data.snapshots()
                        .get(1)
                        .validation()
                        .connectedSinks() == 185
        );

        test(
                "Actual multi-net 195 connected sinks",
                data.snapshots()
                        .get(2)
                        .validation()
                        .connectedSinks() == 195
        );

        test(
                "Final routing integrity verified",
                result.integrityPassed()
        );

        test(
                "Actual final connectivity verified",
                result.connectedSinks() == 195
                        && result.totalSinks() == 245
        );

        test(
                "Actual final net accounting",
                result.completeNets() == 96
                        && result.openNets() == 34
        );

        test(
                "Final wire and via statistics",
                result.wireLength() == 5017
                        && result.vias() == 686
        );

        test(
                "Four metal layers available",
                result.layers().size() == 4
        );

        test(
                "Actual 50 failed sink positions",
                result.disconnectedSinks() == 50
        );

        test(
                "Actual failure classification reproduced",
                result.count(
                        FailureType.SINK_ISOLATED
                ) == 33
                        && result.count(
                                FailureType.SOURCE_TREE_ISOLATED
                        ) == 10
                        && result.count(
                                FailureType.BOTH_ENDPOINTS_ISOLATED
                        ) == 6
                        && result.count(
                                FailureType.GLOBAL_OCCUPANCY_CONFLICT
                        ) == 1
        );

        boolean replayValid = true;

        for (Snapshot snapshot :
                data.snapshots()) {

            var audit =
                    AccessAwareNetlistBuilder.audit(
                            data.access(),
                            snapshot.paths()
                    );

            if (!audit.isValid()
                    || !audit.connectedPins()
                            .equals(
                                    snapshot.validation()
                                            .connectedPins()
                            )) {

                replayValid = false;
                break;
            }
        }

        test(
                "Every visualized route snapshot independently valid",
                replayValid
        );

        test(
                "Ten negotiation rounds plus initial seed loaded",
                data.convergence().size() == 11
        );

        test(
                "Actual initial resource demand reproduced",
                data.convergence()
                        .get(0)
                        .overusedNodes() == 692
                        && data.convergence()
                                .get(0)
                                .excessDemand() == 1310
        );

        ConvergencePoint last =
                data.convergence().get(
                        data.convergence().size() - 1
                );

        test(
                "Actual final provisional congestion reproduced",
                last.overusedNodes() == 107
                        && last.excessDemand() == 108
        );

        Path exported =
                exportDefault(data);

        BufferedImage image =
                ImageIO.read(
                        exported.toFile()
                );

        test(
                "PNG export exists",
                Files.isRegularFile(exported)
                        && Files.size(exported) > 0
        );

        test(
                "Exact 2400 x 1800 PNG resolution",
                image != null
                        && image.getWidth() == PNG_WIDTH
                        && image.getHeight() == PNG_HEIGHT
        );

        System.out.println();
        System.out.println(
                "=========================================="
        );

        System.out.println(
                "ALL " + passedTests
                        + " CLOSURE VISUALIZER TESTS PASSED!"
        );

        System.out.println(
                "=========================================="
        );

        System.out.println(
                "MODULE: alu_4bit"
        );

        System.out.printf(
                Locale.US,
                "FINAL LEGAL CONNECTIVITY: %.4f%%%n",
                result.connectivity()
        );

        System.out.println(
                "CONNECTED SINKS: 195 / 245"
        );

        System.out.println(
                "FULLY ROUTED NETS: 96 / 130"
        );

        System.out.println(
                "REMAINING FAILED SINKS: 50"
        );

        System.out.println(
                "SHORT CIRCUITS: 0"
        );

        System.out.println(
                "INTEGRITY ERRORS: 0"
        );

        System.out.println(
                "PNG EXPORT VERIFIED: 2400 x 1800"
        );

        System.out.println(
                "EXPORTED: " + exported
        );

        if (!GraphicsEnvironment.isHeadless()) {

            SwingUtilities.invokeLater(
                    () -> launch(data)
            );

            System.out.println(
                    "INTERACTIVE DASHBOARD READY TO LAUNCH"
            );

        } else {

            System.out.println(
                    "Headless environment: GUI not launched"
            );
        }

        System.out.println(
                "DAY 18 STEP 7 READY FOR GUI VERIFICATION!"
        );

        System.out.println(
                "NEXT: RoutingClosureTest.java"
        );

        System.out.println(
                "=========================================="
        );
    }
}