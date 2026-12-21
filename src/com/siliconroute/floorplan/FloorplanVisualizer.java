package com.siliconroute.floorplan;

import java.awt.*;
import java.awt.event.*;
import java.awt.geom.*;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.LinkedHashMap;
import java.util.Locale;

import javax.swing.*;
import javax.swing.border.EmptyBorder;

import com.siliconroute.eda.YosysDesign;
import com.siliconroute.eda.YosysNetlistImporter;

import com.siliconroute.floorplan.RealGatePlacer.PlacedGate;
import com.siliconroute.floorplan.RealGatePlacer.GatePlacementResult;
import com.siliconroute.floorplan.RealGatePlacer.PlacementStrategy;

import com.siliconroute.floorplan.ExternalPortPlacer.Terminal;
import com.siliconroute.floorplan.ExternalPortPlacer.TerminalPlacementResult;

import com.siliconroute.floorplan.FloorplanValidator.ValidationReport;

public final class FloorplanVisualizer extends JFrame {

    private static final long serialVersionUID = 1L;

    // =========================================
    // APPLICATION CONFIGURATION
    // =========================================

    private static final Path NETLIST_DIRECTORY =
            Path.of(
                    System.getProperty("user.home"),
                    "Documents",
                    "SiliconRoute_EDA"
            );

    private static final String[] MODULES = {

            "simple_and",
            "half_adder",
            "full_adder",
            "ripple_carry_adder",
            "alu_4bit"
    };

    // =========================================
    // COLOR PALETTE
    // =========================================

    private static final Color BACKGROUND =
            new Color(12, 18, 30);

    private static final Color PANEL =
            new Color(22, 31, 48);

    private static final Color TEXT =
            new Color(226, 232, 240);

    private static final Color MUTED =
            new Color(148, 163, 184);

    private static final Color ACCENT =
            new Color(56, 189, 248);

    private static final Color SUCCESS =
            new Color(74, 222, 128);

    private static final Color WARNING =
            new Color(250, 204, 21);

    private static final Color ERROR =
            new Color(248, 113, 113);

    private static final Color INPUT_COLOR =
            new Color(34, 197, 94);

    private static final Color OUTPUT_COLOR =
            new Color(249, 115, 22);

    private static final Color INOUT_COLOR =
            new Color(236, 72, 153);

    private static final Map<String, Color> GATE_COLORS =
            createGateColors();

    private static Map<String, Color> createGateColors() {

        Map<String, Color> colors = new LinkedHashMap<>();

        colors.put("$_AND_", new Color(59, 130, 246));
        colors.put("$_ANDNOT_", new Color(6, 182, 212));
        colors.put("$_NAND_", new Color(139, 92, 246));
        colors.put("$_NOR_", new Color(244, 63, 94));
        colors.put("$_OR_", new Color(234, 179, 8));
        colors.put("$_ORNOT_", new Color(249, 115, 22));
        colors.put("$_XOR_", new Color(20, 184, 166));
        colors.put("$_XNOR_", new Color(217, 70, 239));
        colors.put("$_NOT_", new Color(132, 204, 22));
        colors.put("$_BUF_", new Color(148, 163, 184));
        colors.put("$_MUX_", new Color(99, 102, 241));

        return colors;
    }

    // =========================================
    // IMMUTABLE FLOORPLAN SNAPSHOT
    // =========================================

    public record FloorplanSnapshot(

            String moduleName,

            FloorplanConfig config,

            GatePlacementResult gateResult,

            TerminalPlacementResult terminalResult,

            ValidationReport validation,

            int signalCount,

            int endpointCount,

            double areaReduction

    ) {
    }

    // =========================================
    // GUI COMPONENTS
    // =========================================

    private final JComboBox<String> moduleSelector =
            new JComboBox<>(MODULES);

    private final JComboBox<String> strategySelector =
            new JComboBox<>(new String[] {

                    "First-Fit Decreasing",

                    "Best-Fit Decreasing"
            });

    private final JButton generateButton =
            new JButton("Generate Floorplan");

    private final JButton fitButton =
            new JButton("Fit View");

    private final JButton zoomInButton =
            new JButton("+");

    private final JButton zoomOutButton =
            new JButton("-");

    private final JCheckBox showRows =
            new JCheckBox("Rows", true);

    private final JCheckBox showLabels =
            new JCheckBox("Gate labels", true);

    private final JCheckBox showTerminals =
            new JCheckBox("Terminals", true);

    private final JCheckBox showGrid =
            new JCheckBox("Grid", false);

    private final JLabel statusLabel =
            new JLabel("Ready");

    private final JLabel zoomLabel =
            new JLabel("100%");

    private final JTextArea statisticsArea =
            new JTextArea();

    private final JTextArea inspectorArea =
            new JTextArea();

    private final JTextArea validationArea =
            new JTextArea();

    private final FloorplanCanvas canvas =
            new FloorplanCanvas();

    private FloorplanSnapshot currentSnapshot;

    // =========================================
    // CONSTRUCTOR
    // =========================================

