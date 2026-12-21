package com.siliconroute.realrouting;

import java.awt.*;
import java.awt.event.*;
import java.awt.geom.*;
import java.awt.image.BufferedImage;

import java.nio.file.Files;
import java.nio.file.Path;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Locale;

import javax.imageio.ImageIO;
import javax.swing.*;
import javax.swing.border.EmptyBorder;

import com.siliconroute.eda.YosysDesign;
import com.siliconroute.eda.YosysNetlistImporter;
import com.siliconroute.eda.YosysCell.BitRef;

import com.siliconroute.realrouting.RoutingPin.GridPoint;
import com.siliconroute.realrouting.MultiLayerRouter.DesignRoutingResult;
import com.siliconroute.realrouting.MultiLayerRouter.NetRouteResult;
import com.siliconroute.realrouting.MultiLayerRouter.RoutingEdge;
import com.siliconroute.realrouting.RoutingValidator.ValidationReport;

public final class RoutingVisualizer extends JFrame {

    private static final long serialVersionUID = 1L;

    // =========================================
    // APPLICATION THEME
    // =========================================

    private static final Color BG =
            new Color(10, 15, 25);

    private static final Color PANEL =
            new Color(19, 27, 41);

    private static final Color BORDER =
            new Color(43, 57, 77);

    private static final Color TEXT =
            new Color(225, 235, 248);

    private static final Color MUTED =
            new Color(145, 163, 185);

    private static final Color CYAN =
            new Color(34, 211, 238);

    private static final Color GREEN =
            new Color(74, 222, 128);

    private static final Color RED =
            new Color(248, 113, 113);

    private static final Color AMBER =
            new Color(251, 191, 36);

    private static final Color[] LAYER_COLORS = {
            new Color(34, 211, 238),
            new Color(244, 114, 182),
            new Color(250, 204, 21),
            new Color(74, 222, 128),
            new Color(167, 139, 250),
            new Color(251, 146, 60),
            new Color(96, 165, 250),
            new Color(45, 212, 191)
    };

    private static final String[] MODULES = {
            "simple_and",
            "half_adder",
            "full_adder",
            "ripple_carry_adder",
            "alu_4bit"
    };

    // =========================================
    // APPLICATION STATE
    // =========================================

    private DesignRoutingResult routing;

    private ValidationReport validation;

    private BitRef selectedBit;

    private boolean busy;

    private boolean updatingNetList;

    private final Map<String, JLabel> metrics =
            new HashMap<>();

    private final List<NetRouteResult> displayedNets =
            new ArrayList<>();

    // =========================================
    // USER INTERFACE COMPONENTS
    // =========================================

    private final JComboBox<String> hardwareSelector =
            new JComboBox<>(MODULES);

    private final JButton routeButton =
            new JButton("Generate Routing");

    private final JButton fitButton =
            new JButton("Fit View");

    private final JButton exportButton =
            new JButton("Export PNG");

    private final JButton clearSelectionButton =
            new JButton("Clear Selection");

    private final JCheckBox showM1 =
            new JCheckBox("M1", true);

    private final JCheckBox showM2 =
            new JCheckBox("M2", true);

    private final JCheckBox showUpperLayers =
            new JCheckBox("M3+", true);

    private final JCheckBox showGates =
            new JCheckBox("Gates", true);

    private final JCheckBox showPins =
            new JCheckBox("Pins", true);

    private final JCheckBox showVias =
            new JCheckBox("Vias", true);

    private final JCheckBox showGrid =
            new JCheckBox("Grid", false);

    private final JCheckBox showHeatmap =
            new JCheckBox("Heatmap", false);

    private final JCheckBox showLabels =
            new JCheckBox("Labels", false);

    private final JCheckBox selectedOnly =
            new JCheckBox("Selected net only", false);

    private final JTextField searchField =
            new JTextField();

    private final DefaultListModel<String> netModel =
            new DefaultListModel<>();

    private final JList<String> netList =
            new JList<>(netModel);

    private final JTextArea inspector =
            new JTextArea();

    private final JTextArea validationArea =
            new JTextArea();

    private final JTextArea layerArea =
            new JTextArea();

    private final JLabel statusLabel =
            new JLabel("Ready");

    private final JLabel coordinateLabel =
            new JLabel("X: -  Y: -");

    private final JLabel zoomLabel =
            new JLabel("Zoom: 100%");

    private final JProgressBar progress =
            new JProgressBar();

    private final RoutingCanvas canvas =
            new RoutingCanvas();

    // =========================================
    // CONSTRUCTOR
    // =========================================

    public RoutingVisualizer() {

        super("SiliconRoute V13 | Multilayer Routing Studio");

        setDefaultCloseOperation(JFrame.DISPOSE_ON_CLOSE);

        setSize(1450, 900);

        setMinimumSize(new Dimension(950, 650));

        setLocationRelativeTo(null);

        getContentPane().setBackground(BG);

        setLayout(new BorderLayout(8, 8));

        add(createHeader(), BorderLayout.NORTH);

        add(createWorkspace(), BorderLayout.CENTER);

        add(createStatusBar(), BorderLayout.SOUTH);

        configureEvents();

        hardwareSelector.setSelectedItem("alu_4bit");

        exportButton.setEnabled(false);

        SwingUtilities.invokeLater(this::generateRouting);
    }

    // =========================================
    // COMPONENT STYLING
    // =========================================

    private static JPanel panel(LayoutManager layout) {

        JPanel panel = new JPanel(layout);

        panel.setBackground(PANEL);

        return panel;
    }

    private static JLabel label(
            String text,
            int size,
            Color color,
            boolean bold) {

        JLabel label = new JLabel(text);

        label.setForeground(color);

        label.setFont(new Font(
                Font.SANS_SERIF,
                bold ? Font.BOLD : Font.PLAIN,
                size
        ));

        return label;
    }

    private static void styleButton(
            JButton button,
            boolean primary) {

        button.setBackground(
                primary ? CYAN : PANEL
        );

        button.setForeground(
                primary ? BG : TEXT
        );

        button.setOpaque(true);

        button.setContentAreaFilled(true);

        button.setFocusPainted(false);

        button.setBorder(
                new EmptyBorder(9, 13, 9, 13)
        );

        button.setFont(
                new Font(Font.SANS_SERIF, Font.BOLD, 12)
        );

        button.setCursor(
                Cursor.getPredefinedCursor(
                        Cursor.HAND_CURSOR
                )
        );
    }

    private static void styleCheckBox(
            JCheckBox checkBox,
            Color color) {

        checkBox.setOpaque(false);

        checkBox.setForeground(color);

        checkBox.setFocusPainted(false);

        checkBox.setFont(
                new Font(Font.SANS_SERIF, Font.PLAIN, 12)
        );
    }

    private static void styleTextArea(JTextArea area) {

        area.setBackground(BG);

        area.setForeground(TEXT);

        area.setCaretColor(CYAN);

        area.setEditable(false);

        area.setFont(
                new Font(Font.MONOSPACED, Font.PLAIN, 12)
        );

        area.setBorder(
                new EmptyBorder(10, 10, 10, 10)
        );

        area.setLineWrap(true);

        area.setWrapStyleWord(true);
    }

