package com.siliconroute.studio;

import java.awt.*;
import java.awt.image.BufferedImage;

import java.io.BufferedReader;

import java.nio.file.Files;
import java.nio.file.Path;

import java.util.Locale;

import javax.imageio.ImageIO;

import javax.swing.*;
import javax.swing.event.DocumentEvent;
import javax.swing.event.DocumentListener;
import javax.swing.table.DefaultTableModel;

import com.siliconroute.studio.StudioProjectCatalog.Artifact;
import com.siliconroute.studio.StudioProjectCatalog.ArtifactType;
import com.siliconroute.studio.StudioProjectCatalog.Catalog;
import com.siliconroute.studio.StudioProjectCatalog.DesignSummary;

import com.siliconroute.timing.TimingPowerVisualizer;

public final class SiliconRouteStudio {

    // ==========================================
    // STUDIO CONFIGURATION
    // ==========================================

    private static final int CANVAS_WIDTH = 1200;

    private static final int CANVAS_HEIGHT = 900;

    private static final int EXPORT_WIDTH = 2400;

    private static final int EXPORT_HEIGHT = 1800;

    private static final Color BACKGROUND =
            new Color(10, 18, 30);

    private static final Color PANEL =
            new Color(19, 32, 48);

    private static final Color BORDER =
            new Color(43, 62, 82);

    private static final Color WHITE =
            new Color(231, 239, 250);

    private static final Color MUTED =
            new Color(146, 166, 190);

    private static final Color BLUE =
            new Color(48, 190, 235);

    private static final Color GREEN =
            new Color(45, 212, 155);

    private static final Color PURPLE =
            new Color(183, 131, 250);

    private static final Color YELLOW =
            new Color(255, 204, 80);

    private static int passedTests = 0;

    // ==========================================
    // FORMATTING UTILITIES
    // ==========================================

    private static String format(
            double value
    ) {

        if (!Double.isFinite(value)) {

            return "N/A";
        }

        return String.format(
                Locale.US,
                "%.2f",
                value
        );
    }

    private static String format4(
            double value
    ) {

        if (!Double.isFinite(value)) {

            return "N/A";
        }

        return String.format(
                Locale.US,
                "%.4f",
                value
        );
    }

    private static JLabel label(
            String text,
            Color color
    ) {

        JLabel label = new JLabel(text);

        label.setForeground(color);

        return label;
    }

    // ==========================================
    // EXISTING DASHBOARD LOADER
    // ==========================================

    private static BufferedImage loadAluPreview(
            Catalog catalog
    ) throws Exception {

        Path file = catalog.root().resolve(

                "timing_power_visuals/"

                + "alu_timing_power_dashboard.png"
        );

        BufferedImage image =
                ImageIO.read(file.toFile());

        if (image == null) {

            throw new IllegalStateException(
                    "Existing ALU dashboard PNG is unreadable"
            );
        }

        return image;
    }

    // ==========================================
    // DRAWING UTILITIES
    // ==========================================

    private static void text(
            Graphics2D g,
            String value,
            int x,
            int y,
            int size,
            Color color,
            boolean bold
    ) {

        g.setColor(color);

        g.setFont(
                new Font(
                        "SansSerif",
                        bold
                                ? Font.BOLD
                                : Font.PLAIN,
                        size
                )
        );

        g.drawString(
                value,
                x,
                y
        );
    }

    private static void card(
            Graphics2D g,
            int x,
            int y,
            int width,
            int height
    ) {

        g.setColor(PANEL);

        g.fillRoundRect(
                x,
                y,
                width,
                height,
                16,
                16
        );

        g.setColor(BORDER);

        g.drawRoundRect(
                x,
                y,
                width,
                height,
                16,
                16
        );
    }

    private static void metric(
            Graphics2D g,
            int x,
            String name,
            String value,
            Color color
    ) {

        card(
                g,
                x,
                86,
                280,
                80
        );

        text(
                g,
                name,
                x + 15,
                111,
                13,
                MUTED,
                false
        );

        text(
                g,
                value,
                x + 15,
                147,
                26,
                color,
                true
        );
    }

    private static void drawImageFitted(
            Graphics2D g,
            BufferedImage image,
            int x,
            int y,
            int width,
            int height
    ) {

        double scale = Math.min(

                width / (double) image.getWidth(),

                height / (double) image.getHeight()
        );

        int imageWidth = (int) Math.round(

                image.getWidth() * scale
        );

        int imageHeight = (int) Math.round(

                image.getHeight() * scale
        );

        g.drawImage(
                image,

                x + (width - imageWidth) / 2,

                y + (height - imageHeight) / 2,

                imageWidth,

                imageHeight,

                null
        );
    }

    // ==========================================
    // ROUTING PROGRESSION CHART
    // ==========================================

    private static void routingChart(
            Graphics2D g,
            Catalog catalog
    ) {

        card(
                g,
                790,
                180,
                390,
                455
        );

        text(
                g,
                "ALU routing progression",
                805,
                209,
                18,
                WHITE,
                true
        );

        text(
                g,
                "Recorded historical results",
                805,
                232,
                12,
                MUTED,
                false
        );

        String[] versions = {

                "V13 - Initial routing",

                "V14 - Negotiated congestion",

                "V15 - Placement optimization",

                "V16 - Resource optimization",

                "V17 - Routing closure"
        };

        double[] percentages = {

                32.6531,

                46.1224,

                55.9184,

                74.2857,

                catalog.designs()
                        .get("alu_4bit")
                        .actualRoutingPercent()
        };

        Color[] colors = {

                BLUE,

                PURPLE,

                GREEN,

                BLUE,

                YELLOW
        };

        for (int index = 0;
                index < versions.length;
                index++) {

            int y = 264 + index * 61;

            text(
                    g,
                    versions[index],
                    805,
                    y,
                    12,
                    WHITE,
                    false
            );

            text(
                    g,
                    format(percentages[index]) + "%",
                    1095,
                    y,
                    13,
                    colors[index],
                    true
            );

            g.setColor(BACKGROUND);

            g.fillRoundRect(
                    805,
                    y + 10,
                    355,
                    13,
                    6,
                    6
            );

            int filled = (int) Math.round(
                    355 * percentages[index] / 100.0
            );

            g.setColor(colors[index]);

            g.fillRoundRect(
                    805,
                    y + 10,
                    filled,
                    13,
                    6,
                    6
            );
        }

        DesignSummary alu =
                catalog.designs()
                        .get("alu_4bit");

        text(
                g,
                alu.connectedSinks()
                        + " / "
                        + alu.totalSinks()
                        + " sinks connected",
                805,
                589,
                15,
                GREEN,
                true
        );

        text(
                g,
                "Routing completion: INCOMPLETE",
                805,
                615,
                12,
                YELLOW,
                false
        );
    }

