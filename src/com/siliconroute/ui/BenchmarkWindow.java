
package com.siliconroute.ui;

import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.Component;
import java.awt.Dimension;
import java.awt.Font;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.util.ArrayList;
import java.util.Locale;

import javax.swing.BorderFactory;
import javax.swing.JButton;
import javax.swing.JComboBox;
import javax.swing.JFrame;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.JScrollPane;
import javax.swing.JSplitPane;
import javax.swing.JTable;
import javax.swing.SwingConstants;
import javax.swing.SwingUtilities;
import javax.swing.table.DefaultTableCellRenderer;
import javax.swing.table.DefaultTableModel;

import com.siliconroute.analysis.BenchmarkEngine;
import com.siliconroute.model.BenchmarkResult;

public class BenchmarkWindow extends JFrame {

	private static final long serialVersionUID = 1L;

	// Interface colours
	private static final Color BACKGROUND = new Color(15, 23, 42);

	private static final Color PANEL_COLOR = new Color(30, 41, 59);

	private static final Color SUCCESS_COLOR = new Color(34, 197, 94);

	private static final Color NORMAL_COLOR = new Color(59, 130, 246);

	private static final Color FAILED_COLOR = new Color(239, 68, 68);

	// Benchmark results
	private final ArrayList<BenchmarkResult> results;

	private final BenchmarkResult winner;

	// Graphical components
	private JTable resultTable;

	private JComboBox<String> metricSelector;

	private PerformanceChart chartPanel;

	// Constructor
	public BenchmarkWindow(ArrayList<BenchmarkResult> benchmarkResults) {

		results = BenchmarkEngine.rankResults(benchmarkResults);

		winner = BenchmarkEngine.findWinner(results);

		setTitle("SiliconRoute V11 - Algorithm Battle");

		setDefaultCloseOperation(JFrame.DISPOSE_ON_CLOSE);

		setLayout(new BorderLayout(10, 10));

		getContentPane().setBackground(BACKGROUND);

		// Winner information
		add(createHeaderPanel(), BorderLayout.NORTH);

		// Benchmark comparison table
		JPanel tablePanel = createTablePanel();

		// Graphical performance chart
		JPanel graphPanel = createGraphPanel();

		// Divide table and chart sections
		JSplitPane splitPane = new JSplitPane(JSplitPane.VERTICAL_SPLIT, tablePanel, graphPanel);

		splitPane.setResizeWeight(0.35);

		splitPane.setDividerLocation(220);

		splitPane.setBorder(null);

		add(splitPane, BorderLayout.CENTER);

		// Bottom toolbar
		add(createFooterPanel(), BorderLayout.SOUTH);

		setSize(1200, 760);

		setMinimumSize(new Dimension(850, 600));

		setLocationRelativeTo(null);
	}

	// Create winner information panel
	private JPanel createHeaderPanel() {

		JPanel panel = new JPanel(new BorderLayout(5, 8));

		panel.setBackground(PANEL_COLOR);

		panel.setBorder(BorderFactory.createEmptyBorder(15, 20, 15, 20));

		JLabel titleLabel = new JLabel("SILICONROUTE - ALGORITHM BATTLE");

		titleLabel.setFont(new Font("SansSerif", Font.BOLD, 22));

		titleLabel.setForeground(Color.WHITE);

		panel.add(titleLabel, BorderLayout.NORTH);

		JLabel winnerLabel = new JLabel();

		JLabel detailsLabel = new JLabel();

		winnerLabel.setFont(new Font("SansSerif", Font.BOLD, 20));

		detailsLabel.setFont(new Font("SansSerif", Font.PLAIN, 13));

		detailsLabel.setForeground(Color.WHITE);

		// Display winning algorithm
		if (winner != null) {

			winnerLabel.setText("WINNER: " + winner.getAlgorithmName());

			winnerLabel.setForeground(SUCCESS_COLOR);

			detailsLabel.setText(String.format(Locale.US,
					"Best Cost: %.2f" + " | Routed Length: %d um" + " | Routing: %.1f%%" + " | Violations: %d",

					winner.getCost(), winner.getRoutedLength(), winner.getRoutingCompletion(), winner.getViolations()));

		} else {

			winnerLabel.setText("NO SUCCESSFUL ALGORITHM");

			winnerLabel.setForeground(FAILED_COLOR);

			detailsLabel.setText("No design passed placement " + "and routing validation.");
		}

		panel.add(winnerLabel, BorderLayout.CENTER);

		panel.add(detailsLabel, BorderLayout.SOUTH);

		return panel;
	}