    private static JScrollPane scroll(Component component) {

        JScrollPane scroll =
                new JScrollPane(component);

        scroll.setBorder(
                BorderFactory.createLineBorder(BORDER)
        );

        scroll.getViewport().setBackground(BG);

        return scroll;
    }

    // =========================================
    // HEADER
    // =========================================

    private JPanel createHeader() {

        JPanel header = panel(new BorderLayout(8, 8));

        header.setBorder(
                new EmptyBorder(12, 16, 8, 16)
        );

        JPanel titlePanel =
                panel(new GridLayout(2, 1));

        titlePanel.add(
                label("SILICONROUTE", 25, CYAN, true)
        );

        titlePanel.add(
                label(
                        "V13  /  MULTILAYER ROUTING STUDIO",
                        12,
                        MUTED,
                        true
                )
        );

        header.add(titlePanel, BorderLayout.WEST);

        JPanel actions =
                panel(new FlowLayout(FlowLayout.RIGHT, 8, 5));

        hardwareSelector.setBackground(PANEL);

        hardwareSelector.setForeground(TEXT);

        hardwareSelector.setPreferredSize(
                new Dimension(175, 34)
        );

        styleButton(routeButton, true);

        styleButton(fitButton, false);

        styleButton(exportButton, false);

        actions.add(label("Hardware", 12, MUTED, true));

        actions.add(hardwareSelector);

        actions.add(routeButton);

        actions.add(fitButton);

        actions.add(exportButton);

        header.add(actions, BorderLayout.EAST);

        JPanel metricPanel =
                panel(new GridLayout(1, 7, 8, 0));

        metricPanel.add(createMetric("Gates"));

        metricPanel.add(createMetric("Nets"));

        metricPanel.add(createMetric("Routed"));

        metricPanel.add(createMetric("Wire length"));

        metricPanel.add(createMetric("Vias"));

        metricPanel.add(createMetric("Open nets"));

        metricPanel.add(createMetric("Validation"));

        header.add(metricPanel, BorderLayout.SOUTH);

        return header;
    }

    private JPanel createMetric(String name) {

        JPanel card = panel(new GridLayout(2, 1, 0, 5));

        card.setBackground(BG);

        card.setBorder(
                BorderFactory.createCompoundBorder(
                        BorderFactory.createLineBorder(BORDER),
                        new EmptyBorder(10, 12, 10, 12)
                )
        );

        card.add(label(name, 11, MUTED, true));

        JLabel value = label("--", 19, CYAN, true);

        metrics.put(name, value);

        card.add(value);

        return card;
    }

    private void setMetric(
            String name,
            String value,
            Color color) {

        JLabel metric = metrics.get(name);

        if (metric != null) {

            metric.setText(value);

            metric.setForeground(color);
        }
    }

    // =========================================
    // MAIN WORKSPACE
    // =========================================

    private Component createWorkspace() {

        JPanel drawingPanel =
                panel(new BorderLayout(5, 5));

        drawingPanel.add(
                createDrawingToolbar(),
                BorderLayout.NORTH
        );

        drawingPanel.add(canvas, BorderLayout.CENTER);

        drawingPanel.add(
                createLegend(),
                BorderLayout.SOUTH
        );

        JSplitPane rightSplit = new JSplitPane(
                JSplitPane.HORIZONTAL_SPLIT,
                drawingPanel,
                createInspectorPanel()
        );

        rightSplit.setResizeWeight(0.76);

        rightSplit.setDividerLocation(800);

        rightSplit.setDividerSize(6);

        rightSplit.setBorder(null);

        JSplitPane mainSplit = new JSplitPane(
                JSplitPane.HORIZONTAL_SPLIT,
                createNetPanel(),
                rightSplit
        );

        mainSplit.setDividerLocation(235);

        mainSplit.setResizeWeight(0.0);

        mainSplit.setDividerSize(6);

        mainSplit.setBorder(null);

        return mainSplit;
    }

    // =========================================
    // NET EXPLORER
    // =========================================

    private JPanel createNetPanel() {

        JPanel panel = panel(new BorderLayout(6, 8));

        panel.setPreferredSize(
                new Dimension(235, 600)
        );

        panel.setBorder(
                new EmptyBorder(12, 10, 12, 10)
        );

        JPanel top = panel(new GridLayout(3, 1, 0, 8));

        top.add(label("NET EXPLORER", 15, CYAN, true));

        top.add(label("Search signal or net name", 11, MUTED, false));

        searchField.setBackground(BG);

        searchField.setForeground(TEXT);

        searchField.setCaretColor(CYAN);

        searchField.setBorder(
                BorderFactory.createCompoundBorder(
                        BorderFactory.createLineBorder(BORDER),
                        new EmptyBorder(7, 7, 7, 7)
                )
        );

        top.add(searchField);

        panel.add(top, BorderLayout.NORTH);

        netList.setBackground(BG);

        netList.setForeground(TEXT);

        netList.setSelectionBackground(
                new Color(22, 78, 99)
        );

        netList.setSelectionForeground(Color.WHITE);

        netList.setSelectionMode(
                ListSelectionModel.SINGLE_SELECTION
        );

        netList.setFixedCellHeight(32);

        netList.setFont(
                new Font(Font.MONOSPACED, Font.PLAIN, 11)
        );

        netList.setCellRenderer(
                new DefaultListCellRenderer() {

                    private static final long serialVersionUID = 1L;

                    @Override
                    public Component getListCellRendererComponent(
                            JList<?> list,
                            Object value,
                            int index,
                            boolean selected,
                            boolean focus) {

                        JLabel item = (JLabel)
                                super.getListCellRendererComponent(
                                        list,
                                        value,
                                        index,
                                        selected,
                                        focus
                                );

                        item.setBorder(
                                new EmptyBorder(4, 6, 4, 6)
                        );

                        if (!selected
                                && index >= 0
                                && index < displayedNets.size()) {

                            NetRouteResult result =
                                    displayedNets.get(index);

                            item.setForeground(
                                    result.status()
                                            == MultiLayerRouter.RouteStatus.ROUTED
                                            ? GREEN : AMBER
                            );
                        }

                        return item;
                    }
                }
        );

        panel.add(scroll(netList), BorderLayout.CENTER);

        styleButton(clearSelectionButton, false);

        styleCheckBox(selectedOnly, TEXT);

        JPanel bottom = panel(new GridLayout(2, 1, 0, 6));

        bottom.add(selectedOnly);

        bottom.add(clearSelectionButton);

        panel.add(bottom, BorderLayout.SOUTH);

        return panel;
    }

    // =========================================
    // DRAWING TOOLBAR
    // =========================================