    // ==========================================
    // SELECTED HARDWARE SUMMARY
    // ==========================================

    private static void selectedDesignPanel(
            Graphics2D g,
            DesignSummary design
    ) {

        card(
                g,
                20,
                650,
                575,
                210
        );

        text(
                g,
                "Selected hardware: " + design.module(),
                35,
                678,
                17,
                WHITE,
                true
        );

        text(
                g,
                "Physical gates",
                35,
                713,
                13,
                MUTED,
                false
        );

        text(
                g,
                String.valueOf(design.gates()),
                220,
                713,
                14,
                GREEN,
                true
        );

        text(
                g,
                "Electrical nets",
                35,
                741,
                13,
                MUTED,
                false
        );

        text(
                g,
                String.valueOf(design.nets()),
                220,
                741,
                14,
                WHITE,
                true
        );

        text(
                g,
                "Physical pins",
                35,
                769,
                13,
                MUTED,
                false
        );

        text(
                g,
                String.valueOf(design.pins()),
                220,
                769,
                14,
                WHITE,
                true
        );

        text(
                g,
                "Die area",
                305,
                713,
                13,
                MUTED,
                false
        );

        text(
                g,
                String.valueOf(design.dieArea()),
                470,
                713,
                14,
                PURPLE,
                true
        );

        text(
                g,
                "Estimated frequency",
                305,
                741,
                13,
                MUTED,
                false
        );

        text(
                g,
                format(
                        design.estimatedFrequencyGHz()
                ) + " GHz",
                470,
                741,
                14,
                BLUE,
                true
        );

        text(
                g,
                "Sink endpoints",
                305,
                769,
                13,
                MUTED,
                false
        );

        text(
                g,
                String.valueOf(
                        design.totalSinks()
                ),
                470,
                769,
                14,
                WHITE,
                true
        );

        text(
                g,
                "Actual routing: "
                        + design.routingStatus(),
                35,
                812,
                14,
                YELLOW,
                true
        );

        text(
                g,
                "Logical delay and power use abstract technology models.",
                35,
                838,
                12,
                MUTED,
                false
        );
    }

    // ==========================================
    // PROJECT INVENTORY PANEL
    // ==========================================

    private static void projectInventoryPanel(
            Graphics2D g,
            Catalog catalog
    ) {

        card(
                g,
                605,
                650,
                575,
                210
        );

        text(
                g,
                "Project inventory",
                620,
                678,
                17,
                WHITE,
                true
        );

        text(
                g,
                "Hardware designs",
                620,
                713,
                13,
                MUTED,
                false
        );

        text(
                g,
                String.valueOf(
                        catalog.designs().size()
                ),
                805,
                713,
                15,
                GREEN,
                true
        );

        text(
                g,
                "Combined gates",
                620,
                741,
                13,
                MUTED,
                false
        );

        text(
                g,
                String.valueOf(
                        catalog.totalGates()
                ),
                805,
                741,
                15,
                WHITE,
                true
        );

        text(
                g,
                "Combined nets",
                620,
                769,
                13,
                MUTED,
                false
        );

        text(
                g,
                String.valueOf(
                        catalog.totalNets()
                ),
                805,
                769,
                15,
                WHITE,
                true
        );

        text(
                g,
                "Text reports",
                905,
                713,
                13,
                MUTED,
                false
        );

        text(
                g,
                String.valueOf(
                        catalog.count(
                                ArtifactType.TEXT_REPORT
                        )
                ),
                1090,
                713,
                15,
                GREEN,
                true
        );

        text(
                g,
                "CSV reports",
                905,
                741,
                13,
                MUTED,
                false
        );

        text(
                g,
                String.valueOf(
                        catalog.count(
                                ArtifactType.CSV_REPORT
                        )
                ),
                1090,
                741,
                15,
                BLUE,
                true
        );

        text(
                g,
                "PNG images",
                905,
                769,
                13,
                MUTED,
                false
        );

        text(
                g,
                String.valueOf(
                        catalog.count(
                                ArtifactType.PNG_VISUALIZATION
                        )
                ),
                1090,
                769,
                15,
                PURPLE,
                true
        );

        text(
                g,
                "Total discovered artifacts: "
                        + catalog.artifacts().size(),
                620,
                812,
                14,
                GREEN,
                true
        );

        text(
                g,
                "Previous reports and dashboards are preserved.",
                620,
                838,
                12,
                MUTED,
                false
        );
    }

    // ==========================================
    // MAIN OVERVIEW RENDERER
    // ==========================================

    private static void renderOverview(
            Graphics2D g,
            Catalog catalog,
            DesignSummary design,
            BufferedImage aluPreview
    ) {

        g.setRenderingHint(
                RenderingHints.KEY_ANTIALIASING,
                RenderingHints.VALUE_ANTIALIAS_ON
        );

        g.setRenderingHint(
                RenderingHints.KEY_TEXT_ANTIALIASING,
                RenderingHints.VALUE_TEXT_ANTIALIAS_ON
        );

        g.setRenderingHint(
                RenderingHints.KEY_INTERPOLATION,
                RenderingHints.VALUE_INTERPOLATION_BICUBIC
        );

        g.setColor(BACKGROUND);

        g.fillRect(
                0,
                0,
                CANVAS_WIDTH,
                CANVAS_HEIGHT
        );

        text(
                g,
                "SiliconRoute V19",
                20,
                36,
                29,
                WHITE,
                true
        );

        text(
                g,
                "Unified VLSI physical design and analysis studio",
                20,
                63,
                15,
                MUTED,
                false
        );

        text(
                g,
                "Selected design: " + design.module(),
                850,
                36,
                15,
                BLUE,
                true
        );

        text(
                g,
                "Academic EDA prototype",
                850,
                62,
                13,
                MUTED,
                false
        );

        metric(
                g,
                20,
                "Modeled critical delay",
                format(
                        design.logicalDelayPs()
                ) + " ps",
                BLUE
        );

        metric(
                g,
                310,
                "Modeled logical power",
                format(
                        design.logicalPowerUw()
                ) + " uW",
                GREEN
        );

        metric(
                g,
                600,
                "Total cell area",
                String.valueOf(design.cellArea()),
                PURPLE
        );

        metric(
                g,
                890,
                "Die utilization",
                format(
                        design.utilizationPercent()
                ) + "%",
                YELLOW
        );

        // Existing ALU visualization reference.

        card(
                g,
                20,
                180,
                750,
                455
        );

        text(
                g,
                "ALU physical design reference",
                35,
                209,
                18,
                WHITE,
                true
        );

        text(
                g,
                "Saved V18 timing and power dashboard",
                35,
                232,
                13,
                MUTED,
                false
        );

        drawImageFitted(
                g,
                aluPreview,
                35,
                246,
                720,
                355
        );

        text(
                g,
                "Open Timing & Power for interactive analysis.",
                35,
                620,
                12,
                BLUE,
                false
        );

        routingChart(
                g,
                catalog
        );

        selectedDesignPanel(
                g,
                design
        );

        projectInventoryPanel(
                g,
                catalog
        );

        text(
                g,
                "Abstract layout and technology models | Routing incomplete | Manufacturing sign-off not performed",
                20,
                885,
                12,
                MUTED,
                false
        );
    }

