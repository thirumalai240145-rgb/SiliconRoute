package com.siliconroute.ui;

import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.Dimension;
import java.awt.GridLayout;
import java.awt.Point;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

import javax.swing.BorderFactory;
import javax.swing.JButton;
import javax.swing.JCheckBox;
import javax.swing.JComboBox;
import javax.swing.JFrame;
import javax.swing.JLabel;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JProgressBar;
import javax.swing.JScrollPane;
import javax.swing.SwingUtilities;
import javax.swing.SwingWorker;

import com.siliconroute.analysis.BenchmarkEngine;
import com.siliconroute.analysis.CongestionAnalyzer;
import com.siliconroute.analysis.DesignRuleChecker;
import com.siliconroute.analysis.NetlistAnalyzer;
import com.siliconroute.model.BenchmarkResult;
import com.siliconroute.model.ChipComponent;
import com.siliconroute.model.Net;
import com.siliconroute.placement.AutoPlacer;
import com.siliconroute.placement.SimulatedAnnealing;
import com.siliconroute.routing.AStarRouter;

public class Dashboard extends JFrame {

	private final int chipWidth = 100;
	private final int chipHeight = 80;

	private final Color SUCCESS_COLOR = new Color(0, 150, 70);

	private ArrayList<ChipComponent> components = new ArrayList<>();

	private ChipVisualizer visualizer;

	// Chip analysis labels
	private JLabel componentLabel = new JLabel();
	private JLabel areaLabel = new JLabel();
	private JLabel freeAreaLabel = new JLabel();
	private JLabel utilizationLabel = new JLabel();
	private JLabel violationLabel = new JLabel();

	// Routing analysis labels
	private JLabel netLabel = new JLabel();
	private JLabel wireLengthLabel = new JLabel();
	private JLabel routedNetLabel = new JLabel();
	private JLabel routedLengthLabel = new JLabel();
	private JLabel routingStatusLabel = new JLabel();

	// Congestion analysis labels
	private JLabel maxCongestionLabel = new JLabel();
	private JLabel congestedCellsLabel = new JLabel();
	private JLabel usedRoutingCellsLabel = new JLabel();
	private JLabel routingUtilizationLabel = new JLabel();
	private JLabel congestionStatusLabel = new JLabel();

	// Validation labels
	private JLabel placementStatusLabel = new JLabel();
	private JLabel overallStatusLabel = new JLabel();

	// Optimization analysis labels
	private JLabel initialCostLabel = new JLabel();
	private JLabel bestCostLabel = new JLabel();
	private JLabel improvementLabel = new JLabel();
	private JLabel executionTimeLabel = new JLabel();
	private JLabel optimizationStatusLabel = new JLabel();

	// Toolbar controls
	private JComboBox<String> strategy = new JComboBox<>(
			new String[] { "Original Order", "Largest First", "Smallest First", "Simulated Annealing" });

	private JButton placeButton = new JButton("Auto Place");

	private JButton validateButton = new JButton("Validate");

	private JButton resetButton = new JButton("Reset");

	// Day 11: Algorithm Battle button
	private JButton battleButton = new JButton("Algorithm Battle");

	private JCheckBox heatmapCheckBox = new JCheckBox("Heatmap", true);

	private JProgressBar progressBar = new JProgressBar(0, 100);