    public FloorplanVisualizer() {

        super("SiliconRoute V12 - Physical Floorplan Studio");

        setDefaultCloseOperation(JFrame.DISPOSE_ON_CLOSE);

        setMinimumSize(new Dimension(950, 650));

        setSize(1400, 900);

        setLocationRelativeTo(null);

        getContentPane().setBackground(BACKGROUND);

        setLayout(new BorderLayout(8, 8));

        add(createHeader(), BorderLayout.NORTH);

        add(createMainContent(), BorderLayout.CENTER);

        add(createStatusBar(), BorderLayout.SOUTH);

        configureActions();

        moduleSelector.setSelectedItem("alu_4bit");

        generateFloorplan();
    }

    // =========================================
    // HEADER
    // =========================================

    private JPanel createHeader() {

        JPanel header = new JPanel(new BorderLayout(8, 8));

        header.setBackground(PANEL);

        header.setBorder(new EmptyBorder(14, 16, 10, 16));

        JPanel titlePanel = new JPanel();

        titlePanel.setLayout(
                new BoxLayout(titlePanel, BoxLayout.Y_AXIS)
        );

        titlePanel.setOpaque(false);

        JLabel title = new JLabel("SILICONROUTE V12");

        title.setFont(
                new Font("SansSerif", Font.BOLD, 25)
        );

        title.setForeground(ACCENT);

        JLabel subtitle = new JLabel(
                "Physical Floorplanning & Standard-Cell Placement"
        );

        subtitle.setForeground(MUTED);

        subtitle.setFont(
                new Font("SansSerif", Font.PLAIN, 13)
        );

        titlePanel.add(title);

        titlePanel.add(Box.createVerticalStrut(5));

        titlePanel.add(subtitle);

        header.add(titlePanel, BorderLayout.NORTH);

        JPanel controls = new JPanel(
                new FlowLayout(FlowLayout.LEFT, 8, 8)
        );

        controls.setOpaque(false);

        controls.add(createLabel("Hardware:"));

        controls.add(moduleSelector);

        controls.add(createLabel("Algorithm:"));

        controls.add(strategySelector);

        controls.add(generateButton);

        controls.add(fitButton);

        controls.add(zoomOutButton);

        controls.add(zoomLabel);

        controls.add(zoomInButton);

        zoomLabel.setForeground(TEXT);

        header.add(controls, BorderLayout.CENTER);

        JPanel displayControls = new JPanel(
                new FlowLayout(FlowLayout.LEFT, 12, 0)
        );

        displayControls.setOpaque(false);

        for (JCheckBox checkBox : new JCheckBox[] {

                showRows,
                showLabels,
                showTerminals,
                showGrid
        }) {

            checkBox.setOpaque(false);

            checkBox.setForeground(TEXT);

            displayControls.add(checkBox);
        }

        header.add(displayControls, BorderLayout.SOUTH);

        return header;
    }

    private JLabel createLabel(String text) {

        JLabel label = new JLabel(text);

        label.setForeground(TEXT);

        return label;
    }

    // =========================================
    // MAIN CONTENT
    // =========================================

    private JSplitPane createMainContent() {

        JPanel drawingPanel = new JPanel(
                new BorderLayout()
        );

        drawingPanel.setBackground(BACKGROUND);

        drawingPanel.add(canvas, BorderLayout.CENTER);

        drawingPanel.add(
                createLegend(),
                BorderLayout.SOUTH
        );

        JTabbedPane informationTabs = new JTabbedPane();

        configureTextArea(statisticsArea);

        configureTextArea(inspectorArea);

        configureTextArea(validationArea);

        informationTabs.addTab(

                "Statistics",

                new JScrollPane(statisticsArea)
        );

        informationTabs.addTab(

                "Inspector",

                new JScrollPane(inspectorArea)
        );

        informationTabs.addTab(

                "Validation",

                new JScrollPane(validationArea)
        );

        informationTabs.setPreferredSize(
                new Dimension(330, 650)
        );

        JSplitPane splitPane = new JSplitPane(

                JSplitPane.HORIZONTAL_SPLIT,

                drawingPanel,

                informationTabs
        );

        splitPane.setResizeWeight(0.76);

        splitPane.setDividerSize(7);

        splitPane.setContinuousLayout(true);

        return splitPane;
    }

    private void configureTextArea(JTextArea area) {

        area.setEditable(false);

        area.setBackground(PANEL);

        area.setForeground(TEXT);

        area.setCaretColor(TEXT);

        area.setFont(
                new Font("Monospaced", Font.PLAIN, 12)
        );

        area.setBorder(
                new EmptyBorder(12, 12, 12, 12)
        );

        area.setLineWrap(true);

        area.setWrapStyleWord(true);
    }

    // =========================================
    // COLOR LEGEND
    // =========================================

    private JPanel createLegend() {

        JPanel legend = new JPanel(
                new FlowLayout(FlowLayout.LEFT, 12, 8)
        );

        legend.setBackground(PANEL);

        legend.setBorder(
                new EmptyBorder(5, 8, 5, 8)
        );

        for (Map.Entry<String, Color> entry :
                GATE_COLORS.entrySet()) {

            legend.add(

                    createLegendItem(

                            shortGateType(entry.getKey()),

                            entry.getValue()
                    )
            );
        }

        legend.add(
                createLegendItem("INPUT", INPUT_COLOR)
        );

        legend.add(
                createLegendItem("OUTPUT", OUTPUT_COLOR)
        );

        legend.add(
                createLegendItem("INOUT", INOUT_COLOR)
        );

        return legend;
    }

