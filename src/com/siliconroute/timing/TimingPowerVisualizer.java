package com.siliconroute.timing;

import java.awt.BasicStroke;
import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.Dimension;
import java.awt.FlowLayout;
import java.awt.Font;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.awt.GridLayout;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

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
import javax.swing.JSplitPane;
import javax.swing.JTabbedPane;
import javax.swing.JTable;
import javax.swing.SwingUtilities;
import javax.swing.table.DefaultTableModel;

import com.siliconroute.closure.RoutingClosureValidator;
import com.siliconroute.eda.YosysCell.BitRef;
import com.siliconroute.eda.YosysNetlistImporter;
import com.siliconroute.realrouting.PhysicalNetlistBuilder;
import com.siliconroute.realrouting.RoutingPin.GridPoint;

public final class TimingPowerVisualizer {

	// ==========================================
	// CONFIGURATION
	// ==========================================

	private static final Path ROOT = Path.of(System.getProperty("user.home"), "Documents", "SiliconRoute_EDA");

	private static final Path OUTPUT_DIRECTORY = ROOT.resolve("timing_power_visuals");

	private static final int WIDTH = 1200;

	private static final int HEIGHT = 900;

	private static final int EXPORT_WIDTH = 2400;

	private static final int EXPORT_HEIGHT = 1800;

	private static final Color BACKGROUND = new Color(11, 19, 31);

	private static final Color PANEL = new Color(19, 32, 48);

	private static final Color BORDER = new Color(44, 62, 81);

	private static final Color WHITE = new Color(230, 239, 250);

	private static final Color MUTED = new Color(147, 169, 190);

	private static final Color GREEN = new Color(45, 212, 155);

	private static final Color BLUE = new Color(48, 190, 235);

	private static final Color PURPLE = new Color(180, 130, 250);

	private static final Color YELLOW = new Color(255, 202, 79);

	private static final Color RED = new Color(248, 100, 110);

	private static final Color[] LAYER_COLORS = {

			BLUE,

			GREEN,

			PURPLE,

			YELLOW };

	private static int passedTests = 0;

	// ==========================================
	// DASHBOARD DATA
	// ==========================================

	public record Data(Map<String, DesignQualityAnalyzer.Result> logicalResults,

			DesignQualityAnalyzer.Result routedAlu,

			Map<BitRef, List<List<GridPoint>>> aluPaths) {

		public Data {

			logicalResults = Collections.unmodifiableMap(new LinkedHashMap<>(logicalResults));

			Map<BitRef, List<List<GridPoint>>> copy = new LinkedHashMap<>();

			for (var entry : aluPaths.entrySet()) {

				copy.put(entry.getKey(), entry.getValue().stream().map(List::copyOf).toList());
			}

			aluPaths = Collections.unmodifiableMap(copy);
		}
	}

	// ==========================================
	// LOAD ALL EXISTING ANALYSIS ENGINES
	// ==========================================

	public static Data loadData() throws Exception {

		TimingLibrary library = TimingLibrary.defaults();

		Map<String, DesignQualityAnalyzer.Result> results = new LinkedHashMap<>();

		String[] modules = {

				"simple_and",

				"half_adder",

				"full_adder",

				"ripple_carry_adder" };

		for (String module : modules) {

			var design = new YosysNetlistImporter().importNetlist(ROOT.resolve(module + ".json"));

			var physical = PhysicalNetlistBuilder.build(design);

			TimingGraph graph = TimingGraph.build(physical, library);

			WireDelayEstimator.Result wire = WireDelayEstimator.estimate(graph);

			results.put(module, DesignQualityAnalyzer.analyze(wire, DesignQualityAnalyzer.Mode.LOGICAL_ESTIMATE));
		}

		var v17 = RoutingClosureValidator.loadData();

		TimingGraph aluGraph = TimingGraph.build(v17.access().getNetlist(), library, v17.finalResult().connectedPins());

		WireDelayEstimator.Result aluWire = WireDelayEstimator.estimate(aluGraph, v17.finalPaths());

		results.put("alu_4bit", DesignQualityAnalyzer.analyze(aluWire, DesignQualityAnalyzer.Mode.LOGICAL_ESTIMATE));

		DesignQualityAnalyzer.Result routedAlu = DesignQualityAnalyzer.analyze(aluWire,
				DesignQualityAnalyzer.Mode.ROUTED_STRICT);

		return new Data(results, routedAlu, v17.finalPaths());
	}

	// ==========================================
	// DRAWING UTILITIES
	// ==========================================

	private static String format(double value) {

		if (!Double.isFinite(value)) {

			return "N/A";
		}

		return String.format(Locale.US, "%.2f", value);
	}

	private static String format4(double value) {

		if (!Double.isFinite(value)) {

			return "N/A";
		}

		return String.format(Locale.US, "%.4f", value);
	}