	// Constructor
	public Dashboard() {

		setTitle("SiliconRoute V11");

		setDefaultCloseOperation(JFrame.EXIT_ON_CLOSE);

		setLayout(new BorderLayout(10, 10));

		// Top toolbar
		JPanel toolbar = new JPanel();

		toolbar.add(strategy);
		toolbar.add(placeButton);
		toolbar.add(validateButton);
		toolbar.add(resetButton);
		toolbar.add(battleButton);
		toolbar.add(heatmapCheckBox);

		add(toolbar, BorderLayout.NORTH);

		// Chip visualization
		visualizer = new ChipVisualizer(chipWidth, chipHeight, components);

		visualizer.setShowHeatmap(true);

		add(visualizer, BorderLayout.CENTER);

		// Statistics panel
		JPanel statsPanel = new JPanel();

		statsPanel.setLayout(new GridLayout(0, 1, 5, 5));

		statsPanel.setBorder(BorderFactory.createEmptyBorder(15, 10, 15, 10));

		// Chip analysis
		statsPanel.add(new JLabel("CHIP ANALYSIS"));

		statsPanel.add(new JLabel("Chip Size: 100 x 80 um"));

		statsPanel.add(componentLabel);
		statsPanel.add(areaLabel);
		statsPanel.add(freeAreaLabel);
		statsPanel.add(utilizationLabel);
		statsPanel.add(violationLabel);

		// Routing analysis
		statsPanel.add(netLabel);
		statsPanel.add(wireLengthLabel);
		statsPanel.add(routedNetLabel);
		statsPanel.add(routedLengthLabel);
		statsPanel.add(routingStatusLabel);

		// Congestion analysis
		statsPanel.add(new JLabel("CONGESTION ANALYSIS"));

		statsPanel.add(maxCongestionLabel);
		statsPanel.add(congestedCellsLabel);
		statsPanel.add(usedRoutingCellsLabel);
		statsPanel.add(routingUtilizationLabel);
		statsPanel.add(congestionStatusLabel);

		// Validation results
		statsPanel.add(placementStatusLabel);
		statsPanel.add(overallStatusLabel);

		// Optimization analysis
		statsPanel.add(new JLabel("OPTIMIZATION ANALYSIS"));

		statsPanel.add(initialCostLabel);
		statsPanel.add(bestCostLabel);
		statsPanel.add(improvementLabel);
		statsPanel.add(executionTimeLabel);
		statsPanel.add(optimizationStatusLabel);

		// Scrollable statistics panel
		JScrollPane scrollPane = new JScrollPane(statsPanel);

		scrollPane.setPreferredSize(new Dimension(310, 650));

		scrollPane.getVerticalScrollBar().setUnitIncrement(16);

		add(scrollPane, BorderLayout.EAST);

		// Bottom progress bar
		progressBar.setStringPainted(true);
		progressBar.setValue(0);
		progressBar.setString("Ready");

		progressBar.setPreferredSize(new Dimension(100, 25));

		add(progressBar, BorderLayout.SOUTH);

		// Button actions
		placeButton.addActionListener(e -> autoPlace());

		validateButton.addActionListener(e -> updateStatistics());

		resetButton.addActionListener(e -> resetLayout());

		// Day 11: Start Algorithm Battle
		battleButton.addActionListener(e -> startBenchmark());

		heatmapCheckBox.addActionListener(e -> {

			visualizer.setShowHeatmap(heatmapCheckBox.isSelected());

			visualizer.repaint();
		});

		resetOptimizationStatistics();

		updateStatistics();

		pack();

		setLocationRelativeTo(null);

		setVisible(true);
	}

	// Create hardware components
	private ArrayList<ChipComponent> createRequests() {

		ArrayList<ChipComponent> requests = new ArrayList<>();

		requests.add(new ChipComponent("ALU", 30, 20, 0, 0));

		requests.add(new ChipComponent("SRAM", 40, 30, 0, 0));

		requests.add(new ChipComponent("Control Unit", 25, 20, 0, 0));

		requests.add(new ChipComponent("Registers", 20, 15, 0, 0));

		return requests;
	}

	// Generate an initial placement
	private ArrayList<ChipComponent> generatePlacement(int selected) {

		ArrayList<ChipComponent> requests = createRequests();

		ArrayList<ChipComponent> placedComponents = new ArrayList<>();

		// Largest First
		if (selected == 1 || selected == 3) {

			requests.sort(Comparator.comparingInt(ChipComponent::calculateArea).reversed());
		}

		// Smallest First
		else if (selected == 2) {

			requests.sort(Comparator.comparingInt(ChipComponent::calculateArea));
		}

		// Place every component
		for (ChipComponent request : requests) {

			ChipComponent placed = AutoPlacer.placeComponent(request.getName(), request.getWidth(), request.getHeight(),
					chipWidth, chipHeight, placedComponents);

			if (placed != null) {

				placedComponents.add(placed);
			}
		}

		return placedComponents;
	}