    private JPanel createLegendItem(

            String name,

            Color color

    ) {

        JPanel item = new JPanel(
                new FlowLayout(FlowLayout.LEFT, 4, 0)
        );

        item.setOpaque(false);

        JPanel square = new JPanel();

        square.setBackground(color);

        square.setPreferredSize(
                new Dimension(12, 12)
        );

        JLabel label = new JLabel(name);

        label.setForeground(TEXT);

        label.setFont(
                new Font("SansSerif", Font.PLAIN, 11)
        );

        item.add(square);

        item.add(label);

        return item;
    }

    // =========================================
    // STATUS BAR
    // =========================================

    private JPanel createStatusBar() {

        JPanel bar = new JPanel(
                new BorderLayout()
        );

        bar.setBackground(PANEL);

        bar.setBorder(
                new EmptyBorder(8, 12, 8, 12)
        );

        statusLabel.setForeground(SUCCESS);

        JLabel disclaimer = new JLabel(

                "Abstract layout units | Routing not performed"
        );

        disclaimer.setForeground(MUTED);

        bar.add(statusLabel, BorderLayout.WEST);

        bar.add(disclaimer, BorderLayout.EAST);

        return bar;
    }

    // =========================================
    // BUTTON ACTIONS
    // =========================================

    private void configureActions() {

        generateButton.addActionListener(

                event -> generateFloorplan()
        );

        fitButton.addActionListener(

                event -> canvas.resetView()
        );

        zoomInButton.addActionListener(

                event -> canvas.changeZoom(1.2)
        );

        zoomOutButton.addActionListener(

                event -> canvas.changeZoom(1.0 / 1.2)
        );

        showRows.addActionListener(
                event -> canvas.repaint()
        );

        showLabels.addActionListener(
                event -> canvas.repaint()
        );

        showTerminals.addActionListener(
                event -> canvas.repaint()
        );

        showGrid.addActionListener(
                event -> canvas.repaint()
        );
    }

    // =========================================
    // BACKGROUND FLOORPLAN GENERATION
    // =========================================

    private void generateFloorplan() {

        String module = (String)
                moduleSelector.getSelectedItem();

        PlacementStrategy strategy =

                strategySelector.getSelectedIndex() == 0

                ? PlacementStrategy.FIRST_FIT_DECREASING

                : PlacementStrategy.BEST_FIT_DECREASING;

        generateButton.setEnabled(false);

        moduleSelector.setEnabled(false);

        strategySelector.setEnabled(false);

        statusLabel.setForeground(WARNING);

        statusLabel.setText(

                "Generating floorplan for " + module + "..."
        );

        SwingWorker<FloorplanSnapshot, Void> worker =

                new SwingWorker<>() {

            @Override
            protected FloorplanSnapshot doInBackground()

                    throws Exception {

                return buildFloorplan(module, strategy);
            }

            @Override
            protected void done() {

                try {

                    currentSnapshot = get();

                    canvas.setSnapshot(currentSnapshot);

                    updateStatistics(currentSnapshot);

                    updateValidation(currentSnapshot);

                    inspectorArea.setText(

                            "GATE AND TERMINAL INSPECTOR\n\n"

                            + "Click a logic gate or external "

                            + "terminal to inspect its details.\n\n"

                            + "Drag the canvas to pan.\n"

                            + "Scroll to zoom.\n"

                            + "Use Fit View to reset."
                    );

                    boolean valid = currentSnapshot

                            .validation().isValid();

                    statusLabel.setForeground(

                            valid ? SUCCESS : ERROR
                    );

                    statusLabel.setText(

                            currentSnapshot.moduleName()

                            + " | "

                            + currentSnapshot.validation()
                                    .getStatus()

                            + " | "

                            + currentSnapshot.gateResult()
                                    .getPlacedGateCount()

                            + " gates placed"
                    );

                    printConsoleReport(currentSnapshot);

                } catch (Exception exception) {

                    statusLabel.setForeground(ERROR);

                    statusLabel.setText(
                            "Floorplan generation failed"
                    );

                    Throwable cause = exception.getCause();

                    String message = cause == null

                            ? exception.toString()

                            : cause.toString();

                    JOptionPane.showMessageDialog(

                            FloorplanVisualizer.this,

                            message,

                            "Generation Error",

                            JOptionPane.ERROR_MESSAGE
                    );

                    exception.printStackTrace();

                } finally {

                    generateButton.setEnabled(true);

                    moduleSelector.setEnabled(true);

                    strategySelector.setEnabled(true);
                }
            }
        };

        worker.execute();
    }

    // =========================================
    // COMPLETE FLOORPLAN PIPELINE
    // =========================================

    public static FloorplanSnapshot buildFloorplan(

            String module,

            PlacementStrategy strategy

    ) throws Exception {

        if (!List.of(MODULES).contains(module)) {

            throw new IllegalArgumentException(

                    "Unsupported hardware module: " + module
            );
        }

        YosysDesign design =

                new YosysNetlistImporter()

                .importNetlist(

                        NETLIST_DIRECTORY.resolve(

                                module + ".json"
                        ),

                        module
                );

        DynamicFloorplanner.OptimizationResult optimization =

                DynamicFloorplanner.optimize(design);

        FloorplanConfig config =

                optimization.getSelectedConfig()

                .orElseThrow(

                        () -> new IllegalStateException(

                                "No feasible floorplan found"
                        )
                );

        GatePlacementResult gates =

                RealGatePlacer.place(

                        design,

                        config,

                        strategy
                );

        TerminalPlacementResult terminals =

                ExternalPortPlacer.place(

                        design,

                        config
                );

        ValidationReport validation =

                FloorplanValidator.validate(

                        design,

                        gates,

                        terminals
                );

        long referenceArea =

                FloorplanConfig.createDefault().getDieArea();

        double areaReduction =

                (referenceArea - config.getDieArea())

                * 100.0 / referenceArea;

        return new FloorplanSnapshot(

                module,

                config,

                gates,

                terminals,

                validation,

                design.getConnectedSignalCount(),

                design.getTotalEndpointCount(),

                areaReduction
        );
    }