    // ==========================================
    // HIGH-RESOLUTION EXPORT
    // ==========================================

    public static Path exportOverview(
            Catalog catalog,
            String module,
            BufferedImage preview,
            Path destination
    ) throws Exception {

        DesignSummary design =
                catalog.designs().get(module);

        if (design == null) {

            throw new IllegalArgumentException(
                    "Unknown hardware design: "
                    + module
            );
        }

        Files.createDirectories(
                destination.toAbsolutePath()
                        .getParent()
        );

        BufferedImage image = new BufferedImage(
                EXPORT_WIDTH,
                EXPORT_HEIGHT,
                BufferedImage.TYPE_INT_RGB
        );

        Graphics2D g =
                image.createGraphics();

        try {

            g.scale(

                    EXPORT_WIDTH
                            / (double) CANVAS_WIDTH,

                    EXPORT_HEIGHT
                            / (double) CANVAS_HEIGHT
            );

            renderOverview(
                    g,
                    catalog,
                    design,
                    preview
            );

        } finally {

            g.dispose();
        }

        boolean successful =
                ImageIO.write(
                        image,
                        "png",
                        destination.toFile()
                );

        if (!successful) {

            throw new IllegalStateException(
                    "PNG export failed"
            );
        }

        return destination;
    }

    public static Path exportDefault(
            Catalog catalog
    ) throws Exception {

        return exportOverview(

                catalog,

                "alu_4bit",

                loadAluPreview(catalog),

                catalog.root().resolve(

                        "studio_visuals/"

                        + "siliconroute_v19_studio_overview.png"
                )
        );
    }

    // ==========================================
    // INTERACTIVE OVERVIEW CANVAS
    // ==========================================

    private static final class OverviewCanvas
            extends JPanel {

        private static final long serialVersionUID = 1L;

        private final Catalog catalog;

        private final BufferedImage preview;

        private String module = "alu_4bit";

        OverviewCanvas(
                Catalog catalog,
                BufferedImage preview
        ) {

            this.catalog = catalog;

            this.preview = preview;

            setBackground(BACKGROUND);

            setPreferredSize(
                    new Dimension(1200, 900)
            );
        }

        void selectDesign(
                String module
        ) {

            this.module = module;

            repaint();
        }

        @Override
        protected void paintComponent(
                Graphics graphics
        ) {

            super.paintComponent(graphics);

            Graphics2D g =
                    (Graphics2D) graphics.create();

            try {

                double canvasWidth =
                        SiliconRouteStudio.CANVAS_WIDTH;

                double canvasHeight =
                        SiliconRouteStudio.CANVAS_HEIGHT;

                double scale = Math.min(

                        getWidth() / canvasWidth,

                        getHeight() / canvasHeight
                );

                g.translate(

                        (
                                getWidth()
                                - canvasWidth * scale
                        ) / 2.0,

                        (
                                getHeight()
                                - canvasHeight * scale
                        ) / 2.0
                );

                g.scale(
                        scale,
                        scale
                );

                renderOverview(
                        g,
                        catalog,
                        catalog.designs().get(module),
                        preview
                );

            } finally {

                g.dispose();
            }
        }
    }

    // ==========================================
    // DESIGN COMPARISON TABLE
    // ==========================================

    private static JScrollPane designTable(
            Catalog catalog
    ) {

        DefaultTableModel model =
                new DefaultTableModel(

                        new String[] {

                                "Hardware design",

                                "Gates",

                                "Nets",

                                "Pins",

                                "Cell area",

                                "Die utilization %",

                                "Logical delay ps",

                                "Logical power uW",

                                "Estimated GHz",

                                "Actual routing %",

                                "Routing status"
                        },

                        0
                ) {

                    private static final long
                            serialVersionUID = 1L;

                    @Override
                    public boolean isCellEditable(
                            int row,
                            int column
                    ) {

                        return false;
                    }
                };

        for (DesignSummary design :
                catalog.designs().values()) {

            model.addRow(

                    new Object[] {

                            design.module(),

                            design.gates(),

                            design.nets(),

                            design.pins(),

                            design.cellArea(),

                            format(
                                    design.utilizationPercent()
                            ),

                            format(
                                    design.logicalDelayPs()
                            ),

                            format(
                                    design.logicalPowerUw()
                            ),

                            format(
                                    design.estimatedFrequencyGHz()
                            ),

                            format4(
                                    design.actualRoutingPercent()
                            ),

                            design.routingStatus()
                    }
            );
        }

        JTable table =
                new JTable(model);

        table.setRowHeight(34);

        table.setAutoCreateRowSorter(true);

        table.setAutoResizeMode(
                JTable.AUTO_RESIZE_OFF
        );

        table.setFillsViewportHeight(true);

        table.setBackground(PANEL);

        table.setForeground(WHITE);

        table.setGridColor(BORDER);

        table.setSelectionBackground(
                new Color(40, 75, 100)
        );

        table.setSelectionForeground(WHITE);

        for (int index = 0;
                index < table.getColumnCount();
                index++) {

            table.getColumnModel()
                    .getColumn(index)
                    .setPreferredWidth(
                            index == 0
                                    ? 210
                                    : 145
                    );
        }

        JScrollPane scroll =
                new JScrollPane(table);

        scroll.getViewport()
                .setBackground(PANEL);

        return scroll;
    }

    // ==========================================
    // DESKTOP FILE AND FOLDER OPENING
    // ==========================================