	// Automatic placement
	private void autoPlace() {

		resetOptimizationStatistics();

		int selected = strategy.getSelectedIndex();

		// Generate the initial placement
		ArrayList<ChipComponent> initialPlacement = generatePlacement(selected);

		// Preserve the original ArrayList reference
		components.clear();
		components.addAll(initialPlacement);

		visualizer.repaint();

		updateStatistics();

		// Simulated Annealing
		if (selected == 3) {

			if (initialPlacement.size() != 4) {

				optimizationStatusLabel.setText("Optimization: FAILED");

				optimizationStatusLabel.setForeground(Color.RED);

				progressBar.setString("Initial placement failed");

				return;
			}

			startOptimization(initialPlacement);

		} else {

			progressBar.setValue(100);

			progressBar.setString("Placement completed");
		}
	}

	// Background optimization
	private void startOptimization(ArrayList<ChipComponent> initialPlacement) {

		setControlsEnabled(false);

		progressBar.setIndeterminate(true);

		progressBar.setString("Running Simulated Annealing...");

		optimizationStatusLabel.setText("Optimization: RUNNING");

		optimizationStatusLabel.setForeground(new Color(230, 120, 0));

		SwingWorker<ArrayList<ChipComponent>, Void> worker = new SwingWorker<ArrayList<ChipComponent>, Void>() {

			private double initialCost;
			private double bestCost;
			private double executionTime;

			// Runs on a background thread
			@Override
			protected ArrayList<ChipComponent> doInBackground() {

				long startTime = System.nanoTime();

				initialCost = SimulatedAnnealing.calculateCost(initialPlacement, chipWidth, chipHeight);

				ArrayList<ChipComponent> optimized = SimulatedAnnealing.optimize(initialPlacement, chipWidth,
						chipHeight);

				bestCost = SimulatedAnnealing.calculateCost(optimized, chipWidth, chipHeight);

				long endTime = System.nanoTime();

				executionTime = (endTime - startTime) / 1_000_000_000.0;

				return optimized;
			}

			// Runs on the Swing event thread
			@Override
			protected void done() {

				try {

					ArrayList<ChipComponent> optimized = get();

					// Update the displayed layout
					components.clear();

					components.addAll(optimized);

					visualizer.repaint();

					updateStatistics();

					double improvement = 0.0;

					if (initialCost > 0 && Double.isFinite(initialCost) && Double.isFinite(bestCost)) {

						improvement = (initialCost - bestCost) / initialCost * 100.0;
					}

					initialCostLabel.setText(String.format("Initial Cost: %.2f", initialCost));

					bestCostLabel.setText(String.format("Best Cost: %.2f", bestCost));

					improvementLabel.setText(String.format("Improvement: %.2f%%", improvement));

					executionTimeLabel.setText(String.format("Execution Time: %.3f s", executionTime));

					optimizationStatusLabel.setText("Optimization: COMPLETE");

					optimizationStatusLabel.setForeground(SUCCESS_COLOR);

					progressBar.setIndeterminate(false);

					progressBar.setValue(100);

					progressBar.setString("Optimization completed");

					// Print results in Eclipse Console
					System.out.println();

					System.out.println("=== OPTIMIZATION SUMMARY ===");

					System.out.printf("Initial Cost: %.2f%n", initialCost);

					System.out.printf("Best Cost: %.2f%n", bestCost);

					System.out.printf("Improvement: %.2f%%%n", improvement);

					System.out.printf("Execution Time: %.3f seconds%n", executionTime);

				} catch (Exception ex) {

					optimizationStatusLabel.setText("Optimization: FAILED");

					optimizationStatusLabel.setForeground(Color.RED);

					progressBar.setIndeterminate(false);

					progressBar.setValue(0);

					progressBar.setString("Optimization failed");

					ex.printStackTrace();

					JOptionPane.showMessageDialog(Dashboard.this, ex.toString(), "Optimization Error",
							JOptionPane.ERROR_MESSAGE);

				} finally {

					setControlsEnabled(true);
				}
			}
		};

		// Start the background worker
		worker.execute();
	}

	// ==========================================
	// DAY 11: ALGORITHM BATTLE AND BENCHMARKING
	// ==========================================