	// Create benchmark comparison table
	private JPanel createTablePanel() {

		JPanel panel = new JPanel(new BorderLayout(5, 5));

		panel.setBackground(PANEL_COLOR);

		panel.setBorder(BorderFactory.createEmptyBorder(10, 10, 10, 10));

		JLabel tableTitle = new JLabel("ALGORITHM PERFORMANCE RESULTS");

		tableTitle.setForeground(Color.WHITE);

		tableTitle.setFont(new Font("SansSerif", Font.BOLD, 15));

		panel.add(tableTitle, BorderLayout.NORTH);

		String[] columns = {

				"Rank", "Algorithm", "Estimated (um)", "Routed (um)", "Routed Nets", "Congested Cells",
				"Max Congestion", "Violations", "Cost", "Time (s)", "Status" };

		// Prevent users from editing results
		DefaultTableModel model = new DefaultTableModel(columns, 0) {

			private static final long serialVersionUID = 1L;

			@Override
			public boolean isCellEditable(int row, int column) {

				return false;
			}
		};

		int rank = 1;

		// Add every benchmark result
		for (BenchmarkResult result : results) {

			String rankText;

			if (result.isSuccessful()) {

				rankText = String.valueOf(rank);

				rank++;

			} else {

				rankText = "DQ";
			}

			Object[] row = {

					rankText,

					result.getAlgorithmName(),

					String.format(Locale.US, "%.2f", result.getEstimatedWireLength()),

					result.getRoutedLength(),

					result.getRoutedNets() + "/" + result.getTotalNets(),

					result.getCongestedCells(),

					result.getMaxCongestion(),

					result.getViolations(),

					String.format(Locale.US, "%.2f", result.getCost()),

					String.format(Locale.US, "%.3f", result.getExecutionTime()),

					result.getStatus() };

			model.addRow(row);
		}

		resultTable = new JTable(model);

		resultTable.setRowHeight(32);

		resultTable.setFont(new Font("SansSerif", Font.PLAIN, 12));

		resultTable.setGridColor(new Color(71, 85, 105));

		resultTable.setShowGrid(true);

		resultTable.setAutoResizeMode(JTable.AUTO_RESIZE_OFF);

		resultTable.getTableHeader().setReorderingAllowed(false);

		resultTable.getTableHeader().setFont(new Font("SansSerif", Font.BOLD, 12));

		// Set table column widths
		int[] widths = {

				55, 180, 110, 100, 95, 115, 115, 80, 90, 85, 115 };

		for (int i = 0; i < widths.length; i++) {

			resultTable.getColumnModel().getColumn(i).setPreferredWidth(widths[i]);
		}

		// Apply custom result colours
		resultTable.setDefaultRenderer(Object.class, new ResultRenderer());

		JScrollPane scrollPane = new JScrollPane(resultTable);

		scrollPane.getViewport().setBackground(PANEL_COLOR);

		panel.add(scrollPane, BorderLayout.CENTER);

		return panel;
	}

	// Custom table row highlighting
	private class ResultRenderer extends DefaultTableCellRenderer {

		private static final long serialVersionUID = 1L;