    private static void openPath(
            Component parent,
            Path path
    ) {

        try {

            if (!Files.exists(path)) {

                throw new IllegalStateException(
                        "File or folder not found"
                );
            }

            if (!Desktop.isDesktopSupported()
                    || !Desktop.getDesktop()
                            .isSupported(
                                    Desktop.Action.OPEN
                            )) {

                throw new IllegalStateException(
                        "Desktop file opening is unavailable"
                );
            }

            Desktop.getDesktop().open(
                    path.toFile()
            );

        } catch (Exception exception) {

            JOptionPane.showMessageDialog(

                    parent,

                    exception.getMessage()
                            + "\n"
                            + path,

                    "Unable to open file",

                    JOptionPane.ERROR_MESSAGE
            );
        }
    }

    // ==========================================
    // SEARCHABLE REPORT EXPLORER
    // ==========================================

    private static final class ReportExplorer
            extends JPanel {

        private static final long serialVersionUID = 1L;

        private static final int MAX_PREVIEW_CHARS =
                80000;

        private final Catalog catalog;

        private final JTextField search =
                new JTextField(22);

        private final JComboBox<String> filter =
                new JComboBox<>(
                        new String[] {

                                "All files",

                                "YOSYS_NETLIST",

                                "TEXT_REPORT",

                                "CSV_REPORT",

                                "PNG_VISUALIZATION"
                        }
                );

        private final DefaultListModel<Artifact>
                listModel =
                        new DefaultListModel<>();

        private final JList<Artifact> files =
                new JList<>(listModel);

        private final JScrollPane preview =
                new JScrollPane();

        private final JLabel status =
                label("Select an artifact", MUTED);

        ReportExplorer(
                Catalog catalog
        ) {

            this.catalog = catalog;

            setLayout(
                    new BorderLayout(
                            8,
                            8
                    )
            );

            setBackground(BACKGROUND);

            // Search and filter controls.

            JPanel toolbar = new JPanel(
                    new FlowLayout(
                            FlowLayout.LEFT
                    )
            );

            toolbar.setBackground(PANEL);

            toolbar.add(
                    label("Search reports:", WHITE)
            );

            toolbar.add(search);

            toolbar.add(filter);

            JButton openButton =
                    new JButton("Open selected file");

            toolbar.add(openButton);

            // File list styling.

            files.setBackground(PANEL);

            files.setForeground(WHITE);

            files.setSelectionMode(
                    ListSelectionModel.SINGLE_SELECTION
            );

            files.setFixedCellHeight(30);

            files.setCellRenderer(
                    new DefaultListCellRenderer() {

                        private static final long
                                serialVersionUID = 1L;

                        @Override
                        public Component getListCellRendererComponent(

                                JList<?> list,

                                Object value,

                                int index,

                                boolean selected,

                                boolean focus
                        ) {

                            JLabel component =
                                    (JLabel) super
                                            .getListCellRendererComponent(
                                                    list,
                                                    value,
                                                    index,
                                                    selected,
                                                    focus
                                            );

                            if (value instanceof Artifact artifact) {

                                component.setText(

                                        artifact.name()

                                        + "  |  "

                                        + artifact.group()
                                );
                            }

                            component.setBackground(
                                    selected
                                            ? new Color(
                                                    40,
                                                    75,
                                                    100
                                            )
                                            : PANEL
                            );

                            component.setForeground(
                                    WHITE
                            );

                            return component;
                        }
                    }
            );

            JScrollPane fileScroll =
                    new JScrollPane(files);

            preview.getViewport()
                    .setBackground(BACKGROUND);

            JSplitPane split = new JSplitPane(

                    JSplitPane.HORIZONTAL_SPLIT,

                    fileScroll,

                    preview
            );

            split.setResizeWeight(0.35);

            split.setDividerLocation(380);

            // Search listeners.

            search.getDocument()
                    .addDocumentListener(
                            new DocumentListener() {

                                @Override
                                public void insertUpdate(
                                        DocumentEvent event
                                ) {

                                    refresh();
                                }

                                @Override
                                public void removeUpdate(
                                        DocumentEvent event
                                ) {

                                    refresh();
                                }

                                @Override
                                public void changedUpdate(
                                        DocumentEvent event
                                ) {

                                    refresh();
                                }
                            }
                    );

            filter.addActionListener(
                    event -> refresh()
            );

            files.addListSelectionListener(
                    event -> {

                        if (!event.getValueIsAdjusting()) {

                            showSelected();
                        }
                    }
            );

            openButton.addActionListener(
                    event -> {

                        Artifact artifact =
                                files.getSelectedValue();

                        if (artifact != null) {

                            openPath(
                                    this,
                                    artifact.resolve(
                                            catalog.root()
                                    )
                            );

                        } else {

                            JOptionPane.showMessageDialog(
                                    this,
                                    "Select a report or image first."
                            );
                        }
                    }
            );

            status.setBorder(
                    BorderFactory.createEmptyBorder(
                            8, 10, 8, 10
                    )
            );

            add(
                    toolbar,
                    BorderLayout.NORTH
            );

            add(
                    split,
                    BorderLayout.CENTER
            );

            add(
                    status,
                    BorderLayout.SOUTH
            );

            refresh();
        }

        // ======================================
        // REPORT FILTERING
        // ======================================

        private void refresh() {

            String query = search.getText()

                    .trim()

                    .toLowerCase(Locale.US);

            String selectedType =
                    String.valueOf(
                            filter.getSelectedItem()
                    );

            listModel.clear();

            for (Artifact artifact :
                    catalog.artifacts()) {

                boolean matchesType =
                        selectedType.equals("All files")

                        || artifact.type()
                                .name()
                                .equals(selectedType);

                boolean matchesQuery =
                        artifact.relativePath()
                                .toString()
                                .toLowerCase(Locale.US)
                                .contains(query);

                if (matchesType && matchesQuery) {

                    listModel.addElement(
                            artifact
                    );
                }
            }

            status.setText(

                    listModel.size()

                    + " matching project artifacts"
            );

            JLabel empty = label(
                    "Select a report or visualization to preview",
                    MUTED
            );

            empty.setHorizontalAlignment(
                    SwingConstants.CENTER
            );

            preview.setViewportView(empty);
        }

        // ======================================
        // HISTORICAL DASHBOARD QUICK SELECTION
        // ======================================

        boolean selectArtifact(
                String relativePath
        ) {

            search.setText("");

            filter.setSelectedItem(
                    "All files"
            );

            refresh();

            Path requested =
                    Path.of(relativePath)
                            .normalize();

            for (int index = 0;
                    index < listModel.size();
                    index++) {

                Artifact artifact =
                        listModel.get(index);

                if (artifact.relativePath()
                        .equals(requested)) {

                    files.setSelectedIndex(index);

                    files.ensureIndexIsVisible(index);

                    return true;
                }
            }

            return false;
        }

        // ======================================
        // TEXT PREVIEW WITH SIZE LIMIT
        // ======================================

        private String readPreview(
                Path path
        ) throws Exception {

            StringBuilder content =
                    new StringBuilder();

            try (BufferedReader reader =
                    Files.newBufferedReader(path)) {

                char[] buffer =
                        new char[4096];

                int remaining =
                        MAX_PREVIEW_CHARS + 1;

                while (remaining > 0) {

                    int length =
                            reader.read(

                                    buffer,

                                    0,

                                    Math.min(
                                            buffer.length,
                                            remaining
                                    )
                            );

                    if (length == -1) {

                        break;
                    }

                    content.append(
                            buffer,
                            0,
                            length
                    );

                    remaining -= length;
                }
            }

            if (content.length()
                    > MAX_PREVIEW_CHARS) {

                content.setLength(
                        MAX_PREVIEW_CHARS
                );

                content.append(

                        "\n\n--- Preview truncated. "

                        + "Use Open selected file for the full report. ---"
                );
            }

            return content.toString();
        }

        // ======================================
        // TEXT AND PNG PREVIEW
        // ======================================

        private void showSelected() {

            Artifact artifact =
                    files.getSelectedValue();

            if (artifact == null) {

                return;
            }

            Path path =
                    artifact.resolve(
                            catalog.root()
                    );

            try {

                if (artifact.type()
                        == ArtifactType.PNG_VISUALIZATION) {

                    BufferedImage image =
                            ImageIO.read(
                                    path.toFile()
                            );

                    if (image == null) {

                        throw new IllegalStateException(
                                "Unable to read PNG"
                        );
                    }

                    double scale = Math.min(

                            950.0 / image.getWidth(),

                            700.0 / image.getHeight()
                    );

                    scale = Math.min(
                            scale,
                            1.0
                    );

                    Image scaled =
                            image.getScaledInstance(

                                    Math.max(
                                            1,
                                            (int) (
                                                    image.getWidth()
                                                    * scale
                                            )
                                    ),

                                    Math.max(
                                            1,
                                            (int) (
                                                    image.getHeight()
                                                    * scale
                                            )
                                    ),

                                    Image.SCALE_SMOOTH
                            );

                    JLabel imageLabel =
                            new JLabel(
                                    new ImageIcon(scaled)
                            );

                    imageLabel.setHorizontalAlignment(
                            SwingConstants.CENTER
                    );

                    preview.setViewportView(
                            imageLabel
                    );

                } else {

                    JTextArea area =
                            new JTextArea(
                                    readPreview(path)
                            );

                    area.setEditable(false);

                    area.setBackground(
                            BACKGROUND
                    );

                    area.setForeground(WHITE);

                    area.setFont(
                            new Font(
                                    "Monospaced",
                                    Font.PLAIN,
                                    12
                            )
                    );

                    area.setCaretPosition(0);

                    preview.setViewportView(area);
                }

                status.setText(

                        artifact.relativePath()

                        + "  |  "

                        + format(
                                artifact.kilobytes()
                        )

                        + " KB"
                );

            } catch (Exception exception) {

                preview.setViewportView(
                        label(
                                "Preview failed: "
                                + exception.getMessage(),
                                YELLOW
                        )
                );
            }
        }
    }