    // =========================================
    // STATISTICS PANEL
    // =========================================

    private void updateStatistics(

            FloorplanSnapshot snapshot

    ) {

        FloorplanConfig config = snapshot.config();

        GatePlacementResult gates = snapshot.gateResult();

        ValidationReport validation = snapshot.validation();

        StringBuilder text = new StringBuilder();

        text.append("FLOORPLAN STATISTICS\n");

        text.append("============================\n\n");

        text.append("Module: ")

                .append(snapshot.moduleName())

                .append("\n\n");

        text.append("DIE AND CORE\n");

        text.append("----------------------------\n");

        text.append("Die: ")

                .append(config.getDieWidth())

                .append(" x ")

                .append(config.getDieHeight())

                .append("\n");

        text.append("Die area: ")

                .append(config.getDieArea())

                .append("\n");

        text.append("Core: ")

                .append(config.getCoreWidth())

                .append(" x ")

                .append(config.getCoreHeight())

                .append("\n");

        text.append("Core area: ")

                .append(config.getCoreArea())

                .append("\n");

        text.append("Cell area: ")

                .append(gates.getPlacedCellArea())

                .append("\n");

        text.append(String.format(

                Locale.US,

                "Core utilization: %.2f%%\n",

                gates.getCoreUtilization()
        ));

        text.append(String.format(

                Locale.US,

                "Die utilization: %.2f%%\n",

                gates.getDieUtilization()
        ));

        text.append(String.format(

                Locale.US,

                "Area reduction: %.2f%%\n",

                snapshot.areaReduction()
        ));

        text.append("Reference die: 60 x 50\n");

        text.append("\nPLACEMENT\n");

        text.append("----------------------------\n");

        text.append("Strategy: ")

                .append(gates.getStrategy())

                .append("\n");

        text.append("Expected gates: ")

                .append(gates.getExpectedGateCount())

                .append("\n");

        text.append("Placed gates: ")

                .append(gates.getPlacedGateCount())

                .append("\n");

        text.append("Unplaced gates: ")

                .append(gates.getUnplacedGateCount())

                .append("\n");

        text.append("Available rows: ")

                .append(gates.getAvailableRows())

                .append("\n");

        text.append("Used rows: ")

                .append(gates.getUsedRows())

                .append("\n");

        text.append("External terminals: ")

                .append(

                        snapshot.terminalResult()

                        .getPlacedTerminalCount()
                )

                .append("\n");

        text.append(String.format(

                Locale.US,

                "Placement coverage: %.2f%%\n",

                gates.getPlacementCoverage()
        ));

        text.append(String.format(

                Locale.US,

                "Placement time: %.3f ms\n",

                gates.getElapsedMilliseconds()
        ));

        text.append("\nELECTRICAL DESIGN\n");

        text.append("----------------------------\n");

        text.append("Connected signals: ")

                .append(snapshot.signalCount())

                .append("\n");

        text.append("Endpoints: ")

                .append(snapshot.endpointCount())

                .append("\n");

        text.append("\nGATE DISTRIBUTION\n");

        text.append("----------------------------\n");

        Map<String, Integer> distribution =

                new java.util.TreeMap<>();

        for (PlacedGate gate : gates.getPlacedGates()) {

            distribution.merge(

                    shortGateType(gate.gateType()),

                    1,

                    Integer::sum
            );
        }

        distribution.forEach(

                (type, count) -> text.append(type)

                        .append(": ")

                        .append(count)

                        .append("\n")
        );

        text.append("\nVALIDATION\n");

        text.append("----------------------------\n");

        text.append("Status: ")

                .append(validation.getStatus())

                .append("\n");

        text.append("Errors: ")

                .append(validation.getErrorCount())

                .append("\n");

        text.append("Warnings: ")

                .append(validation.getWarningCount())

                .append("\n");

        text.append("\nRouting: NOT PERFORMED\n");

        text.append("Manufacturing signoff: NOT PERFORMED\n");

        statisticsArea.setText(text.toString());

        statisticsArea.setCaretPosition(0);
    }

    // =========================================
    // VALIDATION PANEL
    // =========================================