	private static void text(Graphics2D g, String value, int x, int y, int size, Color color, boolean bold) {

		g.setColor(color);

		g.setFont(new Font("SansSerif", bold ? Font.BOLD : Font.PLAIN, size));

		g.drawString(value, x, y);
	}

	private static void fittedText(Graphics2D g, String value, int x, int y, int size, Color color, int maximumWidth) {

		g.setFont(new Font("SansSerif", Font.PLAIN, size));

		String displayed = value;

		if (g.getFontMetrics().stringWidth(displayed) > maximumWidth) {

			while (!displayed.isEmpty() && g.getFontMetrics().stringWidth(displayed + "...") > maximumWidth) {

				displayed = displayed.substring(0, displayed.length() - 1);
			}

			displayed += "...";
		}

		g.setColor(color);

		g.drawString(displayed, x, y);
	}

	private static void card(Graphics2D g, int x, int y, int width, int height) {

		g.setColor(PANEL);

		g.fillRoundRect(x, y, width, height, 15, 15);

		g.setColor(BORDER);

		g.drawRoundRect(x, y, width, height, 15, 15);
	}

	private static void metric(Graphics2D g, int x, String label, String value, Color color) {

		card(g, x, 85, 280, 80);

		text(g, label, x + 15, 110, 13, MUTED, false);

		text(g, value, x + 15, 145, 25, color, true);
	}

	private static Color translucent(Color color, int alpha) {

		return new Color(color.getRed(), color.getGreen(), color.getBlue(), alpha);
	}

	private record Transform(double x, double y, double scale) {

		int px(double coordinate) {

			return (int) Math.round(x + coordinate * scale);
		}

		int py(double coordinate) {

			return (int) Math.round(y + coordinate * scale);
		}
	}

	// ==========================================
	// CELL COLORS
	// ==========================================

	private static Color cellColor(String gateType) {

		if (gateType.contains("XNOR") || gateType.contains("XOR")) {

			return PURPLE;
		}

		if (gateType.contains("NAND")) {

			return YELLOW;
		}

		if (gateType.contains("NOR")) {

			return RED;
		}

		if (gateType.contains("AND")) {

			return GREEN;
		}

		if (gateType.contains("OR")) {

			return BLUE;
		}

		return MUTED;
	}

	// ==========================================
	// CRITICAL PATH GATE IDENTIFICATION
	// ==========================================

	private static Set<String> criticalOwners(DesignQualityAnalyzer.Result result) {

		Set<String> owners = new HashSet<>();

		result.timing().criticalPath().ifPresent(path -> {

			for (var step : path.steps()) {

				owners.add(result.graph().getNode(step.arc().from()).ownerName());

				owners.add(result.graph().getNode(step.arc().to()).ownerName());
			}
		});

		return owners;
	}

	// ==========================================
	// ACTUAL ALU ROUTING DRAWING
	// ==========================================

	private static void drawRoutes(Graphics2D g, Data data, Transform transform, boolean[] visibleLayers) {

		g.setStroke(new BasicStroke(1.0f));

		for (var paths : data.aluPaths().values()) {

			for (List<GridPoint> path : paths) {

				for (int index = 1; index < path.size(); index++) {

					GridPoint from = path.get(index - 1);

					GridPoint to = path.get(index);

					int fromLayer = from.layer();

					int toLayer = to.layer();

					if (fromLayer < 0 || fromLayer >= visibleLayers.length || toLayer < 0
							|| toLayer >= visibleLayers.length) {

						continue;
					}

					if (!visibleLayers[fromLayer] || !visibleLayers[toLayer]) {

						continue;
					}

					int x1 = transform.px(from.x() + 0.5);

					int y1 = transform.py(from.y() + 0.5);

					int x2 = transform.px(to.x() + 0.5);

					int y2 = transform.py(to.y() + 0.5);

					if (fromLayer == toLayer) {

						g.setColor(translucent(LAYER_COLORS[fromLayer], 125));

						g.drawLine(x1, y1, x2, y2);

					} else {

						g.setColor(translucent(WHITE, 150));

						g.fillOval(x1 - 2, y1 - 2, 4, 4);
					}
				}
			}
		}
	}

	// ==========================================
	// CRITICAL PATH GUIDE
	// ==========================================

	private static void drawCriticalPath(Graphics2D g, DesignQualityAnalyzer.Result result, Transform transform) {

		if (result.timing().criticalPath().isEmpty()) {

			return;
		}

		var path = result.timing().criticalPath().get();

		g.setStroke(new BasicStroke(2.8f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND, 1.0f,
				new float[] { 6.0f, 4.0f }, 0.0f));

		g.setColor(YELLOW);

		for (var step : path.steps()) {

			GridPoint from = result.graph().getNode(step.arc().from()).pin().getLocation();

			GridPoint to = result.graph().getNode(step.arc().to()).pin().getLocation();

			int x1 = transform.px(from.x() + 0.5);

			int y1 = transform.py(from.y() + 0.5);

			int x2 = transform.px(to.x() + 0.5);

			int y2 = transform.py(to.y() + 0.5);

			g.drawLine(x1, y1, x2, y2);

			g.fillOval(x1 - 3, y1 - 3, 6, 6);

			g.fillOval(x2 - 3, y2 - 3, 6, 6);
		}

		g.setStroke(new BasicStroke(1.0f));
	}