    private JPanel createDrawingToolbar() {

        JPanel toolbar =
                panel(new GridLayout(2, 1, 0, 3));

        JPanel first =
                panel(new FlowLayout(FlowLayout.LEFT, 9, 3));

        JPanel second =
                panel(new FlowLayout(FlowLayout.LEFT, 9, 3));

        styleCheckBox(showM1, LAYER_COLORS[0]);

        styleCheckBox(showM2, LAYER_COLORS[1]);

        styleCheckBox(showUpperLayers, AMBER);

        styleCheckBox(showGates, TEXT);

        styleCheckBox(showPins, GREEN);

        styleCheckBox(showVias, AMBER);

        styleCheckBox(showGrid, MUTED);

        styleCheckBox(showHeatmap, AMBER);

        styleCheckBox(showLabels, TEXT);

        first.add(label("LAYERS", 11, MUTED, true));

        first.add(showM1);

        first.add(showM2);

        first.add(showUpperLayers);

        first.add(showVias);

        second.add(showGates);

        second.add(showPins);

        second.add(showGrid);

        second.add(showHeatmap);

        second.add(showLabels);

        JButton zoomIn = new JButton("+");

        JButton zoomOut = new JButton("-");

        styleButton(zoomIn, false);

        styleButton(zoomOut, false);

        zoomIn.addActionListener(event ->
                canvas.zoomAtCenter(1.2)
        );

        zoomOut.addActionListener(event ->
                canvas.zoomAtCenter(1.0 / 1.2)
        );

        zoomLabel.setForeground(MUTED);

        second.add(zoomOut);

        second.add(zoomIn);

        second.add(zoomLabel);

        toolbar.add(first);

        toolbar.add(second);

        return toolbar;
    }

    // =========================================
    // LEGEND
    // =========================================

    private JPanel createLegend() {

        JPanel legend =
                panel(new FlowLayout(FlowLayout.LEFT, 12, 7));

        legend.add(label("M1", 12, LAYER_COLORS[0], true));

        legend.add(label("M2", 12, LAYER_COLORS[1], true));

        legend.add(label("Via", 12, AMBER, true));

        legend.add(label("Pin", 12, GREEN, true));

        legend.add(label("Selected net", 12, Color.WHITE, true));

        legend.add(
                label(
                        "Wheel: zoom | Drag: pan | Click: select",
                        11,
                        MUTED,
                        false
                )
        );

        return legend;
    }

    // =========================================
    // INSPECTOR AND VALIDATION
    // =========================================

    private JPanel createInspectorPanel() {

        JPanel panel = panel(new BorderLayout(6, 8));

        panel.setPreferredSize(
                new Dimension(310, 600)
        );

        panel.setBorder(
                new EmptyBorder(10, 8, 10, 8)
        );

        panel.add(
                label("DESIGN INTELLIGENCE", 14, CYAN, true),
                BorderLayout.NORTH
        );

        styleTextArea(inspector);

        styleTextArea(validationArea);

        styleTextArea(layerArea);

        JTabbedPane tabs = new JTabbedPane();

        tabs.setBackground(PANEL);

        tabs.setForeground(TEXT);

        tabs.addTab("Inspector", scroll(inspector));

        tabs.addTab("Validation", scroll(validationArea));

        tabs.addTab("Layers", scroll(layerArea));

        panel.add(tabs, BorderLayout.CENTER);

        return panel;
    }

    // =========================================
    // STATUS BAR
    // =========================================

    private JPanel createStatusBar() {

        JPanel bar = panel(new BorderLayout(10, 0));

        bar.setBorder(
                new EmptyBorder(8, 12, 8, 12)
        );

        statusLabel.setForeground(GREEN);

        coordinateLabel.setForeground(MUTED);

        progress.setPreferredSize(
                new Dimension(110, 12)
        );

        progress.setVisible(false);

        JPanel right =
                panel(new FlowLayout(FlowLayout.RIGHT, 10, 0));

        right.add(progress);

        right.add(coordinateLabel);

        bar.add(statusLabel, BorderLayout.CENTER);

        bar.add(right, BorderLayout.EAST);

        return bar;
    }

    // =========================================
    // EVENT HANDLERS
    // =========================================

    private void configureEvents() {

        routeButton.addActionListener(event ->
                generateRouting()
        );

        fitButton.addActionListener(event ->
                canvas.fitView()
        );

        exportButton.addActionListener(event ->
                exportPNG()
        );

        clearSelectionButton.addActionListener(event ->
                clearSelection()
        );

        JCheckBox[] toggles = {
                showM1,
                showM2,
                showUpperLayers,
                showGates,
                showPins,
                showVias,
                showGrid,
                showHeatmap,
                showLabels,
                selectedOnly
        };

        for (JCheckBox toggle : toggles) {

            toggle.addActionListener(event ->
                    canvas.repaint()
            );
        }

        netList.addListSelectionListener(event -> {

            if (event.getValueIsAdjusting()
                    || updatingNetList) {

                return;
            }

            int index = netList.getSelectedIndex();

            if (index >= 0
                    && index < displayedNets.size()) {

                selectNet(
                        displayedNets.get(index)
                                .net().getBit()
                );
            }
        });

        searchField.getDocument().addDocumentListener(
                new javax.swing.event.DocumentListener() {

                    public void insertUpdate(
                            javax.swing.event.DocumentEvent event) {

                        refreshNetList();
                    }

                    public void removeUpdate(
                            javax.swing.event.DocumentEvent event) {

                        refreshNetList();
                    }

                    public void changedUpdate(
                            javax.swing.event.DocumentEvent event) {

                        refreshNetList();
                    }
                }
        );
    }

    // =========================================
    // BACKGROUND ROUTING
    // =========================================

    private record StudioData(
            DesignRoutingResult routing,
            ValidationReport validation) {
    }