    private void updateValidation(

            FloorplanSnapshot snapshot

    ) {

        ValidationReport report = snapshot.validation();

        StringBuilder text = new StringBuilder();

        text.append("PHYSICAL VALIDATION\n");

        text.append("============================\n\n");

        text.append("Module: ")

                .append(report.getModuleName())

                .append("\n");

        text.append("Status: ")

                .append(report.getStatus())

                .append("\n");

        text.append("Errors: ")

                .append(report.getErrorCount())

                .append("\n");

        text.append("Warnings: ")

                .append(report.getWarningCount())

                .append("\n\n");

        for (FloorplanValidator.Category category :

                FloorplanValidator.Category.values()) {

            text.append(category)

                    .append(": ");

            if (report.hasErrorsInCategory(category)) {

                text.append("FAILED");

            } else if (!report

                    .getIssuesByCategory(category)

                    .isEmpty()) {

                text.append("WARNING");

            } else {

                text.append("PASSED");
            }

            text.append("\n");
        }

        text.append("\nPAIR CHECK STATISTICS\n");

        text.append("----------------------------\n");

        text.append("Gate pairs: ")

                .append(report.getGatePairsChecked())

                .append("\n");

        text.append("Gate-terminal pairs: ")

                .append(report.getGateTerminalPairsChecked())

                .append("\n");

        text.append("\nVALIDATION ISSUES\n");

        text.append("----------------------------\n");

        if (report.getIssues().isEmpty()) {

            text.append("No validation issues.\n");

        } else {

            for (FloorplanValidator.ValidationIssue issue :

                    report.getIssues()) {

                text.append(issue.severity())

                        .append(": ")

                        .append(issue.category())

                        .append("\n")

                        .append(issue.message())

                        .append("\n\n");
            }
        }

        text.append("\nReady for routing stage: ")

                .append(

                        report.isReadyForRouting()

                        ? "YES" : "NO"
                );

        text.append("\nActual routing: NOT VERIFIED\n");

        text.append("Manufacturing signoff: NOT PERFORMED\n");

        validationArea.setText(text.toString());

        validationArea.setCaretPosition(0);
    }

    // =========================================
    // GATE INSPECTOR
    // =========================================

    private void inspectGate(PlacedGate gate) {

        String text = String.format(

                Locale.US,

                """
                STANDARD-CELL INSPECTOR
                ============================

                Instance:
                %s

                Gate type: %s

                X coordinate: %d
                Y coordinate: %d

                Width: %d
                Height: %d
                Area: %d

                Row index: %d

                Center X: %.2f
                Center Y: %.2f

                Right boundary: %d
                Bottom boundary: %d

                Units: Abstract layout units
                """,

                gate.instanceName(),

                gate.gateType(),

                gate.x(),

                gate.y(),

                gate.width(),

                gate.height(),

                gate.getArea(),

                gate.rowIndex(),

                gate.getCenterX(),

                gate.getCenterY(),

                gate.getRight(),

                gate.getBottom()
        );

        inspectorArea.setText(text);

        inspectorArea.setCaretPosition(0);
    }

    // =========================================
    // TERMINAL INSPECTOR
    // =========================================

    private void inspectTerminal(Terminal terminal) {

        String text = String.format(

                Locale.US,

                """
                EXTERNAL TERMINAL INSPECTOR
                ============================

                Terminal: %s

                Port: %s

                Direction: %s

                Port width: %d

                Bit position: %d

                Verilog index: %d

                Electrical reference: %s

                Side: %s

                Slot index: %d

                X coordinate: %d

                Y coordinate: %d

                Units: Abstract layout units
                """,

                terminal.getName(),

                terminal.portName(),

                terminal.direction(),

                terminal.portWidth(),

                terminal.bitPosition(),

                terminal.verilogIndex(),

                terminal.bit(),

                terminal.side(),

                terminal.slotIndex(),

                terminal.x(),

                terminal.y()
        );

        inspectorArea.setText(text);

        inspectorArea.setCaretPosition(0);
    }

    // =========================================
    // FLOORPLAN DRAWING CANVAS
    // =========================================

    private final class FloorplanCanvas extends JPanel {

        private static final long serialVersionUID = 1L;

        private FloorplanSnapshot snapshot;

        private double zoom = 1.0;

        private double panX = 0;

        private double panY = 0;

        private Point dragStart;

        private boolean dragging;

        private PlacedGate selectedGate;

        private Terminal selectedTerminal;

        private FloorplanCanvas() {

            setBackground(BACKGROUND);

            setPreferredSize(
                    new Dimension(850, 650)
            );

            setToolTipText("");

            MouseAdapter mouse = new MouseAdapter() {

                @Override
                public void mousePressed(MouseEvent event) {

                    dragStart = event.getPoint();

                    dragging = false;
                }

                @Override
                public void mouseDragged(MouseEvent event) {

                    if (dragStart == null) {

                        return;
                    }

                    panX += event.getX() - dragStart.x;

                    panY += event.getY() - dragStart.y;

                    dragStart = event.getPoint();

                    dragging = true;

                    repaint();
                }

                @Override
                public void mouseReleased(MouseEvent event) {

                    if (!dragging) {

                        selectAt(event.getPoint());
                    }

                    dragStart = null;

                    dragging = false;
                }

                @Override
                public void mouseWheelMoved(

                        MouseWheelEvent event

                ) {

                    changeZoom(

                            Math.pow(

                                    1.12,

                                    -event.getPreciseWheelRotation()
                            )
                    );
                }
            };

            addMouseListener(mouse);

            addMouseMotionListener(mouse);

            addMouseWheelListener(mouse);
        }

        private void setSnapshot(

                FloorplanSnapshot snapshot

        ) {

            this.snapshot = snapshot;

            selectedGate = null;

            selectedTerminal = null;

            resetView();
        }