    // ==========================================
    // V13 AND V16 HISTORICAL BENCHMARK DASHBOARDS
    // ==========================================
    // These snapshots reproduce recorded ALU benchmark metrics.
    // They do not reconstruct physical geometry or execute routing.
    private static final int HISTORICAL_TOTAL_SINKS = 245;

    private static void historicalBar(
            Graphics2D g, String name, int connected,
            int y, Color color
    ) {
        double percent = 100.0 * connected / HISTORICAL_TOTAL_SINKS;
        text(g, name, 40, y, 18, WHITE, true);
        text(g, connected + " / " + HISTORICAL_TOTAL_SINKS
                + "   |   " + format4(percent) + "%",
                850, y, 17, color, true);
        g.setColor(BACKGROUND);
        g.fillRoundRect(40, y + 16, 1120, 24, 12, 12);
        g.setColor(color);
        g.fillRoundRect(40, y + 16,
                (int) Math.round(1120 * percent / 100.0),
                24, 12, 12);
    }

    private static void historicalDetail(
            Graphics2D g, int x, int y,
            String name, String value, Color color
    ) {
        text(g, name, x, y, 15, MUTED, false);
        text(g, value, x, y + 29, 21, color, true);
    }

    private static void renderHistoricalDashboard(
            Graphics2D g, int version
    ) {
        boolean v13 = version == 13;
        if (!v13 && version != 16) {
            throw new IllegalArgumentException("Unknown historical version: " + version);
        }

        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING,
                RenderingHints.VALUE_ANTIALIAS_ON);
        g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING,
                RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
        g.setColor(BACKGROUND);
        g.fillRect(0, 0, CANVAS_WIDTH, CANVAS_HEIGHT);

        text(g, "SiliconRoute V" + version, 20, 38, 29, WHITE, true);
        text(g, v13 ? "Initial multilayer routing benchmark"
                : "Access-aware routing and resource optimization",
                20, 63, 15, MUTED, false);
        text(g, "alu_4bit | Historical ALU snapshot",
                785, 37, 15, BLUE, true);
        text(g, "Recorded results, not a live rerun",
                785, 61, 13, MUTED, false);

        int connected = v13 ? 80 : 182;
        metric(g, 20, v13 ? "Two-layer baseline connectivity"
                : "Final resource-optimized connectivity",
                format4(100.0 * connected / HISTORICAL_TOTAL_SINKS) + "%",
                GREEN);
        metric(g, 310, "Connected sinks",
                connected + " / " + HISTORICAL_TOTAL_SINKS, BLUE);
        metric(g, 600, "Disconnected sinks",
                String.valueOf(HISTORICAL_TOTAL_SINKS - connected), YELLOW);
        metric(g, 890, v13 ? "Baseline metal layers" : "Fully routed nets",
                v13 ? "2" : "86 / 130", PURPLE);