    private void generateRouting() {

        if (busy) {

            return;
        }

        String module =
                (String) hardwareSelector.getSelectedItem();

        if (module == null) {

            return;
        }

        busy = true;

        routeButton.setEnabled(false);

        hardwareSelector.setEnabled(false);

        exportButton.setEnabled(false);

        progress.setVisible(true);

        progress.setIndeterminate(true);

        statusLabel.setForeground(AMBER);

        statusLabel.setText(
                "Generating placement and routing: " + module
        );

        SwingWorker<StudioData, Void> worker =
                new SwingWorker<>() {

                    @Override
                    protected StudioData doInBackground()
                            throws Exception {

                        Path path = Path.of(
                                System.getProperty("user.home"),
                                "Documents",
                                "SiliconRoute_EDA",
                                module + ".json"
                        );

                        YosysDesign design =
                                new YosysNetlistImporter()
                                        .importNetlist(path);

                        MultiLayerRouter router =
                                new MultiLayerRouter();

                        DesignRoutingResult result =
                                router.route(design);

                        ValidationReport report =
                                RoutingValidator.validate(result);

                        return new StudioData(result, report);
                    }

                    @Override
                    protected void done() {

                        try {

                            StudioData data = get();

                            routing = data.routing();

                            validation = data.validation();

                            selectedBit = null;

                            refreshNetList();

                            refreshDashboard();

                            refreshInspector();

                            canvas.fitView();

                            statusLabel.setForeground(
                                    validation.isValid()
                                            ? GREEN : AMBER
                            );

                            statusLabel.setText(
                                    "Loaded: "
                                            + routing.getModuleName()
                                            + " | Validation: "
                                            + validation.getStatus()
                            );

                            System.out.println(
                                    "=========================================="
                            );

                            System.out.println(
                                    "ROUTING STUDIO LOADED"
                            );

                            System.out.println(
                                    "Hardware: "
                                            + routing.getModuleName()
                            );

                            System.out.println(
                                    "Gates: "
                                            + routing.getNetlist()
                                                    .getGateCount()
                            );

                            System.out.println(
                                    "Electrical nets: "
                                            + routing.getNetlist()
                                                    .getNetCount()
                            );

                            System.out.println(
                                    "Physical pins: "
                                            + routing.getNetlist()
                                                    .getPinCount()
                            );

                            System.out.println(
                                    "Validation: "
                                            + validation.getStatus()
                            );

                            System.out.println(
                                    "Open nets: "
                                            + validation.getOpenNetCount()
                            );

                            System.out.println(
                                    "Short circuits: "
                                            + validation.getShortCircuitCount()
                            );

                            System.out.println(
                                    "INTERACTIVE ROUTING GUI: READY"
                            );

                            System.out.println(
                                    "=========================================="
                            );

                        } catch (Exception exception) {

                            statusLabel.setForeground(RED);

                            statusLabel.setText(
                                    "Routing generation failed"
                            );

                            exception.printStackTrace();

                            JOptionPane.showMessageDialog(
                                    RoutingVisualizer.this,
                                    exception.toString(),
                                    "Routing Error",
                                    JOptionPane.ERROR_MESSAGE
                            );

                        } finally {

                            busy = false;

                            routeButton.setEnabled(true);

                            hardwareSelector.setEnabled(true);

                            exportButton.setEnabled(routing != null);

                            progress.setIndeterminate(false);

                            progress.setVisible(false);

                            canvas.repaint();
                        }
                    }
                };

        worker.execute();
    }

    // =========================================
    // DASHBOARD UPDATE
    // =========================================

    private void refreshDashboard() {

        if (routing == null || validation == null) {

            return;
        }

        var netlist = routing.getNetlist();

        setMetric(
                "Gates",
                String.valueOf(netlist.getGateCount()),
                CYAN
        );

        setMetric(
                "Nets",
                String.valueOf(netlist.getNetCount()),
                CYAN
        );

        setMetric(
                "Routed",
                validation.getFullyConnectedNetCount()
                        + "/"
                        + validation.getRoutableNetCount(),
                validation.getOpenNetCount() == 0
                        ? GREEN : AMBER
        );

        setMetric(
                "Wire length",
                String.valueOf(routing.getTotalWireLength()),
                CYAN
        );

        setMetric(
                "Vias",
                String.valueOf(routing.getGrid().getViaCount()),
                AMBER
        );

        setMetric(
                "Open nets",
                String.valueOf(validation.getOpenNetCount()),
                validation.getOpenNetCount() == 0
                        ? GREEN : RED
        );

        setMetric(
                "Validation",
                validation.getStatus().toString(),
                validation.isValid() ? GREEN : RED
        );

        validationArea.setText(
                validation.createTextReport()
        );

        validationArea.setCaretPosition(0);

        refreshLayerStatistics();
    }

    // =========================================
    // LAYER STATISTICS
    // =========================================

    private void refreshLayerStatistics() {

        if (routing == null) {

            return;
        }

        RoutingGrid grid = routing.getGrid();

        RoutingConfig config =
                routing.getNetlist().getConfig();

        StringBuilder output = new StringBuilder();

        output.append("METAL LAYER ANALYSIS\n");

        output.append("========================\n\n");

        output.append("Grid: ")
                .append(config.getGridWidth())
                .append(" x ")
                .append(config.getGridHeight())
                .append("\n");

        output.append("Layers: ")
                .append(config.getLayerCount())
                .append("\n\n");

        long nodesPerLayer =
                (long) config.getGridWidth()
                        * config.getGridHeight();

        for (int layer = 0;
                layer < config.getLayerCount();
                layer++) {

            int occupied =
                    grid.getLayerOccupiedCount(layer);

            output.append("METAL ")
                    .append(layer + 1)
                    .append("\n");

            output.append("------------------------\n");

            output.append("Preferred: ")
                    .append(
                            config.getLayer(layer)
                                    .preferredDirection()
                    )
                    .append("\n");

            output.append("Blocked: ")
                    .append(grid.getLayerBlockedCount(layer))
                    .append("\n");

            output.append("Pins: ")
                    .append(grid.getLayerPinCount(layer))
                    .append("\n");

            output.append("Occupied: ")
                    .append(occupied)
                    .append("\n");

            output.append("Grid occupancy: ")
                    .append(String.format(
                            Locale.US,
                            "%.2f%%",
                            occupied * 100.0 / nodesPerLayer
                    ))
                    .append("\n\n");
        }

        output.append("ROUTING USAGE\n");

        output.append("------------------------\n");

        output.append("Total vias: ")
                .append(grid.getViaCount())
                .append("\n");

        output.append("Shared-use nodes: ")
                .append(grid.getCongestedNodeCount())
                .append("\n");

        output.append("Maximum path usage: ")
                .append(grid.getMaximumUsage())
                .append("\n\n");

        output.append(
                "Heatmap represents projected path usage.\n"
        );

        output.append(
                "Shared same-net paths are not shorts.\n"
        );

        output.append(
                "Manufacturing sign-off not performed.\n"
        );

        layerArea.setText(output.toString());

        layerArea.setCaretPosition(0);
    }

    // =========================================
    // NET SEARCH AND SELECTION
    // =========================================

    private void refreshNetList() {

        updatingNetList = true;

        try {

            netModel.clear();

            displayedNets.clear();

            if (routing == null) {

                return;
            }

            String query = searchField.getText()
                    .trim()
                    .toLowerCase(Locale.ROOT);

            for (NetRouteResult result : routing.getResults()) {

                RoutingNet net = result.net();

                String searchable =
                        net.getName()
                                + " "
                                + net.getElectricalName()
                                + " "
                                + net.getAliases();

                if (!searchable.toLowerCase(Locale.ROOT)
                        .contains(query)) {

                    continue;
                }

                displayedNets.add(result);

                String prefix =
                        result.status()
                                == MultiLayerRouter.RouteStatus.ROUTED
                                ? "[OK] "
                                : "[--] ";

                netModel.addElement(
                        prefix + net.getName()
                );

                if (selectedBit != null
                        && selectedBit.equals(net.getBit())) {

                    netList.setSelectedIndex(
                            displayedNets.size() - 1
                    );
                }
            }

        } finally {

            updatingNetList = false;
        }
    }

    private void selectNet(BitRef bit) {

        selectedBit = bit;

        updatingNetList = true;

        try {

            netList.clearSelection();

            for (int index = 0;
                    index < displayedNets.size();
                    index++) {

                if (displayedNets.get(index)
                        .net().getBit().equals(bit)) {

                    netList.setSelectedIndex(index);

                    netList.ensureIndexIsVisible(index);

                    break;
                }
            }

        } finally {

            updatingNetList = false;
        }

        refreshInspector();

        canvas.repaint();
    }