		@Override
		public Component getTableCellRendererComponent(JTable table, Object value, boolean isSelected, boolean hasFocus,
				int row, int column) {

			Component component = super.getTableCellRendererComponent(table, value, isSelected, hasFocus, row, column);

			int modelRow = table.convertRowIndexToModel(row);

			BenchmarkResult result = results.get(modelRow);

			setHorizontalAlignment(column == 1 ? SwingConstants.LEFT : SwingConstants.CENTER);

			component.setFont(new Font("SansSerif", Font.PLAIN, 12));

			// Winner row
			if (result == winner) {

				component.setBackground(new Color(20, 83, 45));

				component.setForeground(new Color(187, 247, 208));

				component.setFont(new Font("SansSerif", Font.BOLD, 12));
			}

			// Failed or incomplete row
			else if (!result.isSuccessful()) {

				component.setBackground(new Color(69, 10, 10));

				component.setForeground(new Color(254, 202, 202));
			}

			// Other successful algorithms
			else {

				component.setBackground(PANEL_COLOR);

				component.setForeground(Color.WHITE);
			}

			// Selected row
			if (isSelected) {

				component.setBackground(new Color(51, 65, 85));

				component.setForeground(Color.WHITE);
			}

			return component;
		}
	}

	// Create graphical comparison section
	private JPanel createGraphPanel() {

		JPanel panel = new JPanel(new BorderLayout(5, 5));

		panel.setBackground(PANEL_COLOR);

		panel.setBorder(BorderFactory.createEmptyBorder(10, 10, 10, 10));

		JPanel controls = new JPanel();

		controls.setBackground(PANEL_COLOR);

		JLabel metricLabel = new JLabel("Compare Performance:");

		metricLabel.setForeground(Color.WHITE);

		metricSelector = new JComboBox<>(new String[] {

				"Routed Wire Length", "Estimated Wire Length", "Congested Cells", "Maximum Congestion",
				"Optimization Cost", "Execution Time", "Routing Completion" });

		controls.add(metricLabel);

		controls.add(metricSelector);

		panel.add(controls, BorderLayout.NORTH);

		// Create custom chart
		chartPanel = new PerformanceChart();

		panel.add(chartPanel, BorderLayout.CENTER);

		// Redraw chart when metric changes
		metricSelector.addActionListener(e -> chartPanel.repaint());

		return panel;
	}

	// Get selected performance value
	private double getMetricValue(BenchmarkResult result, int metric) {

		switch (metric) {

		case 0:
			return result.getRoutedLength();

		case 1:
			return result.getEstimatedWireLength();

		case 2:
			return result.getCongestedCells();

		case 3:
			return result.getMaxCongestion();

		case 4:
			return result.getCost();

		case 5:
			return result.getExecutionTime();

		case 6:
			return result.getRoutingCompletion();

		default:
			return 0.0;
		}
	}

	// Format chart values with units
	private String formatMetricValue(double value, int metric) {

		switch (metric) {

		case 0:
			return String.format(Locale.US, "%.0f um", value);

		case 1:
			return String.format(Locale.US, "%.2f um", value);

		case 2:
		case 3:
			return String.format(Locale.US, "%.0f", value);

		case 4:
			return String.format(Locale.US, "%.2f", value);

		case 5:
			return String.format(Locale.US, "%.3f s", value);

		case 6:
			return String.format(Locale.US, "%.1f%%", value);

		default:
			return String.valueOf(value);
		}
	}

	// Custom graphical bar chart
	private class PerformanceChart extends JPanel {

		private static final long serialVersionUID = 1L;

		public PerformanceChart() {

			setBackground(BACKGROUND);

			setPreferredSize(new Dimension(900, 320));
		}

		@Override
		protected void paintComponent(Graphics g) {

			super.paintComponent(g);

			Graphics2D g2 = (Graphics2D) g.create();

			g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);

			int metric = metricSelector.getSelectedIndex();

			// Chart title
			g2.setColor(Color.WHITE);

			g2.setFont(new Font("SansSerif", Font.BOLD, 16));

			g2.drawString(String.valueOf(metricSelector.getSelectedItem()), 20, 28);

			// Handle empty benchmark results
			if (results.isEmpty()) {

				g2.drawString("No benchmark results available.", 20, 65);

				g2.dispose();

				return;
			}

			// Find maximum value for scaling
			double maxValue = 0.0;

			for (BenchmarkResult result : results) {

				maxValue = Math.max(maxValue, getMetricValue(result, metric));
			}