	// ==========================================
	// PHYSICAL PLACEMENT PANEL
	// ==========================================

	private static void drawPlacement(Graphics2D g, Data data, DesignQualityAnalyzer.Result result, boolean showRoutes,
			boolean showCriticalPath, boolean showPins, boolean[] visibleLayers) {

		card(g, 20, 180, 760, 480);

		text(g, "Physical placement", 36, 208, 19, WHITE, true);

		boolean alu = result.moduleName().equals("alu_4bit");

		text(g, result.dieWidth() + " x " + result.dieHeight() + " | " + result.gateCount() + " gates | HPWL "
				+ format(result.hpwl()), 36, 231, 13, MUTED, false);

		double scale = Math.min(710.0 / result.dieWidth(), 355.0 / result.dieHeight());

		double layoutWidth = result.dieWidth() * scale;

		double layoutHeight = result.dieHeight() * scale;

		double startX = 45 + (710 - layoutWidth) / 2.0;

		double startY = 248 + (355 - layoutHeight) / 2.0;

		Transform transform = new Transform(startX, startY, scale);

		int dx = transform.px(0);

		int dy = transform.py(0);

		int dw = (int) Math.round(layoutWidth);

		int dh = (int) Math.round(layoutHeight);

		g.setColor(BACKGROUND);

		g.fillRect(dx, dy, dw, dh);

		g.setColor(BORDER);

		g.drawRect(dx, dy, dw, dh);

		Graphics2D layout = (Graphics2D) g.create();

		layout.clipRect(dx, dy, dw + 1, dh + 1);

		Set<String> critical = criticalOwners(result);

		// Draw physical gate rectangles.

		for (var gate : result.graph().getNetlist().getPlacedGates()) {

			int x = transform.px(gate.x());

			int y = transform.py(gate.y());

			int width = Math.max(2, (int) Math.round(gate.width() * scale));

			int height = Math.max(2, (int) Math.round(gate.height() * scale));

			Color gateColor = cellColor(gate.gateType());

			layout.setColor(translucent(gateColor, 70));

			layout.fillRect(x, y, width, height);

			boolean pathGate = showCriticalPath && critical.contains(gate.instanceName());

			layout.setColor(pathGate ? YELLOW : translucent(gateColor, 180));

			layout.setStroke(new BasicStroke(pathGate ? 2.0f : 0.8f));

			layout.drawRect(x, y, width, height);

			if (width > 58 && height > 24) {

				fittedText(layout, gate.gateType(), x + 4, y + 15, 10, WHITE, width - 8);
			}
		}

		// Actual route overlay is available for ALU.

		if (alu && showRoutes) {

			drawRoutes(layout, data, transform, visibleLayers);
		}

		// Physical pin display.

		if (showPins) {

			layout.setColor(WHITE);

			for (var pin : result.graph().getNetlist().getPins()) {

				GridPoint location = pin.getLocation();

				int x = transform.px(location.x() + 0.5);

				int y = transform.py(location.y() + 0.5);

				layout.fillOval(x - 2, y - 2, 4, 4);
			}
		}

		if (showCriticalPath) {

			drawCriticalPath(layout, result, transform);
		}

		layout.dispose();

		g.setStroke(new BasicStroke(1.0f));

		text(g, "Dashed yellow: timing path guide, not a wire route", 36, 624, 12, YELLOW, false);

		text(g, alu ? "Physical overlay: actual V17 ALU routes"
				: "Physical overlay: placement only; no route data loaded", 36, 644, 12, MUTED, false);
	}

	// ==========================================
	// HORIZONTAL POWER BAR
	// ==========================================

	private static void powerBar(Graphics2D g, String name, double value, double total, int x, int y, int width,
			Color color) {

		text(g, name, x, y, 13, WHITE, false);

		text(g, format(value) + " uW", x + width - 100, y, 13, color, true);

		g.setColor(BACKGROUND);

		g.fillRoundRect(x, y + 8, width, 10, 8, 8);

		int filled = total > 0 ? (int) Math.round(width * value / total) : 0;

		filled = Math.max(0, Math.min(width, filled));

		g.setColor(color);

		g.fillRoundRect(x, y + 8, filled, 10, 8, 8);
	}

	// ==========================================
	// POWER AND TIMING PANEL
	// ==========================================