        card(g, 20, 180, 1160, 355);
        text(g, v13 ? "Two-layer and four-layer baseline comparison"
                : "Connectivity recovery progression",
                40, 215, 21, WHITE, true);

        if (v13) {
            historicalBar(g, "Original V13 - two metal layers", 80, 268, BLUE);
            historicalBar(g, "V13 - four metal layers", 98, 352, GREEN);
            text(g, "18 more connected sinks | +7.3469 percentage points",
                    40, 461, 19, GREEN, true);
            text(g, "The headline metrics describe the original two-layer baseline.",
                    40, 497, 15, MUTED, false);
        } else {
            historicalBar(g, "V15 joint optimization reference", 137, 256, PURPLE);
            historicalBar(g, "V16 access-aware routing", 147, 328, BLUE);
            historicalBar(g, "V16 protected recovery", 181, 400, GREEN);
            historicalBar(g, "V16 final resource optimization", 182, 472, GREEN);
        }

        card(g, 20, 550, 565, 285);
        card(g, 600, 550, 580, 285);
        text(g, "Hardware and routing metrics", 40, 584, 20, WHITE, true);
        text(g, v13 ? "Benchmark comparison" : "Recovery and validation",
                620, 584, 20, WHITE, true);

        if (v13) {
            historicalDetail(g, 40, 620, "Physical gates", "119", BLUE);
            historicalDetail(g, 310, 620, "Electrical nets", "130", PURPLE);
            historicalDetail(g, 40, 706, "Required sink endpoints", "245", WHITE);
            historicalDetail(g, 310, 706, "Four-layer connectivity", "40.0000%", GREEN);
            historicalDetail(g, 620, 620, "Two-layer disconnected sinks", "165", YELLOW);
            historicalDetail(g, 900, 620, "Four-layer disconnected sinks", "147", YELLOW);
            text(g, "Static historical benchmark; no route geometry displayed.",
                    620, 766, 14, MUTED, false);
            text(g, "Source: V15 reference comparison and V13 development report.",
                    40, 807, 13, MUTED, false);
        } else {
            historicalDetail(g, 40, 620, "Complete nets", "86 / 130", GREEN);
            historicalDetail(g, 310, 620, "Open nets", "44", YELLOW);
            historicalDetail(g, 40, 706, "Wire length (abstract)", "4333", BLUE);
            historicalDetail(g, 310, 706, "Vias", "638", PURPLE);
            historicalDetail(g, 620, 620, "Accepted transactions", "25 / 240", GREEN);
            historicalDetail(g, 900, 620, "Optimization rounds", "10", BLUE);
            historicalDetail(g, 620, 706, "Reported shorts / integrity errors", "0 / 0", GREEN);
            historicalDetail(g, 900, 706, "Recovered vs V16 access", "+35 sinks", GREEN);
            text(g, "Source: V16 resource optimizer summary and convergence report.",
                    40, 807, 13, MUTED, false);
        }