        private void resetView() {

            zoom = 1.0;

            panX = 0;

            panY = 0;

            updateZoomLabel();

            repaint();
        }

        private void changeZoom(double factor) {

            zoom = Math.max(

                    0.25,

                    Math.min(8.0, zoom * factor)
            );

            updateZoomLabel();

            repaint();
        }

        private void updateZoomLabel() {

            zoomLabel.setText(

                    Math.round(zoom * 100) + "%"
            );
        }

        private double getScale() {

            if (snapshot == null) {

                return 1.0;
            }

            double widthScale =

                    Math.max(1, getWidth() - 130.0)

                    / snapshot.config().getDieWidth();

            double heightScale =

                    Math.max(1, getHeight() - 130.0)

                    / snapshot.config().getDieHeight();

            return Math.min(widthScale, heightScale)

                    * zoom;
        }

        private AffineTransform getViewTransform() {

            double scale = getScale();

            double dieWidth = snapshot.config().getDieWidth();

            double dieHeight = snapshot.config().getDieHeight();

            double originX =

                    (getWidth() - dieWidth * scale) / 2.0

                    + panX;

            double originY =

                    (getHeight() - dieHeight * scale) / 2.0

                    + panY;

            AffineTransform transform =

                    new AffineTransform();

            transform.translate(originX, originY);

            transform.scale(scale, scale);

            return transform;
        }

        private Point2D toLayoutPoint(Point point) {

            if (snapshot == null) {

                return null;
            }

            try {

                return getViewTransform()

                        .inverseTransform(point, null);

            } catch (NoninvertibleTransformException exception) {

                return null;
            }
        }

        // =====================================
        // GATE HIT DETECTION
        // =====================================

        private PlacedGate findGate(Point2D point) {

            if (point == null || snapshot == null) {

                return null;
            }

            for (PlacedGate gate :

                    snapshot.gateResult().getPlacedGates()) {

                if (point.getX() >= gate.x()

                        && point.getX() < gate.getRight()

                        && point.getY() >= gate.y()

                        && point.getY() < gate.getBottom()) {

                    return gate;
                }
            }

            return null;
        }

        // =====================================
        // TERMINAL HIT DETECTION
        // =====================================

        private Terminal findTerminal(Point2D point) {

            if (point == null

                    || snapshot == null

                    || !showTerminals.isSelected()) {

                return null;
            }

            double tolerance = 9.0 / getScale();

            Terminal closest = null;

            double closestDistance = tolerance;

            for (Terminal terminal :

                    snapshot.terminalResult().getTerminals()) {

                double distance = point.distance(

                        terminal.x(),

                        terminal.y()
                );

                if (distance <= closestDistance) {

                    closest = terminal;

                    closestDistance = distance;
                }
            }

            return closest;
        }

        private void selectAt(Point point) {

            Point2D layoutPoint = toLayoutPoint(point);

            selectedTerminal = findTerminal(layoutPoint);

            selectedGate = null;

            if (selectedTerminal != null) {

                inspectTerminal(selectedTerminal);

            } else {

                selectedGate = findGate(layoutPoint);

                if (selectedGate != null) {

                    inspectGate(selectedGate);

                } else {

                    inspectorArea.setText(

                            "No gate or terminal selected."
                    );
                }
            }

            repaint();
        }

        @Override
        public String getToolTipText(MouseEvent event) {

            Point2D point = toLayoutPoint(event.getPoint());

            Terminal terminal = findTerminal(point);

            if (terminal != null) {

                return terminal.getName()

                        + " | "

                        + terminal.direction();
            }

            PlacedGate gate = findGate(point);

            if (gate != null) {

                return shortGateType(gate.gateType())

                        + " | "

                        + gate.instanceName()

                        + " | ("

                        + gate.x()

                        + ", "

                        + gate.y()

                        + ")";
            }

            return null;
        }

        // =====================================
        // MAIN PAINT METHOD
        // =====================================

        @Override
        protected void paintComponent(Graphics graphics) {

            super.paintComponent(graphics);

            Graphics2D g = (Graphics2D) graphics.create();

            g.setRenderingHint(

                    RenderingHints.KEY_ANTIALIASING,

                    RenderingHints.VALUE_ANTIALIAS_ON
            );

            if (snapshot == null) {

                g.setColor(MUTED);

                g.setFont(

                        new Font("SansSerif", Font.PLAIN, 16)
                );

                g.drawString(

                        "Loading physical floorplan...",

                        30,

                        40
                );

                g.dispose();

                return;
            }

            AffineTransform original = g.getTransform();

            g.transform(getViewTransform());

            drawDie(g);

            drawCore(g);

            if (showGrid.isSelected()) {

                drawGrid(g);
            }

            if (showRows.isSelected()) {

                drawRows(g);
            }

            drawGates(g);

            if (showTerminals.isSelected()) {

                drawTerminals(g);
            }

            g.setTransform(original);

            drawOverlay(g);

            g.dispose();
        }

        // =====================================
        // DRAW DIE
        // =====================================

        private void drawDie(Graphics2D g) {

            FloorplanConfig config = snapshot.config();

            Rectangle2D die = new Rectangle2D.Double(

                    0,

                    0,

                    config.getDieWidth(),

                    config.getDieHeight()
            );

            g.setColor(new Color(28, 39, 57));

            g.fill(die);

            g.setColor(ACCENT);

            g.setStroke(

                    new BasicStroke(

                            (float) (2.0 / getScale())
                    )
            );

            g.draw(die);
        }