	private static void drawAnalysis(Graphics2D g, Data data, DesignQualityAnalyzer.Result result) {

		card(g, 795, 180, 385, 480);

		text(g, "Modeled power breakdown", 812, 209, 18, WHITE, true);

		var power = result.power();

		double total = power.totalPowerUw();

		powerBar(g, "Receiver switching", power.receiverDynamicUw(), total, 812, 242, 350, BLUE);

		powerBar(g, "Wire switching", power.wireDynamicUw(), total, 812, 287, 350, GREEN);

		powerBar(g, "Cell leakage", power.leakagePowerUw(), total, 812, 332, 350, PURPLE);

		text(g, "Activity " + format(power.scenario().activity()) + " | " + format(power.scenario().frequencyGHz())
				+ " GHz | " + format(power.voltage()) + " V", 812, 378, 13, MUTED, false);

		g.setColor(BORDER);

		g.drawLine(812, 392, 1162, 392);

		text(g, "Timing and coverage", 812, 421, 18, WHITE, true);

		text(g, "Timing endpoints: " + result.timing().availableEndpointCount() + " / "
				+ (result.timing().availableEndpointCount() + result.timing().unavailableEndpointCount()), 812, 449, 13,
				GREEN, true);

		text(g, "Timing budget: " + format(result.timing().budgetPs()) + " ps", 812, 475, 13, WHITE, false);

		text(g, "Worst available slack: " + format(result.timing().worstOutputSlackPs()) + " ps", 812, 501, 13, WHITE,
				false);

		text(g, "PDP: " + format(result.powerDelayProductAj()) + " aJ", 812, 527, 13, WHITE, false);

		if (result.moduleName().equals("alu_4bit")) {

			text(g, "Actual V17 ALU connectivity", 812, 560, 13, MUTED, false);

			text(g, format4(data.routedAlu().routingConnectivityPercent()) + "%", 812, 590, 25, YELLOW, true);

			text(g, data.routedAlu().modeledSinks() + " / " + data.routedAlu().totalSinks() + " connected sinks", 812,
					616, 13, WHITE, false);

		} else {

			text(g, "Actual routing not loaded", 812, 580, 15, MUTED, true);
		}

		text(g, "Abstract technology model", 812, 643, 12, MUTED, false);
	}

	// ==========================================
	// CROSS-DESIGN CHARTS
	// ==========================================

	private static void drawComparisonChart(Graphics2D g, Data data, int x, boolean timingChart) {

		card(g, x, 675, 575, 185);

		text(g, timingChart ? "Logical critical delay (ps)" : "Logical modeled power (uW)", x + 16, 700, 16, WHITE,
				true);

		double maximum = 0;

		for (var result : data.logicalResults().values()) {

			double value = timingChart ? result.criticalDelayPs() : result.power().totalPowerUw();

			if (Double.isFinite(value)) {

				maximum = Math.max(maximum, value);
			}
		}

		int index = 0;

		for (var result : data.logicalResults().values()) {

			int y = 721 + index * 25;

			double value = timingChart ? result.criticalDelayPs() : result.power().totalPowerUw();

			fittedText(g, result.moduleName(), x + 15, y + 10, 12, MUTED, 140);

			int barX = x + 158;

			int barWidth = 300;

			g.setColor(BACKGROUND);

			g.fillRoundRect(barX, y, barWidth, 13, 5, 5);

			int fill = maximum > 0 && Double.isFinite(value) ? (int) Math.round(barWidth * value / maximum) : 0;

			g.setColor(result.moduleName().equals("alu_4bit") ? YELLOW : timingChart ? BLUE : GREEN);

			g.fillRoundRect(barX, y, fill, 13, 5, 5);

			text(g, format(value), x + 470, y + 11, 12, WHITE, true);

			index++;
		}
	}

	// ==========================================
	// COMPLETE DASHBOARD RENDERER
	// ==========================================

	private static void renderDashboard(Graphics2D g, Data data, DesignQualityAnalyzer.Result result,
			boolean showRoutes, boolean showCriticalPath, boolean showPins, boolean[] visibleLayers) {

		g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);