    private void clearSelection() {

        selectedBit = null;

        netList.clearSelection();

        selectedOnly.setSelected(false);

        refreshInspector();

        canvas.repaint();
    }

    private NetRouteResult findSelectedResult() {

        if (routing == null || selectedBit == null) {

            return null;
        }

        for (NetRouteResult result : routing.getResults()) {

            if (result.net().getBit().equals(selectedBit)) {

                return result;
            }
        }

        return null;
    }

    // =========================================
    // NET INSPECTOR
    // =========================================

    private void refreshInspector() {

        if (routing == null) {

            inspector.setText("No hardware loaded.");

            return;
        }

        StringBuilder output = new StringBuilder();

        NetRouteResult result = findSelectedResult();

        if (result == null) {

            var netlist = routing.getNetlist();

            var config = netlist.getConfig();

            output.append("HARDWARE OVERVIEW\n");

            output.append("========================\n\n");

            output.append("Module: ")
                    .append(routing.getModuleName())
                    .append("\n");

            output.append("Die: ")
                    .append(config.getGridWidth())
                    .append(" x ")
                    .append(config.getGridHeight())
                    .append("\n");

            output.append("Metal layers: ")
                    .append(config.getLayerCount())
                    .append("\n");

            output.append("Placed gates: ")
                    .append(netlist.getGateCount())
                    .append("\n");

            output.append("Electrical nets: ")
                    .append(netlist.getNetCount())
                    .append("\n");

            output.append("Physical pins: ")
                    .append(netlist.getPinCount())
                    .append("\n");

            output.append("Maximum fan-out: ")
                    .append(netlist.getMaximumFanOut())
                    .append("\n\n");

            output.append("ROUTING RESULTS\n");

            output.append("------------------------\n");

            output.append("Wire length: ")
                    .append(routing.getTotalWireLength())
                    .append("\n");

            output.append("Vias: ")
                    .append(routing.getGrid().getViaCount())
                    .append("\n");

            output.append("Open nets: ")
                    .append(validation.getOpenNetCount())
                    .append("\n");

            output.append("Short circuits: ")
                    .append(validation.getShortCircuitCount())
                    .append("\n");

            output.append("Connectivity: ")
                    .append(String.format(
                            Locale.US,
                            "%.2f%%",
                            validation.getConnectivityPercentage()
                    ))
                    .append("\n\n");

            output.append(
                    "Select a net from the explorer or click a wire.\n"
            );

        } else {

            RoutingNet net = result.net();

            output.append("SELECTED NET\n");

            output.append("========================\n\n");

            output.append("Name: ")
                    .append(net.getName())
                    .append("\n");

            output.append("Electrical ID: ")
                    .append(net.getElectricalName())
                    .append("\n");

            output.append("Status: ")
                    .append(result.status())
                    .append("\n");

            output.append("Pins: ")
                    .append(net.getPinCount())
                    .append("\n");

            output.append("Drivers: ")
                    .append(net.getDriverCount())
                    .append("\n");

            output.append("Sinks: ")
                    .append(net.getSinkCount())
                    .append("\n");

            output.append("Fan-out: ")
                    .append(net.getFanOut())
                    .append("\n");

            output.append("Connected sinks: ")
                    .append(result.getConnectedSinkCount())
                    .append("\n");

            output.append("Failed sinks: ")
                    .append(result.getFailedSinkCount())
                    .append("\n");

            output.append("Wire length: ")
                    .append(result.getWireLength())
                    .append("\n");

            output.append("Vias: ")
                    .append(result.getViaCount())
                    .append("\n");

            output.append("HPWL: ")
                    .append(net.calculateHPWL())
                    .append("\n\n");

            output.append("PHYSICAL ENDPOINTS\n");

            output.append("------------------------\n");

            for (RoutingPin pin : net.getPins()) {

                output.append(pin.getDisplayName())
                        .append("\n");

                output.append("  ")
                        .append(pin.getElectricalRole())
                        .append(" ")
                        .append(pin.getLocation())
                        .append("\n\n");
            }

            output.append("ALIASES\n");

            output.append("------------------------\n");

            for (String alias : net.getAliases()) {

                output.append(alias).append("\n");
            }

            output.append("\nVALIDATION ISSUES\n");

            output.append("------------------------\n");

            boolean found = false;

            for (var issue : validation.getIssues()) {

                if (issue.netName().equals(net.getName())) {

                    output.append(issue).append("\n\n");

                    found = true;
                }
            }

            if (!found) {

                output.append(
                        "No reported issues for this net name.\n"
                );
            }
        }

        inspector.setText(output.toString());

        inspector.setCaretPosition(0);
    }

    // =========================================
    // LAYER VISIBILITY
    // =========================================

    private boolean isLayerVisible(int layer) {

        if (layer == 0) {

            return showM1.isSelected();
        }

        if (layer == 1) {

            return showM2.isSelected();
        }

        return showUpperLayers.isSelected();
    }

    private boolean isNetVisible(BitRef bit) {

        return !selectedOnly.isSelected()
                || selectedBit == null
                || selectedBit.equals(bit);
    }

    // =========================================
    // INTERACTIVE ROUTING CANVAS
    // =========================================

    private final class RoutingCanvas extends JPanel {

        private static final long serialVersionUID = 1L;

        private double scale = 10.0;

        private double offsetX = 30.0;

        private double offsetY = 30.0;

        private double fitScale = 10.0;

        private Point lastMouse;

        private Point pressMouse;

        private boolean dragging;

        RoutingCanvas() {

            setBackground(BG);

            setOpaque(true);

            setPreferredSize(
                    new Dimension(800, 600)
            );

            setMinimumSize(
                    new Dimension(300, 300)
            );

            MouseAdapter mouse = new MouseAdapter() {

                @Override
                public void mousePressed(MouseEvent event) {

                    lastMouse = event.getPoint();

                    pressMouse = event.getPoint();

                    dragging = false;
                }

                @Override
                public void mouseDragged(MouseEvent event) {

                    if (lastMouse == null) {

                        return;
                    }

                    if (pressMouse != null
                            && pressMouse.distance(event.getPoint()) > 3) {

                        dragging = true;
                    }

                    offsetX += event.getX() - lastMouse.x;

                    offsetY += event.getY() - lastMouse.y;

                    lastMouse = event.getPoint();

                    setCursor(
                            Cursor.getPredefinedCursor(
                                    Cursor.MOVE_CURSOR
                            )
                    );

                    repaint();
                }

                @Override
                public void mouseReleased(MouseEvent event) {

                    if (!dragging
                            && SwingUtilities.isLeftMouseButton(event)) {

                        selectAt(event.getX(), event.getY());
                    }

                    lastMouse = null;

                    pressMouse = null;

                    setCursor(Cursor.getDefaultCursor());
                }

                @Override
                public void mouseMoved(MouseEvent event) {

                    int x = (int) Math.floor(
                            (event.getX() - offsetX) / scale
                    );

                    int y = (int) Math.floor(
                            (event.getY() - offsetY) / scale
                    );

                    coordinateLabel.setText(
                            "X: " + x + "  Y: " + y
                    );
                }

                @Override
                public void mouseWheelMoved(MouseWheelEvent event) {

                    double factor = Math.pow(
                            1.12,
                            -event.getPreciseWheelRotation()
                    );

                    zoomAt(
                            event.getX(),
                            event.getY(),
                            factor
                    );
                }
            };

            addMouseListener(mouse);

            addMouseMotionListener(mouse);

            addMouseWheelListener(mouse);

            addComponentListener(
                    new ComponentAdapter() {

                        @Override
                        public void componentResized(
                                ComponentEvent event) {

                            fitView();
                        }
                    }
            );
        }