	private void startBenchmark() {

		// Disable controls during benchmarking
		setControlsEnabled(false);

		// Initialize progress bar
		progressBar.setIndeterminate(false);

		progressBar.setValue(0);

		progressBar.setString("Starting Algorithm Battle...");

		SwingWorker<ArrayList<BenchmarkResult>, String> worker = new SwingWorker<ArrayList<BenchmarkResult>, String>() {

			// Execute algorithms in the background
			@Override
			protected ArrayList<BenchmarkResult> doInBackground() {

				String[] algorithms = {

						"Original Order", "Largest First", "Smallest First", "Simulated Annealing" };

				ArrayList<BenchmarkResult> results = new ArrayList<>();

				// Execute all four algorithms
				for (int i = 0; i < algorithms.length; i++) {

					// Report current algorithm
					publish("Running " + algorithms[i] + "...");

					// Execute benchmark
					results.add(BenchmarkEngine.runBenchmark(algorithms[i], chipWidth, chipHeight));

					// Calculate progress percentage
					setProgress((i + 1) * 100 / algorithms.length);
				}

				return results;
			}

			// Update progress messages on GUI thread
			@Override
			protected void process(List<String> messages) {

				if (!isDone() && !messages.isEmpty()) {

					progressBar.setString(messages.get(messages.size() - 1) + " (" + getProgress() + "%)");
				}
			}

			// Execute after benchmarking completes
			@Override
			protected void done() {

				try {

					// Retrieve benchmark results
					ArrayList<BenchmarkResult> results = get();

					// Print results in Eclipse Console
					BenchmarkEngine.printResults(results);

					// Complete progress bar
					progressBar.setValue(100);

					progressBar.setString("Benchmarking completed - 100%");

					// Open graphical comparison window
					BenchmarkWindow.showWindow(results);

				} catch (Exception ex) {

					progressBar.setValue(0);

					progressBar.setString("Benchmarking failed");

					ex.printStackTrace();

					JOptionPane.showMessageDialog(Dashboard.this, ex.toString(), "Benchmark Error",
							JOptionPane.ERROR_MESSAGE);

				} finally {

					// Restore toolbar controls
					setControlsEnabled(true);
				}
			}
		};

		// Listen for progress changes
		worker.addPropertyChangeListener(event -> {

			if ("progress".equals(event.getPropertyName()) && !worker.isDone()) {

				int percent = (Integer) event.getNewValue();

				progressBar.setValue(percent);

				progressBar.setString("Benchmarking - " + percent + "%");
			}
		});

		// Start background benchmarking
		worker.execute();
	}

	// Enable or disable toolbar controls
	private void setControlsEnabled(boolean enabled) {

		strategy.setEnabled(enabled);

		placeButton.setEnabled(enabled);

		validateButton.setEnabled(enabled);

		resetButton.setEnabled(enabled);

		battleButton.setEnabled(enabled);

		heatmapCheckBox.setEnabled(enabled);
	}