		g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);

		g.setColor(BACKGROUND);

		g.fillRect(0, 0, WIDTH, HEIGHT);

		text(g, "SiliconRoute V18", 20, 36, 27, WHITE, true);

		text(g, "Timing, power and physical design quality", 20, 62, 15, MUTED, false);

		text(g, result.moduleName() + " | " + result.mode(), 730, 35, 15, BLUE, true);

		fittedText(g, result.status(), 730, 60, 13, result.hasCompletePpa() ? GREEN : YELLOW, 450);

		metric(g, 20, "Complete modeled delay",
				format(result.criticalDelayPs()) + (result.hasCompletePpa() ? " ps" : ""), BLUE);

		metric(g, 310, "Modeled power subtotal", format(result.power().totalPowerUw()) + " uW", GREEN);

		metric(g, 600, "Total cell area", String.valueOf(result.cellArea()), PURPLE);

		metric(g, 890, "Die utilization", format(result.utilizationPercent()) + "%", YELLOW);

		drawPlacement(g, data, result, showRoutes, showCriticalPath, showPins, visibleLayers);

		drawAnalysis(g, data, result);

		drawComparisonChart(g, data, 20, true);

		drawComparisonChart(g, data, 605, false);

		text(g, "Abstract area and timing models | Assumed activity | Manufacturing sign-off not performed", 20, 885,
				12, MUTED, false);
	}

	// ==========================================
	// PNG EXPORT ENGINE
	// ==========================================

	public static Path exportDashboard(Data data, DesignQualityAnalyzer.Result result, boolean showRoutes,
			boolean showCriticalPath, boolean showPins, boolean[] visibleLayers, Path destination) throws Exception {

		Files.createDirectories(destination.toAbsolutePath().getParent());

		BufferedImage image = new BufferedImage(EXPORT_WIDTH, EXPORT_HEIGHT, BufferedImage.TYPE_INT_RGB);

		Graphics2D g = image.createGraphics();

		try {

			g.scale(EXPORT_WIDTH / (double) WIDTH, EXPORT_HEIGHT / (double) HEIGHT);

			renderDashboard(g, data, result, showRoutes, showCriticalPath, showPins, visibleLayers);

		} finally {

			g.dispose();
		}

		boolean written = ImageIO.write(image, "png", destination.toFile());

		if (!written) {

			throw new IllegalStateException("PNG writer unavailable");
		}

		return destination;
	}

	public static Path exportDefault(Data data) throws Exception {

		return exportDashboard(data, data.logicalResults().get("alu_4bit"), true, true, false,
				new boolean[] { true, true, true, true }, OUTPUT_DIRECTORY.resolve("alu_timing_power_dashboard.png"));
	}

	// ==========================================
	// INTERACTIVE DASHBOARD CANVAS
	// ==========================================

	public static final class DashboardCanvas extends JPanel {

		private static final long serialVersionUID = 1L;

		private final Data data;

		private DesignQualityAnalyzer.Result result;

		private boolean showRoutes = true;

		private boolean showCriticalPath = true;

		private boolean showPins = false;

		private boolean[] layers = {

				true, true, true, true };

		public DashboardCanvas(Data data) {

			this.data = data;

			this.result = data.logicalResults().get("alu_4bit");

			setBackground(BACKGROUND);

			setPreferredSize(new Dimension(1200, 900));
		}

		public void update(DesignQualityAnalyzer.Result result, boolean showRoutes, boolean showCriticalPath,
				boolean showPins, boolean[] layers) {

			this.result = result;

			this.showRoutes = showRoutes;

			this.showCriticalPath = showCriticalPath;

			this.showPins = showPins;

			this.layers = layers.clone();

			repaint();
		}

		@Override
		protected void paintComponent(Graphics graphics) {

			super.paintComponent(graphics);

			Graphics2D g = (Graphics2D) graphics.create();

			try {

				double canvasWidth = TimingPowerVisualizer.WIDTH;

				double canvasHeight = TimingPowerVisualizer.HEIGHT;

				double scale = Math.min(getWidth() / canvasWidth, getHeight() / canvasHeight);

				double offsetX = (getWidth() - canvasWidth * scale) / 2.0;

				double offsetY = (getHeight() - canvasHeight * scale) / 2.0;

				g.translate(offsetX, offsetY);

				g.scale(scale, scale);

				renderDashboard(g, data, result, showRoutes, showCriticalPath, showPins, layers);

			} finally {

				g.dispose();
			}
		}

	}

	// ==========================================
	// READ-ONLY TABLE UTILITIES
	// ==========================================

	private static DefaultTableModel model(String... columns) {

		return new DefaultTableModel(columns, 0) {

			private static final long serialVersionUID = 1L;

			@Override
			public boolean isCellEditable(int row, int column) {

				return false;
			}
		};
	}

	private static JScrollPane table(DefaultTableModel model) {

		JTable table = new JTable(model);

		table.setRowHeight(27);

		table.setAutoCreateRowSorter(true);

		table.setAutoResizeMode(JTable.AUTO_RESIZE_OFF);

		table.setFillsViewportHeight(true);

		table.setBackground(PANEL);

		table.setForeground(WHITE);

		table.setSelectionBackground(new Color(45, 75, 100));

		table.setSelectionForeground(WHITE);

		table.setGridColor(BORDER);

		for (int index = 0; index < table.getColumnCount(); index++) {

			int width = index == 0 ? 290 : 155;

			table.getColumnModel().getColumn(index).setPreferredWidth(width);
		}

		JScrollPane scroll = new JScrollPane(table);

		scroll.getViewport().setBackground(BACKGROUND);

		return scroll;
	}

	// ==========================================
	// TIMING ENDPOINT INSPECTOR
	// ==========================================

	private static JScrollPane endpointTable(DesignQualityAnalyzer.Result result) {

		DefaultTableModel model = model(

				"Endpoint",

				"Arrival (ps)",

				"Required (ps)",

				"Slack (ps)",

				"Status");

		for (var endpoint : result.timing().endpoints()) {

			String status;

			if (!endpoint.available()) {

				status = "UNAVAILABLE";

			} else if (endpoint.violatesTiming()) {

				status = "VIOLATION";

			} else {

				status = "BUDGET MET";
			}

			model.addRow(new Object[] {

					endpoint.name(),

					format(endpoint.arrivalPs()),

					format(endpoint.requiredPs()),

					format(endpoint.slackPs()),

					status });
		}

		return table(model);
	}

	// ==========================================
	// CRITICAL PATH INSPECTOR
	// ==========================================

	private static JScrollPane criticalPathTable(DesignQualityAnalyzer.Result result) {

		DefaultTableModel model = model(

				"Source pin",

				"Destination pin",

				"Arc type",

				"Arc delay (ps)",

				"Cumulative delay (ps)");

		result.timing().criticalPath().ifPresent(path -> {

			for (var step : path.steps()) {

				String source = result.graph().getNode(step.arc().from()).name();

				String destination = result.graph().getNode(step.arc().to()).name();

				model.addRow(new Object[] {

						source,

						destination,

						step.arc().type(),

						format(step.delayPs()),

						format(step.cumulativeDelayPs()) });
			}
		});

		return table(model);
	}

	private static JPanel timingInspector(DesignQualityAnalyzer.Result result) {

		JPanel panel = new JPanel(new BorderLayout());

		panel.setBackground(BACKGROUND);

		JLabel label = new JLabel(" Timing endpoints and available critical path" + " | " + result.timing().status());

		label.setForeground(WHITE);

		label.setBorder(BorderFactory.createEmptyBorder(8, 8, 8, 8));

		JSplitPane split = new JSplitPane(JSplitPane.VERTICAL_SPLIT, endpointTable(result), criticalPathTable(result));

		split.setResizeWeight(0.45);

		panel.add(label, BorderLayout.NORTH);

		panel.add(split, BorderLayout.CENTER);

		return panel;
	}

	// ==========================================
	// NET POWER INSPECTOR
	// ==========================================

	private static JScrollPane netPowerTable(DesignQualityAnalyzer.Result result) {

		DefaultTableModel model = model(

				"Electrical net",

				"Modeled sinks",

				"Total sinks",

				"Receiver cap (fF)",

				"Wire cap (fF)",

				"Dynamic power (uW)");

		for (var net : result.power().topNets(result.netCount())) {

			model.addRow(new Object[] {

					net.netName(),

					net.modeledSinks(),

					net.totalSinks(),

					format(net.receiverCapacitanceFf()),

					format(net.wireCapacitanceFf()),

					format(net.dynamicPowerUw()) });
		}

		return table(model);
	}

	// ==========================================
	// PPA COMPARISON TABLE
	// ==========================================

	private static void addComparisonRow(DefaultTableModel model, DesignQualityAnalyzer.Result result) {

		model.addRow(new Object[] {

				result.moduleName(),

				result.mode(),

				result.gateCount(),

				result.cellArea(),

				format(result.utilizationPercent()),

				format(result.criticalDelayPs()),

				format(result.power().totalPowerUw()),

				format(result.powerDelayProductAj()),

				format4(result.routingConnectivityPercent()),

				result.status() });
	}

	private static JScrollPane ppaTable(Data data) {

		DefaultTableModel model = model(

				"Module",

				"Mode",

				"Gates",

				"Cell area",

				"Die utilization %",

				"Delay (ps)",

				"Power subtotal (uW)",

				"PDP (aJ)",

				"Actual routing %",

				"Status");

		for (var result : data.logicalResults().values()) {

			addComparisonRow(model, result);
		}

		addComparisonRow(model, data.routedAlu());

		return table(model);
	}

	// ==========================================
	// GUI CONTROL PANEL
	// ==========================================

	private static JLabel label(String text) {

		JLabel label = new JLabel(text);

		label.setForeground(WHITE);

		return label;
	}

	private static JCheckBox checkbox(String text, boolean checked, Color color) {

		JCheckBox box = new JCheckBox(text, checked);

		box.setOpaque(false);

		box.setForeground(color);

		return box;
	}

	public static void showWindow(Data data) {

		JFrame frame = new JFrame("SiliconRoute V18 - Timing and Power Dashboard");

		frame.setDefaultCloseOperation(JFrame.DISPOSE_ON_CLOSE);

		JComboBox<String> designSelect = new JComboBox<>(data.logicalResults().keySet().toArray(String[]::new));

		designSelect.setSelectedItem("alu_4bit");

		JComboBox<DesignQualityAnalyzer.Mode> modeSelect = new JComboBox<>(DesignQualityAnalyzer.Mode.values());

		JCheckBox routes = checkbox("Routes", true, WHITE);

		JCheckBox critical = checkbox("Critical path", true, YELLOW);

		JCheckBox pins = checkbox("Pins", false, WHITE);

		JCheckBox[] layerBoxes = {

				checkbox("M1", true, BLUE),

				checkbox("M2", true, GREEN),

				checkbox("M3", true, PURPLE),

				checkbox("M4", true, YELLOW) };

		JButton exportButton = new JButton("Export PNG");

		JLabel exportStatus = label(" PNG export: 2400 x 1800");

		exportStatus.setForeground(GREEN);

		JPanel rowOne = new JPanel(new FlowLayout(FlowLayout.LEFT, 10, 6));

		rowOne.setBackground(PANEL);

		rowOne.add(label("Design:"));

		rowOne.add(designSelect);

		rowOne.add(label("Analysis:"));

		rowOne.add(modeSelect);

		rowOne.add(exportButton);

		JPanel rowTwo = new JPanel(new FlowLayout(FlowLayout.LEFT, 10, 5));

		rowTwo.setBackground(PANEL);

		rowTwo.add(routes);

		rowTwo.add(critical);

		rowTwo.add(pins);

		for (JCheckBox layer : layerBoxes) {

			rowTwo.add(layer);
		}

		rowTwo.add(exportStatus);

		JPanel controls = new JPanel(new GridLayout(2, 1));

		controls.add(rowOne);

		controls.add(rowTwo);

		DashboardCanvas canvas = new DashboardCanvas(data);

		JTabbedPane tabs = new JTabbedPane();

		tabs.addTab("Dashboard", canvas);

		tabs.addTab("Timing inspector", timingInspector(data.logicalResults().get("alu_4bit")));

		tabs.addTab("Net power inspector", netPowerTable(data.logicalResults().get("alu_4bit")));

		tabs.addTab("PPA comparison", ppaTable(data));

		DesignQualityAnalyzer.Result[] current = {

				data.logicalResults().get("alu_4bit") };

		Runnable refreshDrawing = () -> {

			boolean[] selectedLayers = new boolean[4];

			for (int index = 0; index < 4; index++) {

				selectedLayers[index] = layerBoxes[index].isSelected();
			}

			canvas.update(current[0], routes.isSelected(), critical.isSelected(), pins.isSelected(), selectedLayers);
		};

		Runnable refreshSelection = () -> {

			String module = (String) designSelect.getSelectedItem();

			boolean alu = "alu_4bit".equals(module);

			modeSelect.setEnabled(alu);

			routes.setEnabled(alu);

			for (JCheckBox layer : layerBoxes) {

				layer.setEnabled(alu);
			}

			if (!alu) {

				modeSelect.setSelectedItem(DesignQualityAnalyzer.Mode.LOGICAL_ESTIMATE);
			}

			var selectedMode = modeSelect.getSelectedItem();

			current[0] = alu && selectedMode == DesignQualityAnalyzer.Mode.ROUTED_STRICT

					? data.routedAlu()

					: data.logicalResults().get(module);

			tabs.setComponentAt(1, timingInspector(current[0]));

			tabs.setComponentAt(2, netPowerTable(current[0]));

			refreshDrawing.run();
		};

		designSelect.addActionListener(event -> refreshSelection.run());

		modeSelect.addActionListener(event -> refreshSelection.run());

		routes.addActionListener(event -> refreshDrawing.run());

		critical.addActionListener(event -> refreshDrawing.run());

		pins.addActionListener(event -> refreshDrawing.run());

		for (JCheckBox layer : layerBoxes) {

			layer.addActionListener(event -> refreshDrawing.run());
		}

		// ======================================
		// INTERACTIVE PNG EXPORT
		// ======================================

		exportButton.addActionListener(event -> {

			try {

				boolean[] selectedLayers = new boolean[4];

				for (int index = 0; index < 4; index++) {

					selectedLayers[index] = layerBoxes[index].isSelected();
				}

				String fileName = current[0].moduleName() + "_" + current[0].mode().name().toLowerCase(Locale.US)
						+ "_dashboard.png";

				Path destination = OUTPUT_DIRECTORY.resolve(fileName);

				Path path = exportDashboard(data, current[0], routes.isSelected(), critical.isSelected(),
						pins.isSelected(), selectedLayers, destination);

				exportStatus.setText(" Export successful");

				System.out.println("PNG EXPORTED: " + path);

				JOptionPane.showMessageDialog(frame,
						"Dashboard exported successfully." + "\nResolution: 2400 x 1800" + "\n\n" + path, "PNG Export",
						JOptionPane.INFORMATION_MESSAGE);

			} catch (Exception exception) {

				JOptionPane.showMessageDialog(frame, exception.getMessage(), "Export failed",
						JOptionPane.ERROR_MESSAGE);
			}
		});

		frame.setLayout(new BorderLayout());

		frame.add(controls, BorderLayout.NORTH);

		frame.add(tabs, BorderLayout.CENTER);

		frame.setSize(1280, 900);

		frame.setMinimumSize(new Dimension(850, 600));

		frame.setLocationRelativeTo(null);

		frame.setExtendedState(frame.getExtendedState() | JFrame.MAXIMIZED_BOTH);

		frame.setVisible(true);

		refreshDrawing.run();
	}

	// ==========================================
	// INTEGRATION TESTS
	// ==========================================

	private static void test(String name, boolean condition) {

		if (!condition) {

			throw new AssertionError("TEST FAILED: " + name);
		}

		passedTests++;

		System.out.printf("TEST %02d PASSED | %s%n", passedTests, name);
	}

	// ==========================================
	// MAIN METHOD
	// ==========================================

	public static void main(String[] args) throws Exception {

		Locale.setDefault(Locale.US);

		passedTests = 0;

		System.out.println("==========================================");

		System.out.println("SILICONROUTE V18 - TIMING POWER VISUALIZER");

		System.out.println("DAY 19 - STEP 7");

		System.out.println("==========================================");

		System.out.println("\nLoading all hardware analysis results...");

		Data data = loadData();

		test("Five real hardware designs loaded", data.logicalResults().size() == 5);

		int gates = 0;

		int nets = 0;

		int pins = 0;

		long area = 0;

		for (var result : data.logicalResults().values()) {

			gates += result.gateCount();

			nets += result.netCount();

			pins += result.pinCount();

			area += result.cellArea();
		}

		test("Combined hardware inventory preserved", gates == 147 && nets == 174 && pins == 485 && area == 1290);

		test("Logical PPA results independently verified", data.logicalResults().values().stream()
				.allMatch(result -> result.hasCompletePpa() && DesignQualityAnalyzer.verifyQualityAccounting(result)));

		var routedAlu = data.routedAlu();

		test("Actual ALU connected sink coverage", routedAlu.modeledSinks() == 195 && routedAlu.totalSinks() == 245);

		test("Actual 50 disconnected sinks preserved", routedAlu.disconnectedSinks() == 50);

		test("Incomplete strict routed PPA preserved",
				!routedAlu.hasCompletePpa() && routedAlu.status().equals("INCOMPLETE_ROUTED_PPA"));

		test("Actual ALU physical dimensions preserved",
				routedAlu.dieWidth() == 64 && routedAlu.dieHeight() == 45 && routedAlu.cellArea() == 1017);

		test("Actual V17 route geometry loaded",
				!data.aluPaths().isEmpty() && routedAlu.power().wireResult().totalRoutedWireLength() == 5017
						&& routedAlu.power().wireResult().totalRoutedVias() == 686);

		test("Logical ALU critical path available",
				data.logicalResults().get("alu_4bit").timing().criticalPath().isPresent());

		Path exported = exportDefault(data);

		test("Automatic PNG export created", Files.isRegularFile(exported) && Files.size(exported) > 0);

		BufferedImage image = ImageIO.read(exported.toFile());

		test("Exported PNG readable", image != null);

		test("Exact 2400 x 1800 PNG resolution",
				image.getWidth() == EXPORT_WIDTH && image.getHeight() == EXPORT_HEIGHT);

		System.out.println("\n==========================================");

		System.out.printf("ALL %d VISUALIZATION TESTS PASSED!%n", passedTests);

		System.out.println("==========================================");

		System.out.println("REAL HARDWARE DESIGNS: 5");

		System.out.println("PHYSICAL GATES: " + gates);

		System.out.println("ELECTRICAL NETS: " + nets);

		System.out.printf("ACTUAL ALU CONNECTIVITY: %.4f%%%n", routedAlu.routingConnectivityPercent());

		System.out.println("CRITICAL PATH VISUALIZATION: READY");

		System.out.println("POWER BREAKDOWN CHARTS: READY");

		System.out.println("TIMING ENDPOINT INSPECTOR: READY");

		System.out.println("NET POWER INSPECTOR: READY");

		System.out.println("PPA COMPARISON: READY");

		System.out.println("PNG RESOLUTION: 2400 x 1800");

		System.out.println("EXPORTED: " + exported);

		System.out.println("\nDAY 19 STEP 7 READY FOR GUI VERIFICATION!");

		System.out.println("\nNEXT: TimingPowerTest.java");

		System.out.println("==========================================");

		SwingUtilities.invokeLater(() -> showWindow(data));
	}
}