        // =====================================
        // ZOOM AND FIT
        // =====================================

        void fitView() {

            if (routing == null
                    || getWidth() <= 0
                    || getHeight() <= 0) {

                return;
            }

            RoutingConfig config =
                    routing.getNetlist().getConfig();

            double availableWidth =
                    Math.max(50, getWidth() - 70);

            double availableHeight =
                    Math.max(50, getHeight() - 70);

            fitScale = Math.min(
                    availableWidth / config.getGridWidth(),
                    availableHeight / config.getGridHeight()
            );

            scale = fitScale;

            offsetX = (
                    getWidth()
                            - config.getGridWidth() * scale
            ) / 2.0;

            offsetY = (
                    getHeight()
                            - config.getGridHeight() * scale
            ) / 2.0;

            updateZoomLabel();

            repaint();
        }

        void zoomAtCenter(double factor) {

            zoomAt(
                    getWidth() / 2.0,
                    getHeight() / 2.0,
                    factor
            );
        }

        void zoomAt(
                double mouseX,
                double mouseY,
                double factor) {

            if (routing == null) {

                return;
            }

            double worldX =
                    (mouseX - offsetX) / scale;

            double worldY =
                    (mouseY - offsetY) / scale;

            scale = Math.max(
                    fitScale * 0.25,
                    Math.min(fitScale * 15.0, scale * factor)
            );

            offsetX = mouseX - worldX * scale;

            offsetY = mouseY - worldY * scale;

            updateZoomLabel();

            repaint();
        }

        private void updateZoomLabel() {

            zoomLabel.setText(
                    "Zoom: "
                            + Math.round(scale * 100.0 / fitScale)
                            + "%"
            );
        }

        // =====================================
        // WIRE HIT TESTING
        // =====================================

        private void selectAt(int screenX, int screenY) {

            if (routing == null) {

                return;
            }

            double bestDistance = 8.0;

            BitRef bestBit = null;

            for (NetRouteResult result : routing.getResults()) {

                BitRef bit = result.net().getBit();

                if (!isNetVisible(bit)) {

                    continue;
                }

                for (RoutingEdge edge : result.getUniqueEdges()) {

                    GridPoint a = edge.first();

                    GridPoint b = edge.second();

                    boolean via = a.layer() != b.layer();

                    if (via) {

                        if (!showVias.isSelected()
                                || !isLayerVisible(a.layer())
                                || !isLayerVisible(b.layer())) {

                            continue;
                        }

                    } else if (!isLayerVisible(a.layer())) {

                        continue;
                    }

                    double x1 =
                            offsetX + (a.x() + 0.5) * scale;

                    double y1 =
                            offsetY + (a.y() + 0.5) * scale;

                    double x2 =
                            offsetX + (b.x() + 0.5) * scale;

                    double y2 =
                            offsetY + (b.y() + 0.5) * scale;

                    double distance =
                            Line2D.ptSegDist(
                                    x1, y1,
                                    x2, y2,
                                    screenX, screenY
                            );

                    if (distance < bestDistance) {

                        bestDistance = distance;

                        bestBit = bit;
                    }
                }
            }

            if (showPins.isSelected()) {

                for (RoutingPin pin
                        : routing.getNetlist().getPins()) {

                    if (!isLayerVisible(pin.getLayer())
                            || !isNetVisible(pin.getBit())) {

                        continue;
                    }

                    double x = offsetX
                            + (pin.getX() + 0.5) * scale;

                    double y = offsetY
                            + (pin.getY() + 0.5) * scale;

                    double distance =
                            Point2D.distance(
                                    x, y, screenX, screenY
                            );

                    if (distance < bestDistance) {

                        bestDistance = distance;

                        bestBit = pin.getBit();
                    }
                }
            }

            if (bestBit != null) {

                selectNet(bestBit);

            } else {

                clearSelection();
            }
        }

        // =====================================
        // MAIN RENDERING
        // =====================================

        @Override
        protected void paintComponent(Graphics graphics) {

            super.paintComponent(graphics);

            Graphics2D g =
                    (Graphics2D) graphics.create();

            try {

                g.setRenderingHint(
                        RenderingHints.KEY_ANTIALIASING,
                        RenderingHints.VALUE_ANTIALIAS_ON
                );

                if (routing == null) {

                    g.setColor(MUTED);

                    g.setFont(
                            new Font(
                                    Font.SANS_SERIF,
                                    Font.BOLD,
                                    18
                            )
                    );

                    g.drawString(
                            "Generating hardware routing...",
                            30,
                            50
                    );

                    return;
                }

                drawLayout(
                        g,
                        scale,
                        offsetX,
                        offsetY
                );

            } finally {

                g.dispose();
            }
        }

        private void drawLayout(
                Graphics2D screen,
                double drawingScale,
                double drawingX,
                double drawingY) {

            Graphics2D g =
                    (Graphics2D) screen.create();

            try {

                g.translate(drawingX, drawingY);

                g.scale(drawingScale, drawingScale);

                var config =
                        routing.getNetlist().getConfig();

                var floorplan =
                        config.getFloorplan();

                int width = config.getGridWidth();

                int height = config.getGridHeight();

                // Die background.

                g.setColor(new Color(13, 22, 34));

                g.fill(new Rectangle2D.Double(
                        0, 0, width, height
                ));

                // Core area.

                g.setColor(new Color(18, 32, 45));

                g.fill(new Rectangle2D.Double(
                        floorplan.getCoreX(),
                        floorplan.getCoreY(),
                        floorplan.getCoreWidth(),
                        floorplan.getCoreHeight()
                ));

                if (showGrid.isSelected()) {

                    drawGrid(g, width, height);
                }

                if (showGates.isSelected()) {

                    drawGates(g);
                }

                if (showHeatmap.isSelected()) {

                    drawHeatmap(g);
                }

                // Unselected wires first.

                for (NetRouteResult result
                        : routing.getResults()) {

                    if (!isNetVisible(result.net().getBit())) {

                        continue;
                    }

                    if (selectedBit != null
                            && selectedBit.equals(
                                    result.net().getBit()
                            )) {

                        continue;
                    }

                    drawNet(g, result, false);
                }

                // Selected net above all other wires.

                NetRouteResult selected =
                        findSelectedResult();

                if (selected != null) {

                    drawNet(g, selected, true);
                }

                if (showPins.isSelected()) {

                    drawPins(g);
                }

                // Core boundary.

                g.setStroke(new BasicStroke(0.09f));

                g.setColor(new Color(71, 85, 105));

                g.draw(new Rectangle2D.Double(
                        floorplan.getCoreX(),
                        floorplan.getCoreY(),
                        floorplan.getCoreWidth(),
                        floorplan.getCoreHeight()
                ));

                // Die boundary.

                g.setColor(CYAN);

                g.setStroke(new BasicStroke(0.13f));

                g.draw(new Rectangle2D.Double(
                        0, 0, width, height
                ));

            } finally {

                g.dispose();
            }
        }