			// Percentage chart uses a fixed scale
			if (metric == 6) {

				maxValue = 100.0;
			}

			// Avoid division by zero
			if (maxValue <= 0.0) {

				maxValue = 1.0;
			}

			int startX = 190;

			int startY = 65;

			int availableWidth = Math.max(20, getWidth() - startX - 140);

			int rowSpacing = Math.max(22, Math.min(55, (getHeight() - 110) / results.size()));

			int barHeight = Math.min(28, rowSpacing - 6);

			// Draw each algorithm's bar
			for (int i = 0; i < results.size(); i++) {

				BenchmarkResult result = results.get(i);

				double value = getMetricValue(result, metric);

				int barWidth = (int) Math.round(value / maxValue * availableWidth);

				int y = startY + i * rowSpacing;

				// Algorithm name
				g2.setColor(Color.WHITE);

				g2.setFont(new Font("SansSerif", Font.PLAIN, 12));

				g2.drawString(result.getAlgorithmName(), 15, y + barHeight / 2 + 4);

				// Background bar
				g2.setColor(new Color(51, 65, 85));

				g2.fillRoundRect(startX, y, availableWidth, barHeight, 8, 8);

				// Choose result colour
				if (result == winner) {

					g2.setColor(SUCCESS_COLOR);

				} else if (!result.isSuccessful()) {

					g2.setColor(FAILED_COLOR);

				} else {

					g2.setColor(NORMAL_COLOR);
				}

				// Draw actual performance bar
				if (barWidth > 0) {

					g2.fillRoundRect(startX, y, barWidth, barHeight, 8, 8);
				}

				// Display metric value
				g2.setColor(Color.WHITE);

				g2.setFont(new Font("SansSerif", Font.BOLD, 12));

				g2.drawString(formatMetricValue(value, metric), startX + availableWidth + 10, y + barHeight / 2 + 4);
			}

			// Chart explanation
			String explanation;

			if (metric == 6) {

				explanation = "Higher routing completion is better.";

			} else if (metric == 0 || metric == 1 || metric == 2 || metric == 3) {

				explanation = "Lower is better for complete, " + "valid designs.";

			} else {

				explanation = "Lower is better. " + "Invalid designs cannot win.";
			}

			g2.setFont(new Font("SansSerif", Font.PLAIN, 11));

			g2.setColor(new Color(203, 213, 225));

			g2.drawString(explanation, 15, getHeight() - 15);

			g2.dispose();
		}
	}

	// Create bottom toolbar
	private JPanel createFooterPanel() {

		JPanel panel = new JPanel(new BorderLayout(10, 5));

		panel.setBackground(PANEL_COLOR);

		panel.setBorder(BorderFactory.createEmptyBorder(8, 15, 8, 15));

		JPanel legendPanel = new JPanel();

		legendPanel.setBackground(PANEL_COLOR);

		legendPanel.add(createLegendLabel("Winner", SUCCESS_COLOR));

		legendPanel.add(createLegendLabel("Successful", NORMAL_COLOR));

		legendPanel.add(createLegendLabel("Disqualified", FAILED_COLOR));

		panel.add(legendPanel, BorderLayout.WEST);

		JButton closeButton = new JButton("Close");

		closeButton.addActionListener(e -> dispose());

		panel.add(closeButton, BorderLayout.EAST);

		return panel;
	}

	// Create legend text
	private JLabel createLegendLabel(String text, Color color) {

		JLabel label = new JLabel("  " + text + "  ");

		label.setForeground(color);

		label.setFont(new Font("SansSerif", Font.BOLD, 12));

		return label;
	}

	// Open benchmark window safely
	public static void showWindow(ArrayList<BenchmarkResult> results) {

		Runnable openWindow = () -> {

			BenchmarkWindow window = new BenchmarkWindow(results);

			window.setVisible(true);
		};

		if (SwingUtilities.isEventDispatchThread()) {

			openWindow.run();

		} else {

			SwingUtilities.invokeLater(openWindow);
		}
	}
}