        // =====================================
        // DRAW CORE
        // =====================================

        private void drawCore(Graphics2D g) {

            FloorplanConfig config = snapshot.config();

            Rectangle2D core = new Rectangle2D.Double(

                    config.getCoreX(),

                    config.getCoreY(),

                    config.getCoreWidth(),

                    config.getCoreHeight()
            );

            g.setColor(new Color(17, 25, 40));

            g.fill(core);

            g.setColor(new Color(100, 116, 139));

            g.setStroke(

                    new BasicStroke(

                            (float) (1.0 / getScale())
                    )
            );

            g.draw(core);
        }

        // =====================================
        // DRAW GRID
        // =====================================

        private void drawGrid(Graphics2D g) {

            if (getScale() < 5) {

                return;
            }

            FloorplanConfig config = snapshot.config();

            g.setColor(new Color(148, 163, 184, 35));

            g.setStroke(

                    new BasicStroke(

                            (float) (0.6 / getScale())
                    )
            );

            for (int x = 0;

                    x <= config.getDieWidth();

                    x++) {

                g.draw(

                        new Line2D.Double(

                                x,

                                0,

                                x,

                                config.getDieHeight()
                        )
                );
            }

            for (int y = 0;

                    y <= config.getDieHeight();

                    y++) {

                g.draw(

                        new Line2D.Double(

                                0,

                                y,

                                config.getDieWidth(),

                                y
                        )
                );
            }
        }

        // =====================================
        // DRAW PLACEMENT ROWS
        // =====================================

        private void drawRows(Graphics2D g) {

            for (FloorplanConfig.PlacementRow row :

                    snapshot.config().getPlacementRows()) {

                Rectangle2D rectangle =

                        new Rectangle2D.Double(

                                row.x(),

                                row.y(),

                                row.width(),

                                row.height()
                        );

                g.setColor(

                        new Color(51, 65, 85, 110)
                );

                g.fill(rectangle);

                g.setColor(

                        new Color(100, 116, 139, 150)
                );

                g.setStroke(

                        new BasicStroke(

                                (float) (0.8 / getScale())
                        )
                );

                g.draw(rectangle);
            }
        }

        // =====================================
        // DRAW PHYSICAL LOGIC GATES
        // =====================================

        private void drawGates(Graphics2D g) {

            double scale = getScale();

            for (PlacedGate gate :

                    snapshot.gateResult().getPlacedGates()) {

                Rectangle2D rectangle =

                        new Rectangle2D.Double(

                                gate.x(),

                                gate.y(),

                                gate.width(),

                                gate.height()
                        );

                Color color = GATE_COLORS.getOrDefault(

                        gate.gateType(),

                        new Color(100, 116, 139)
                );

                g.setColor(color);

                g.fill(rectangle);

                boolean selected = gate.equals(selectedGate);

                g.setColor(

                        selected ? Color.WHITE : color.brighter()
                );

                g.setStroke(

                        new BasicStroke(

                                (float) (

                                        (selected ? 2.8 : 0.8)

                                        / scale
                                )
                        )
                );

                g.draw(rectangle);

                if (showLabels.isSelected()

                        && gate.width() * scale >= 25

                        && gate.height() * scale >= 12) {

                    drawGateLabel(g, gate, color);
                }
            }
        }

        private void drawGateLabel(

                Graphics2D g,

                PlacedGate gate,

                Color color

        ) {

            String label = shortGateType(gate.gateType());

            float fontSize = (float) Math.min(

                    0.95,

                    11.0 / getScale()
            );

            g.setFont(

                    new Font(

                            "SansSerif",

                            Font.BOLD,

                            12

                    ).deriveFont(fontSize)
            );

            FontMetrics metrics = g.getFontMetrics();

            double labelWidth = metrics

                    .getStringBounds(label, g)

                    .getWidth();

            if (labelWidth > gate.width() - 0.15) {

                return;
            }

            double brightness =

                    0.299 * color.getRed()

                    + 0.587 * color.getGreen()

                    + 0.114 * color.getBlue();

            g.setColor(

                    brightness > 155

                    ? Color.BLACK

                    : Color.WHITE
            );

            float x = (float) (

                    gate.getCenterX() - labelWidth / 2
            );

            float y = (float) (

                    gate.getCenterY() + fontSize * 0.35
            );

            g.drawString(label, x, y);
        }

        // =====================================
        // DRAW EXTERNAL TERMINALS
        // =====================================

        private void drawTerminals(Graphics2D g) {

            double scale = getScale();

            double radius = 4.5 / scale;

            for (Terminal terminal :

                    snapshot.terminalResult().getTerminals()) {

                Color color = terminalColor(terminal);

                Ellipse2D marker = new Ellipse2D.Double(

                        terminal.x() - radius,

                        terminal.y() - radius,

                        radius * 2,

                        radius * 2
                );

                g.setColor(color);

                g.fill(marker);

                boolean selected =

                        terminal.equals(selectedTerminal);

                g.setColor(

                        selected ? Color.WHITE : color.brighter()
                );

                g.setStroke(

                        new BasicStroke(

                                (float) (

                                        (selected ? 3.0 : 1.0)

                                        / scale
                                )
                        )
                );

                g.draw(marker);

                if (scale >= 7) {

                    drawTerminalLabel(g, terminal, color);
                }
            }
        }