        // =====================================
        // GRID RENDERING
        // =====================================

        private void drawGrid(
                Graphics2D g,
                int width,
                int height) {

            g.setColor(new Color(45, 60, 78, 100));

            g.setStroke(new BasicStroke(0.025f));

            for (int x = 0; x <= width; x++) {

                g.draw(new Line2D.Double(
                        x, 0, x, height
                ));
            }

            for (int y = 0; y <= height; y++) {

                g.draw(new Line2D.Double(
                        0, y, width, y
                ));
            }
        }

        // =====================================
        // GATE RENDERING
        // =====================================

        private void drawGates(Graphics2D g) {

            for (var gate
                    : routing.getNetlist().getPlacedGates()) {

                Rectangle2D rectangle =
                        new Rectangle2D.Double(
                                gate.x(),
                                gate.y(),
                                gate.width(),
                                gate.height()
                        );

                int hueIndex =
                        Math.floorMod(
                                gate.gateType().hashCode(),
                                360
                        );

                Color gateColor = Color.getHSBColor(
                        hueIndex / 360.0f,
                        0.45f,
                        0.40f
                );

                g.setColor(gateColor);

                g.fill(rectangle);

                g.setColor(new Color(100, 116, 139));

                g.setStroke(new BasicStroke(0.06f));

                g.draw(rectangle);

                if (showLabels.isSelected()) {

                    String type = gate.gateType()
                            .replace("$_", "")
                            .replace("_", "");

                    Graphics2D textGraphics =
                            (Graphics2D) g.create();

                    try {

                        textGraphics.clip(rectangle);

                        textGraphics.setColor(TEXT);

                        textGraphics.setFont(
                                new Font(
                                        Font.MONOSPACED,
                                        Font.BOLD,
                                        1
                                ).deriveFont(0.46f)
                        );

                        textGraphics.drawString(
                                type,
                                gate.x() + 0.18f,
                                gate.y() + 0.85f
                        );

                    } finally {

                        textGraphics.dispose();
                    }
                }
            }
        }

        // =====================================
        // PROJECTED USAGE HEATMAP
        // =====================================

        private void drawHeatmap(Graphics2D g) {

            RoutingGrid grid = routing.getGrid();

            for (int y = 0; y < grid.getHeight(); y++) {

                for (int x = 0; x < grid.getWidth(); x++) {

                    int usage = grid.getProjectedUsage(x, y);

                    if (usage <= 0) {

                        continue;
                    }

                    Color color;

                    if (usage == 1) {

                        color = new Color(34, 197, 94, 75);

                    } else if (usage == 2) {

                        color = new Color(250, 204, 21, 105);

                    } else if (usage == 3) {

                        color = new Color(249, 115, 22, 145);

                    } else {

                        color = new Color(239, 68, 68, 180);
                    }

                    g.setColor(color);

                    g.fill(new Rectangle2D.Double(
                            x, y, 1, 1
                    ));
                }
            }
        }

        // =====================================
        // MULTILAYER WIRE RENDERING
        // =====================================

        private void drawNet(
                Graphics2D g,
                NetRouteResult result,
                boolean selected) {

            for (RoutingEdge edge : result.getUniqueEdges()) {

                GridPoint a = edge.first();

                GridPoint b = edge.second();

                if (a.layer() != b.layer()) {

                    continue;
                }

                if (!isLayerVisible(a.layer())) {

                    continue;
                }

                Color color = LAYER_COLORS[
                        a.layer() % LAYER_COLORS.length
                ];

                if (selected) {

                    color = Color.WHITE;

                } else if (selectedBit != null) {

                    color = new Color(
                            color.getRed(),
                            color.getGreen(),
                            color.getBlue(),
                            65
                    );
                }

                g.setColor(color);

                g.setStroke(
                        new BasicStroke(
                                selected ? 0.24f : 0.12f,
                                BasicStroke.CAP_ROUND,
                                BasicStroke.JOIN_ROUND
                        )
                );

                g.draw(new Line2D.Double(
                        a.x() + 0.5,
                        a.y() + 0.5,
                        b.x() + 0.5,
                        b.y() + 0.5
                ));
            }

            if (showVias.isSelected()) {

                drawNetVias(g, result, selected);
            }
        }

        // =====================================
        // VIA RENDERING
        // =====================================

        private void drawNetVias(
                Graphics2D g,
                NetRouteResult result,
                boolean selected) {

            for (RoutingEdge edge : result.getUniqueEdges()) {

                GridPoint a = edge.first();

                GridPoint b = edge.second();

                if (a.layer() == b.layer()) {

                    continue;
                }

                if (!isLayerVisible(a.layer())
                        || !isLayerVisible(b.layer())) {

                    continue;
                }

                double size = selected ? 0.58 : 0.38;

                double x = a.x() + 0.5;

                double y = a.y() + 0.5;

                Ellipse2D marker = new Ellipse2D.Double(
                        x - size / 2.0,
                        y - size / 2.0,
                        size,
                        size
                );

                g.setColor(
                        selected
                                ? Color.WHITE
                                : selectedBit == null
                                        ? AMBER
                                        : new Color(251, 191, 36, 75)
                );

                g.fill(marker);

                g.setColor(BG);

                g.setStroke(new BasicStroke(0.07f));

                g.draw(marker);
            }
        }

        // =====================================
        // PHYSICAL PIN RENDERING
        // =====================================

        private void drawPins(Graphics2D g) {

            for (RoutingPin pin
                    : routing.getNetlist().getPins()) {

                if (!isLayerVisible(pin.getLayer())
                        || !isNetVisible(pin.getBit())) {

                    continue;
                }

                boolean selected =
                        selectedBit != null
                                && selectedBit.equals(pin.getBit());

                double size = pin.isExternal()
                        ? 0.55 : 0.25;

                if (selected) {

                    size += 0.20;
                }

                double x = pin.getX() + 0.5;

                double y = pin.getY() + 0.5;

                Color color = pin.isDriver()
                        ? GREEN : AMBER;

                if (selected) {

                    color = Color.WHITE;

                } else if (selectedBit != null) {

                    color = new Color(
                            color.getRed(),
                            color.getGreen(),
                            color.getBlue(),
                            80
                    );
                }

                g.setColor(color);

                if (pin.isExternal()) {

                    g.fill(new Rectangle2D.Double(
                            x - size / 2.0,
                            y - size / 2.0,
                            size,
                            size
                    ));

                } else {

                    g.fill(new Ellipse2D.Double(
                            x - size / 2.0,
                            y - size / 2.0,
                            size,
                            size
                    ));
                }

                if (showLabels.isSelected()
                        && pin.isExternal()) {

                    g.setFont(
                            new Font(
                                    Font.MONOSPACED,
                                    Font.PLAIN,
                                    1
                            ).deriveFont(0.48f)
                    );

                    g.drawString(
                            pin.getDisplayName(),
                            (float) (x + 0.35),
                            (float) (y - 0.20)
                    );
                }
            }
        }