        text(g, "Historical summary only | Routing incomplete | Abstract routing graph | Manufacturing sign-off not performed",
                20, 875, 14, YELLOW, false);
    }

    private static BufferedImage historicalDashboardImage(int version) {
        BufferedImage image = new BufferedImage(
                EXPORT_WIDTH, EXPORT_HEIGHT, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = image.createGraphics();
        try {
            g.scale(EXPORT_WIDTH / (double) CANVAS_WIDTH,
                    EXPORT_HEIGHT / (double) CANVAS_HEIGHT);
            renderHistoricalDashboard(g, version);
        } finally {
            g.dispose();
        }
        return image;
    }

    private static JPanel historicalDashboardPanel(
            Catalog catalog, int version, Runnable openReport
    ) {
        JPanel panel = new JPanel(new BorderLayout());
        panel.setBackground(BACKGROUND);

        JPanel controls = new JPanel(new FlowLayout(FlowLayout.LEFT));
        controls.setBackground(PANEL);

        JButton report = new JButton("View source report");
        report.addActionListener(event -> openReport.run());
        controls.add(report);

        JButton export = new JButton("Export PNG");
        controls.add(export);
        controls.add(label("2400 x 1800 | Historical ALU results", MUTED));

        export.addActionListener(event -> {
            try {
                Path destination = catalog.root().resolve(
                        "studio_visuals/siliconroute_v" + version
                        + "_historical_dashboard.png");
                if (Files.exists(destination)
                        && JOptionPane.showConfirmDialog(panel,
                        "Replace the previously generated historical PNG?\n"
                                + destination,
                        "Confirm PNG export", JOptionPane.YES_NO_OPTION)
                                != JOptionPane.YES_OPTION) {
                    return;
                }
                Files.createDirectories(destination.toAbsolutePath().getParent());
                if (!ImageIO.write(historicalDashboardImage(version),
                        "png", destination.toFile())) {
                    throw new IllegalStateException("PNG export failed");
                }
                JOptionPane.showMessageDialog(panel,
                        "Historical dashboard exported (2400 x 1800).\n"
                                + destination);
            } catch (Exception exception) {
                JOptionPane.showMessageDialog(panel, exception.getMessage(),
                        "Export failed", JOptionPane.ERROR_MESSAGE);
            }
        });

        JPanel canvas = new JPanel() {
            private static final long serialVersionUID = 1L;
            @Override
            protected void paintComponent(Graphics graphics) {
                super.paintComponent(graphics);
                Graphics2D g = (Graphics2D) graphics.create();
                try {
                    double scale = Math.min(getWidth() / (double) CANVAS_WIDTH,
                            getHeight() / (double) CANVAS_HEIGHT);
                    g.translate((getWidth() - CANVAS_WIDTH * scale) / 2.0,
                            (getHeight() - CANVAS_HEIGHT * scale) / 2.0);
                    g.scale(scale, scale);
                    renderHistoricalDashboard(g, version);
                } finally {
                    g.dispose();
                }
            }
        };
        canvas.setBackground(BACKGROUND);
        canvas.setPreferredSize(new Dimension(CANVAS_WIDTH, CANVAS_HEIGHT));
        panel.add(controls, BorderLayout.NORTH);
        panel.add(canvas, BorderLayout.CENTER);
        return panel;
    }

    private static void selectHistoricalArtifact(
            JFrame frame, JTabbedPane tabs, ReportExplorer explorer,
            String path, String description
    ) {
        tabs.setSelectedComponent(explorer);
        if (!explorer.selectArtifact(path)) {
            JOptionPane.showMessageDialog(frame,
                    description + " was not found in the loaded catalog.\n"
                            + path,
                    "Project artifact unavailable", JOptionPane.WARNING_MESSAGE);
        }
    }

    // ==========================================
    // MAIN UNIFIED EDA STUDIO WINDOW
    // ==========================================

    public static void showWindow(
            Catalog catalog,
            BufferedImage aluPreview
    ) {

        JFrame frame = new JFrame(

                "SiliconRoute V19 - Unified EDA Studio"
        );

        frame.setDefaultCloseOperation(
                JFrame.DISPOSE_ON_CLOSE
        );

        JComboBox<String> designSelect =
                new JComboBox<>(
                        catalog.designs()
                                .keySet()
                                .toArray(String[]::new)
                );

        designSelect.setSelectedItem(
                "alu_4bit"
        );

        JButton timingButton =
                new JButton(
                        "Timing & Power"
                );

        JButton exportButton =
                new JButton(
                        "Export Overview PNG"
                );

        JButton folderButton =
                new JButton(
                        "Project Folder"
                );

        JButton v13Button = new JButton("V13 Baseline Dashboard");

        JButton v14Button = new JButton("V14 Congestion Dashboard");

        JButton v16Button = new JButton("V16 Resource Dashboard");

        JButton v15Button =
                new JButton(
                        "V15 Placement Dashboard"
                );

        JButton v17Button =
                new JButton(
                        "V17 Routing Dashboard"
                );

        JButton v18Button =
                new JButton(
                        "V18 Timing Dashboard"
                );

        JLabel status = label(

                "Academic release | Actual ALU routing incomplete",

                YELLOW
        );

        // Separate dashboard rows keep historical shortcut buttons visible.

        JPanel rowOne = new JPanel(
                new FlowLayout(
                        FlowLayout.LEFT,
                        10,
                        6
                )
        );

        rowOne.setBackground(PANEL);

        rowOne.add(
                label("Hardware:", WHITE)
        );

        rowOne.add(designSelect);

        rowOne.add(timingButton);

        rowOne.add(exportButton);

        rowOne.add(folderButton);

        JPanel rowTwo = new JPanel(new GridLayout(1, 3, 8, 0));
        rowTwo.setBackground(PANEL);
        rowTwo.setBorder(BorderFactory.createEmptyBorder(3, 10, 3, 10));
        rowTwo.add(v13Button);
        rowTwo.add(v14Button);
        rowTwo.add(v15Button);

        JPanel rowThree = new JPanel(new GridLayout(1, 3, 8, 0));
        rowThree.setBackground(PANEL);
        rowThree.setBorder(BorderFactory.createEmptyBorder(3, 10, 3, 10));
        rowThree.add(v16Button);
        rowThree.add(v17Button);
        rowThree.add(v18Button);

        JPanel buttonRows = new JPanel(new GridLayout(3, 1));
        buttonRows.add(rowOne);
        buttonRows.add(rowTwo);
        buttonRows.add(rowThree);

        JPanel toolbar = new JPanel(new BorderLayout());
        toolbar.setBackground(PANEL);
        toolbar.add(buttonRows, BorderLayout.CENTER);
        status.setBorder(BorderFactory.createEmptyBorder(3, 10, 5, 10));
        toolbar.add(status, BorderLayout.SOUTH);

        // Main view and report explorer.

        OverviewCanvas overview =
                new OverviewCanvas(
                        catalog,
                        aluPreview
                );

        ReportExplorer explorer =
                new ReportExplorer(catalog);

        JTabbedPane tabs =
                new JTabbedPane();

        tabs.addTab(
                "Studio Overview",
                overview
        );

        tabs.addTab(
                "Hardware Comparison",
                designTable(catalog)
        );

        tabs.addTab(
                "Project Reports & Visualizations",
                explorer
        );

        JTextArea summary = new JTextArea(
                StudioProjectCatalog.createSummary(
                        catalog
                )
        );

        summary.setEditable(false);

        summary.setFont(
                new Font(
                        "Monospaced",
                        Font.PLAIN,
                        14
                )
        );

        summary.setBackground(BACKGROUND);

        summary.setForeground(WHITE);

        summary.setCaretPosition(0);

        tabs.addTab(
                "Project Summary",
                new JScrollPane(summary)
        );

        // Append historical tabs so the original four tab indices stay unchanged.
        JPanel v13Dashboard = historicalDashboardPanel(catalog, 13,
                () -> selectHistoricalArtifact(frame, tabs, explorer,
                        "benchmark_reports/SiliconRoute_V13_development_report.txt",
                        "V13 development report"));
        JPanel v16Dashboard = historicalDashboardPanel(catalog, 16,
                () -> selectHistoricalArtifact(frame, tabs, explorer,
                        "resource_optimization_reports/alu_resource_convergence.csv",
                        "V16 resource convergence report"));

        tabs.addTab("V13 Baseline", v13Dashboard);
        tabs.addTab("V16 Resources", v16Dashboard);

        v13Button.addActionListener(event -> tabs.setSelectedComponent(v13Dashboard));
        v14Button.addActionListener(event ->
                selectHistoricalArtifact(frame, tabs, explorer,
                        "optimization_visuals/alu_optimization_dashboard.png",
                        "V14 dashboard PNG"));
        v16Button.addActionListener(event -> tabs.setSelectedComponent(v16Dashboard));

        // ======================================
        // DESIGN SELECTION
        // ======================================

        designSelect.addActionListener(
                event -> {

                    String module = (String)
                            designSelect.getSelectedItem();

                    if (module != null) {

                        overview.selectDesign(module);

                        tabs.setSelectedIndex(0);
                    }
                }
        );

        // ======================================
        // LAUNCH EXISTING V18 INTERACTIVE ENGINE
        // ======================================

        timingButton.addActionListener(
                event -> TimingPowerVisualizer.showWindow(
                        catalog.timingData()
                )
        );

        // ======================================
        // OPEN PROJECT FOLDER
        // ======================================

        folderButton.addActionListener(
                event -> openPath(
                        frame,
                        catalog.root()
                )
        );

        // ======================================
        // HISTORICAL VISUALIZATION GALLERY
        // ======================================

        v15Button.addActionListener(
                event -> {

                    tabs.setSelectedIndex(2);

                    boolean found = explorer.selectArtifact(

                            "placement_optimization_visuals/"

                            + "alu_placement_optimization_dashboard.png"
                    );

                    if (!found) {

                        JOptionPane.showMessageDialog(

                                frame,

                                "V15 dashboard PNG was not found."
                        );
                    }
                }
        );

        v17Button.addActionListener(
                event -> {

                    tabs.setSelectedIndex(2);

                    boolean found = explorer.selectArtifact(

                            "closure_visuals/"

                            + "alu_routing_closure_dashboard.png"
                    );

                    if (!found) {

                        JOptionPane.showMessageDialog(

                                frame,

                                "V17 dashboard PNG was not found."
                        );
                    }
                }
        );

        v18Button.addActionListener(
                event -> {

                    tabs.setSelectedIndex(2);

                    selectHistoricalArtifact(frame, tabs, explorer,
                            "timing_power_visuals/alu_timing_power_dashboard.png",
                            "V18 dashboard PNG");
                }
        );

        // ======================================
        // EXPORT CURRENT STUDIO OVERVIEW
        // ======================================

        exportButton.addActionListener(
                event -> {

                    try {

                        String module = String.valueOf(
                                designSelect.getSelectedItem()
                        );

                        Path destination =
                                catalog.root().resolve(

                                        "studio_visuals/"

                                        + "siliconroute_v19_"

                                        + module

                                        + "_overview.png"
                                );

                        exportOverview(

                                catalog,

                                module,

                                aluPreview,

                                destination
                        );

                        status.setText(
                                "PNG export successful"
                        );

                        status.setForeground(GREEN);

                        System.out.println(

                                "EXPORTED: "

                                + destination
                        );

                        JOptionPane.showMessageDialog(

                                frame,

                                "Studio overview exported successfully."

                                + "\nResolution: 2400 x 1800"

                                + "\n\n"

                                + destination,

                                "PNG Export",

                                JOptionPane.INFORMATION_MESSAGE
                        );

                    } catch (Exception exception) {

                        JOptionPane.showMessageDialog(

                                frame,

                                exception.getMessage(),

                                "Export failed",

                                JOptionPane.ERROR_MESSAGE
                        );
                    }
                }
        );

        frame.setLayout(
                new BorderLayout()
        );

        frame.add(
                toolbar,
                BorderLayout.NORTH
        );

        frame.add(
                tabs,
                BorderLayout.CENTER
        );

        frame.setSize(
                1280,
                900
        );

        frame.setMinimumSize(
                new Dimension(
                        850,
                        600
                )
        );

        frame.setLocationRelativeTo(null);

        frame.setExtendedState(

                frame.getExtendedState()

                | JFrame.MAXIMIZED_BOTH
        );

        frame.setVisible(true);
    }

    // ==========================================
    // INTEGRATION TEST UTILITY
    // ==========================================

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

    // ==========================================
    // MAIN APPLICATION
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

                "SILICONROUTE V19 - UNIFIED EDA STUDIO"
        );

        System.out.println(

                "DAY 20 - STEP 2"
        );

        System.out.println(

                "=========================================="
        );

        System.out.println(

                "\nInitializing project catalog..."
        );

        Catalog catalog =
                StudioProjectCatalog.load();

        test(

                "All five hardware designs available",

                catalog.designs().size() == 5
        );

        test(

                "Combined hardware inventory preserved",

                catalog.totalGates() == 147

                && catalog.totalNets() == 174

                && catalog.totalPins() == 485

                && catalog.totalCellArea() == 1290
        );

        DesignSummary alu =
                catalog.designs().get("alu_4bit");

        test(

                "Verified V18 logical ALU results",

                Math.abs(
                        alu.logicalDelayPs() - 385.32
                ) <= 0.011

                && Math.abs(
                        alu.logicalPowerUw() - 337.27
                ) <= 0.011
        );

        test(

                "Verified V17 physical routing reference",

                alu.connectedSinks() == 195

                && alu.totalSinks() == 245

                && alu.disconnectedSinks() == 50

                && alu.routingStatus().equals(
                        "INCOMPLETE"
                )
        );

        test(

                "Existing final V18 report available",

                catalog.findArtifact(

                        "v18_final_reports/"

                        + "v18_final_test_summary.txt"

                ).isPresent()
        );

        BufferedImage preview =
                loadAluPreview(catalog);

        test(

                "Existing V18 dashboard loaded",

                preview.getWidth() == 2400

                && preview.getHeight() == 1800
        );

        Path exported =
                exportDefault(catalog);

        test(

                "Automatic V19 studio export created",

                Files.isRegularFile(exported)

                && Files.size(exported) > 0
        );

        BufferedImage exportedImage =
                ImageIO.read(
                        exported.toFile()
                );

        test(

                "V19 overview native export resolution",

                exportedImage != null

                && exportedImage.getWidth() == 2400

                && exportedImage.getHeight() == 1800
        );

        test(

                "Exported overview contains rendered content",

                exportedImage.getRGB(
                        80,
                        200
                )

                != exportedImage.getRGB(
                        2,
                        2
                )
        );

        System.out.println(

                "\n=========================================="
        );

        System.out.printf(

                "ALL %d STUDIO INTEGRATION TESTS PASSED!%n",

                passedTests
        );

        System.out.println(

                "=========================================="
        );

        System.out.println(

                "REAL HARDWARE DESIGNS: 5"
        );

        System.out.println(

                "PHYSICAL CELLS: "

                + catalog.totalGates()
        );

        System.out.println(

                "ELECTRICAL NETS: "

                + catalog.totalNets()
        );

        System.out.println(

                "PROJECT ARTIFACTS: "

                + catalog.artifacts().size()
        );

        System.out.printf(

                "ALU ROUTING CONNECTIVITY: %.4f%%%n",

                alu.actualRoutingPercent()
        );

        System.out.println(

                "UNIFIED HARDWARE DASHBOARD: READY"
        );

        System.out.println(

                "HISTORICAL VISUALIZATION GALLERY: READY"
        );

        System.out.println(

                "SEARCHABLE REPORT EXPLORER: READY"
        );

        System.out.println(

                "TIMING AND POWER INTEGRATION: READY"
        );

        System.out.println(

                "PNG EXPORT: 2400 x 1800 VERIFIED"
        );

        System.out.println(

                "EXPORTED: " + exported
        );

        System.out.println(

                "\nSILICONROUTE V19 STUDIO LAUNCHING..."
        );

        System.out.println(

                "\nDAY 20 STEP 2 READY FOR GUI VERIFICATION!"
        );

        System.out.println(

                "\nNEXT: ReleasePackager.java"
        );

        System.out.println(

                "=========================================="
        );

        SwingUtilities.invokeLater(

                () -> showWindow(
                        catalog,
                        preview
                )
        );
    }
}