        private void drawTerminalLabel(

                Graphics2D g,

                Terminal terminal,

                Color color

        ) {

            String name = terminal.getName();

            float fontSize = (float) (10.0 / getScale());

            g.setFont(

                    new Font(

                            "SansSerif",

                            Font.PLAIN,

                            12

                    ).deriveFont(fontSize)
            );

            double textWidth = g.getFontMetrics()

                    .getStringBounds(name, g)

                    .getWidth();

            double gap = 9.0 / getScale();

            double x = terminal.x();

            double y = terminal.y();

            String side = terminal.side()

                    .toString()

                    .toUpperCase(Locale.ROOT);

            switch (side) {

                case "LEFT":

                    x -= textWidth + gap;

                    y += fontSize * 0.35;

                    break;

                case "RIGHT":

                    x += gap;

                    y += fontSize * 0.35;

                    break;

                case "TOP":

                    x -= textWidth / 2;

                    y -= gap;

                    break;

                case "BOTTOM":

                    x -= textWidth / 2;

                    y += gap + fontSize;

                    break;

                default:

                    x += gap;

                    y -= gap;
            }

            g.setColor(color);

            g.drawString(

                    name,

                    (float) x,

                    (float) y
            );
        }

        // =====================================
        // DRAW SCREEN OVERLAY
        // =====================================

        private void drawOverlay(Graphics2D g) {

            FloorplanConfig config = snapshot.config();

            g.setColor(TEXT);

            g.setFont(

                    new Font("SansSerif", Font.BOLD, 15)
            );

            g.drawString(

                    snapshot.moduleName(),

                    16,

                    24
            );

            g.setColor(MUTED);

            g.setFont(

                    new Font("SansSerif", Font.PLAIN, 12)
            );

            g.drawString(

                    "Die: "

                    + config.getDieWidth()

                    + " x "

                    + config.getDieHeight()

                    + " | Gates: "

                    + snapshot.gateResult().getPlacedGateCount()

                    + " | Terminals: "

                    + snapshot.terminalResult()
                            .getPlacedTerminalCount(),

                    16,

                    43
            );

            g.drawString(

                    "Drag to pan | Scroll to zoom | Click to inspect",

                    16,

                    getHeight() - 16
            );
        }
    }

    // =========================================
    // HELPER METHODS
    // =========================================

    private static String shortGateType(String type) {

        return type.replace("$", "")

                .replace("_", "");
    }

    private static Color terminalColor(Terminal terminal) {

        String direction = String.valueOf(

                terminal.direction()

        ).toLowerCase(Locale.ROOT);

        return switch (direction) {

            case "input" -> INPUT_COLOR;

            case "output" -> OUTPUT_COLOR;

            case "inout" -> INOUT_COLOR;

            default -> MUTED;
        };
    }

    // =========================================
    // CONSOLE VERIFICATION REPORT
    // =========================================

    private static void printConsoleReport(

            FloorplanSnapshot snapshot

    ) {

        System.out.println();

        System.out.println(
                "========================================"
        );

        System.out.println(
                "SILICONROUTE V12 - FLOORPLAN VISUALIZER"
        );

        System.out.println(
                "========================================"
        );

        System.out.println(
                "Development: Day 13 - Step 7"
        );

        System.out.println(

                "Module: " + snapshot.moduleName()
        );

        System.out.println(

                "Die dimensions: "

                + snapshot.config().getDieWidth()

                + " x "

                + snapshot.config().getDieHeight()
        );

        System.out.println(

                "Physical gates: "

                + snapshot.gateResult().getPlacedGateCount()
        );

        System.out.println(

                "External terminals: "

                + snapshot.terminalResult()
                        .getPlacedTerminalCount()
        );

        System.out.println(

                "Placement rows: "

                + snapshot.config().getRowCount()
        );

        System.out.println(

                "Cell area: "

                + snapshot.gateResult().getPlacedCellArea()
        );

        System.out.printf(

                Locale.US,

                "Core utilization: %.2f%%%n",

                snapshot.gateResult().getCoreUtilization()
        );

        System.out.printf(

                Locale.US,

                "Area reduction: %.2f%%%n",

                snapshot.areaReduction()
        );

        System.out.println(

                "Validation: "

                + snapshot.validation().getStatus()
        );

        System.out.println(

                "Errors: "

                + snapshot.validation().getErrorCount()
        );

        System.out.println(

                "Warnings: "

                + snapshot.validation().getWarningCount()
        );

        System.out.println(
                "Floorplan visualization: GENERATED"
        );

        System.out.println(
                "Routing: NOT PERFORMED"
        );

        System.out.println(
                "========================================"
        );
    }

    // =========================================
    // APPLICATION LAUNCHER
    // =========================================

    public static void launch() {

        SwingUtilities.invokeLater(() -> {

            try {

                UIManager.setLookAndFeel(

                        UIManager.getCrossPlatformLookAndFeelClassName()
                );

            } catch (Exception exception) {

                System.out.println(

                        "Using default Swing appearance"
                );
            }

            FloorplanVisualizer window =

                    new FloorplanVisualizer();

            window.setVisible(true);
        });
    }

    public static void main(String[] args) {

        launch();
    }
}