	// Calculate live chip statistics
	private void updateStatistics() {

		int occupiedArea = 0;

		int violations = 0;

		int totalArea = chipWidth * chipHeight;

		// Check chip boundaries
		for (ChipComponent c : components) {

			occupiedArea += c.calculateArea();

			if (!DesignRuleChecker.isInsideChip(c, chipWidth, chipHeight)) {

				violations++;
			}
		}

		// Check component overlaps
		for (int i = 0; i < components.size(); i++) {

			for (int j = i + 1; j < components.size(); j++) {

				if (DesignRuleChecker.isOverlapping(components.get(i), components.get(j))) {

					violations++;
				}
			}
		}

		double utilization = occupiedArea * 100.0 / totalArea;

		componentLabel.setText("Components: " + components.size() + "/4");

		areaLabel.setText("Occupied Area: " + occupiedArea + " um^2");

		freeAreaLabel.setText("Free Area: " + (totalArea - occupiedArea) + " um^2");

		utilizationLabel.setText(String.format("Utilization: %.2f%%", utilization));

		violationLabel.setText("Violations: " + violations);

		// Netlist analysis
		ArrayList<Net> nets = NetlistAnalyzer.createNetlist(components);

		double totalWireLength = NetlistAnalyzer.calculateTotalWireLength(nets);

		netLabel.setText("Nets: " + nets.size() + "/5");

		wireLengthLabel.setText(String.format("Wire Length: %.2f um", totalWireLength));

		// A* routing analysis
		int routedNets = 0;

		int routedLength = 0;

		for (Net net : nets) {

			ArrayList<Point> path = AStarRouter.route(net, chipWidth, chipHeight, components);

			if (!path.isEmpty()) {

				routedNets++;

				routedLength += path.size() - 1;
			}
		}

		routedNetLabel.setText("Routed Nets: " + routedNets + "/5");

		routedLengthLabel.setText("Routed Length: " + routedLength + " um");

		// Routing status
		if (components.isEmpty()) {

			routingStatusLabel.setText("Routing: EMPTY");

			routingStatusLabel.setForeground(Color.GRAY);

		} else if (routedNets == 5) {

			routingStatusLabel.setText("Routing: SUCCESS");

			routingStatusLabel.setForeground(SUCCESS_COLOR);

		} else {

			routingStatusLabel.setText("Routing: INCOMPLETE");

			routingStatusLabel.setForeground(Color.RED);
		}

		// Congestion analysis
		int[][] congestion = CongestionAnalyzer.calculateCongestion(chipWidth, chipHeight, components);

		int maxCongestion = CongestionAnalyzer.getMaxCongestion(congestion);

		int congestedCells = CongestionAnalyzer.countCongestedCells(congestion);

		int usedCells = CongestionAnalyzer.countUsedCells(congestion);

		double routingUtilization = usedCells * 100.0 / totalArea;

		maxCongestionLabel.setText("Maximum Congestion: " + maxCongestion);

		congestedCellsLabel.setText("Congested Cells: " + congestedCells);

		usedRoutingCellsLabel.setText("Used Routing Cells: " + usedCells + "/" + totalArea);

		routingUtilizationLabel.setText(String.format("Routing Utilization: %.2f%%", routingUtilization));

		// Congestion classification
		if (maxCongestion == 0) {

			congestionStatusLabel.setText("Congestion: NONE");

			congestionStatusLabel.setForeground(Color.GRAY);

		} else if (maxCongestion == 1) {

			congestionStatusLabel.setText("Congestion: LOW");

			congestionStatusLabel.setForeground(SUCCESS_COLOR);

		} else if (maxCongestion == 2) {

			congestionStatusLabel.setText("Congestion: MODERATE");

			congestionStatusLabel.setForeground(new Color(180, 140, 0));

		} else if (maxCongestion == 3) {

			congestionStatusLabel.setText("Congestion: HIGH");

			congestionStatusLabel.setForeground(new Color(230, 100, 0));

		} else {

			congestionStatusLabel.setText("Congestion: CRITICAL");

			congestionStatusLabel.setForeground(Color.RED);
		}

		// Placement validation
		boolean placementPassed = violations == 0 && components.size() == 4;

		if (components.isEmpty()) {

			placementStatusLabel.setText("Placement: EMPTY");

			placementStatusLabel.setForeground(Color.GRAY);

		} else if (placementPassed) {

			placementStatusLabel.setText("Placement: PASSED");

			placementStatusLabel.setForeground(SUCCESS_COLOR);

		} else {

			placementStatusLabel.setText("Placement: FAILED");

			placementStatusLabel.setForeground(Color.RED);
		}

		// Overall validation
		if (components.isEmpty()) {

			overallStatusLabel.setText("Overall: EMPTY");

			overallStatusLabel.setForeground(Color.GRAY);

		} else if (!placementPassed) {

			overallStatusLabel.setText("Overall: FAILED");

			overallStatusLabel.setForeground(Color.RED);

		} else if (routedNets != 5) {

			overallStatusLabel.setText("Overall: INCOMPLETE");

			overallStatusLabel.setForeground(Color.RED);

		} else {

			overallStatusLabel.setText("Overall: PASSED");

			overallStatusLabel.setForeground(SUCCESS_COLOR);
		}
	}

	// Reset optimization statistics
	private void resetOptimizationStatistics() {

		initialCostLabel.setText("Initial Cost: --");

		bestCostLabel.setText("Best Cost: --");

		improvementLabel.setText("Improvement: --");

		executionTimeLabel.setText("Execution Time: --");

		optimizationStatusLabel.setText("Optimization: READY");

		optimizationStatusLabel.setForeground(Color.GRAY);
	}

	// Reset chip layout
	private void resetLayout() {

		components.clear();

		visualizer.repaint();

		updateStatistics();

		resetOptimizationStatistics();

		progressBar.setIndeterminate(false);

		progressBar.setValue(0);

		progressBar.setString("Ready");
	}

	// Launch dashboard
	public static void launch() {

		SwingUtilities.invokeLater(() -> new Dashboard());
	}
}