        // =====================================
        // HIGH RESOLUTION PNG RENDERING
        // =====================================

        BufferedImage createExportImage() {

            if (routing == null) {

                throw new IllegalStateException(
                        "No routing design loaded"
                );
            }

            int imageWidth = 2400;

            int imageHeight = 1800;

            BufferedImage image = new BufferedImage(
                    imageWidth,
                    imageHeight,
                    BufferedImage.TYPE_INT_RGB
            );

            Graphics2D g = image.createGraphics();

            try {

                g.setRenderingHint(
                        RenderingHints.KEY_ANTIALIASING,
                        RenderingHints.VALUE_ANTIALIAS_ON
                );

                g.setColor(BG);

                g.fillRect(
                        0, 0,
                        imageWidth,
                        imageHeight
                );

                g.setColor(CYAN);

                g.setFont(
                        new Font(
                                Font.SANS_SERIF,
                                Font.BOLD,
                                42
                        )
                );

                g.drawString(
                        "SILICONROUTE V13",
                        65,
                        65
                );

                g.setColor(TEXT);

                g.setFont(
                        new Font(
                                Font.SANS_SERIF,
                                Font.PLAIN,
                                24
                        )
                );

                g.drawString(
                        "Multilayer routing | "
                                + routing.getModuleName(),
                        65,
                        110
                );

                g.setColor(MUTED);

                g.drawString(
                        "Nets: "
                                + routing.getNetlist().getNetCount()
                                + "  |  Wire length: "
                                + routing.getTotalWireLength()
                                + "  |  Vias: "
                                + routing.getGrid().getViaCount(),
                        65,
                        150
                );

                RoutingConfig config =
                        routing.getNetlist().getConfig();

                double exportScale = Math.min(
                        (imageWidth - 160.0)
                                / config.getGridWidth(),
                        (imageHeight - 310.0)
                                / config.getGridHeight()
                );

                double x = (
                        imageWidth
                                - config.getGridWidth() * exportScale
                ) / 2.0;

                double y = 190 + (
                        imageHeight - 310.0
                                - config.getGridHeight() * exportScale
                ) / 2.0;

                drawLayout(
                        g,
                        exportScale,
                        x,
                        y
                );

                g.setFont(
                        new Font(
                                Font.SANS_SERIF,
                                Font.BOLD,
                                23
                        )
                );

                g.setColor(LAYER_COLORS[0]);

                g.drawString("M1", 65, imageHeight - 65);

                g.setColor(LAYER_COLORS[1]);

                g.drawString("M2", 155, imageHeight - 65);

                g.setColor(AMBER);

                g.drawString("Vias", 245, imageHeight - 65);

                g.setColor(GREEN);

                g.drawString("Pins", 345, imageHeight - 65);

                g.setColor(TEXT);

                g.drawString(
                        "Validation: " + validation.getStatus(),
                        520,
                        imageHeight - 65
                );

                g.setColor(MUTED);

                g.setFont(
                        new Font(
                                Font.SANS_SERIF,
                                Font.PLAIN,
                                18
                        )
                );

                g.drawString(
                        "Abstract routing model | Manufacturing sign-off not performed",
                        65,
                        imageHeight - 25
                );

            } finally {

                g.dispose();
            }

            return image;
        }
    }

    // =========================================
    // PNG EXPORT
    // =========================================

    private void exportPNG() {

        if (routing == null || busy) {

            return;
        }

        try {

            Path directory = Path.of(
                    System.getProperty("user.home"),
                    "Documents",
                    "SiliconRoute_EDA",
                    "routing_images"
            );

            Files.createDirectories(directory);

            String timestamp =
                    LocalDateTime.now().format(
                            DateTimeFormatter.ofPattern(
                                    "yyyyMMdd_HHmmss_SSS"
                            )
                    );

            Path file = directory.resolve(
                    routing.getModuleName()
                            + "_routing_"
                            + timestamp
                            + ".png"
            );

            BufferedImage image =
                    canvas.createExportImage();

            boolean written = ImageIO.write(
                    image,
                    "png",
                    file.toFile()
            );

            if (!written) {

                throw new IllegalStateException(
                        "PNG encoder unavailable"
                );
            }

            statusLabel.setForeground(GREEN);

            statusLabel.setText(
                    "PNG exported: " + file.getFileName()
            );

            System.out.println(
                    "=========================================="
            );

            System.out.println(
                    "PNG EXPORT SUCCESSFUL"
            );

            System.out.println(
                    "Hardware: " + routing.getModuleName()
            );

            System.out.println(
                    "Resolution: "
                            + image.getWidth()
                            + " x "
                            + image.getHeight()
            );

            System.out.println(
                    "File: " + file.toAbsolutePath()
            );

            System.out.println(
                    "=========================================="
            );

            JOptionPane.showMessageDialog(
                    this,
                    "Routing image exported successfully!\n\n"
                            + file.toAbsolutePath(),
                    "PNG Export",
                    JOptionPane.INFORMATION_MESSAGE
            );

        } catch (Exception exception) {

            exception.printStackTrace();

            JOptionPane.showMessageDialog(
                    this,
                    exception.toString(),
                    "Export Error",
                    JOptionPane.ERROR_MESSAGE
            );
        }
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

                System.err.println(
                        "Using default Swing appearance"
                );
            }

            UIManager.put("Panel.background", PANEL);

            UIManager.put("Label.foreground", TEXT);

            UIManager.put("TabbedPane.background", PANEL);

            UIManager.put("TabbedPane.foreground", TEXT);

            UIManager.put(
                    "TabbedPane.selected",
                    new Color(30, 41, 59)
            );

            UIManager.put("ComboBox.background", PANEL);

            UIManager.put("ComboBox.foreground", TEXT);

            UIManager.put(
                    "ComboBox.selectionBackground",
                    new Color(22, 78, 99)
            );

            UIManager.put(
                    "ComboBox.selectionForeground",
                    Color.WHITE
            );

            RoutingVisualizer studio =
                    new RoutingVisualizer();

            studio.setVisible(true);
        });
    }

    // =========================================
    // MAIN METHOD
    // =========================================

    public static void main(String[] args) {

        System.out.println(
                "=========================================="
        );

        System.out.println(
                "SILICONROUTE V13 - ROUTING VISUALIZER"
        );

        System.out.println(
                "Development: Day 14 - Step 9"
        );

        System.out.println(
                "Launching interactive routing studio..."
        );

        System.out.println(
                "=========================================="
        );

        launch();
    }
}