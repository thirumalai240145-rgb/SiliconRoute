
package com.siliconroute.analysis;

import java.awt.Point;
import java.util.ArrayList;
import java.util.Comparator;

import com.siliconroute.model.BenchmarkResult;
import com.siliconroute.model.ChipComponent;
import com.siliconroute.model.Net;
import com.siliconroute.placement.AutoPlacer;
import com.siliconroute.placement.SimulatedAnnealing;
import com.siliconroute.routing.AStarRouter;

public class BenchmarkEngine {

	// Expected hardware design
	private static final int EXPECTED_COMPONENTS = 4;
	private static final int EXPECTED_NETS = 5;

	// Optimization cost weights
	private static final double CONGESTION_WEIGHT = 2.0;
	private static final double UNROUTED_PENALTY = 10000.0;

	// Create fresh hardware components
	private static ArrayList<ChipComponent> createComponents() {

		ArrayList<ChipComponent> components = new ArrayList<>();

		components.add(new ChipComponent("ALU", 30, 20, 0, 0));

		components.add(new ChipComponent("SRAM", 40, 30, 0, 0));

		components.add(new ChipComponent("Control Unit", 25, 20, 0, 0));

		components.add(new ChipComponent("Registers", 20, 15, 0, 0));

		return components;
	}

	// Execute a standard placement strategy
	private static ArrayList<ChipComponent> createPlacement(String algorithm, int chipWidth, int chipHeight) {

		ArrayList<ChipComponent> requests = createComponents();

		ArrayList<ChipComponent> placedComponents = new ArrayList<>();

		// Largest First
		if (algorithm.equals("Largest First")) {

			requests.sort(Comparator.comparingInt(ChipComponent::calculateArea).reversed());
		}

		// Smallest First
		else if (algorithm.equals("Smallest First")) {

			requests.sort(Comparator.comparingInt(ChipComponent::calculateArea));
		}

		// Place every hardware component
		for (ChipComponent request : requests) {

			ChipComponent placed = AutoPlacer.placeComponent(request.getName(), request.getWidth(), request.getHeight(),
					chipWidth, chipHeight, placedComponents);

			if (placed != null) {

				placedComponents.add(placed);
			}
		}

		return placedComponents;
	}

	// Count placement violations
	private static int countViolations(ArrayList<ChipComponent> components, int chipWidth, int chipHeight) {

		int violations = 0;

		// Check chip boundaries
		for (ChipComponent component : components) {

			if (!DesignRuleChecker.isInsideChip(component, chipWidth, chipHeight)) {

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

		return violations;
	}

	// Execute and evaluate one algorithm
	public static BenchmarkResult runBenchmark(String algorithm, int chipWidth, int chipHeight) {

		if (chipWidth <= 0 || chipHeight <= 0) {

			throw new IllegalArgumentException("Chip dimensions must be positive.");
		}

		// Start performance timer
		long startTime = System.nanoTime();

		ArrayList<ChipComponent> components;

		// Execute Simulated Annealing
		if (algorithm.equals("Simulated Annealing")) {

			// Use Largest First as initial placement
			ArrayList<ChipComponent> initialPlacement = createPlacement("Largest First", chipWidth, chipHeight);

			if (initialPlacement.size() == EXPECTED_COMPONENTS) {

				components = SimulatedAnnealing.optimize(initialPlacement, chipWidth, chipHeight);

			} else {

				components = initialPlacement;
			}
		}

		// Execute standard placement strategies
		else if (algorithm.equals("Original Order") || algorithm.equals("Largest First")
				|| algorithm.equals("Smallest First")) {

			components = createPlacement(algorithm, chipWidth, chipHeight);
		}

		else {

			throw new IllegalArgumentException("Unknown algorithm: " + algorithm);
		}

		// Check placement validity
		int violations = countViolations(components, chipWidth, chipHeight);

		// Generate the netlist
		ArrayList<Net> nets = NetlistAnalyzer.createNetlist(components);

		// Calculate estimated wire length
		double estimatedWireLength = NetlistAnalyzer.calculateTotalWireLength(nets);

		// Routing statistics
		int routedNets = 0;
		int routedLength = 0;

		// Create routing congestion grid
		int[][] congestionGrid = new int[chipWidth][chipHeight];

		// Route every net
		for (Net net : nets) {

			ArrayList<Point> path = AStarRouter.route(net, chipWidth, chipHeight, components);

			// Check successful routing
			if (!path.isEmpty()) {

				routedNets++;

				routedLength += path.size() - 1;

				// Record every occupied routing cell
				for (Point point : path) {

					if (point.x >= 0 && point.x < chipWidth && point.y >= 0 && point.y < chipHeight) {

						congestionGrid[point.x][point.y]++;
					}
				}
			}
		}

		// Congestion statistics
		int congestedCells = 0;
		int maxCongestion = 0;

		// Analyze routing grid
		for (int x = 0; x < chipWidth; x++) {

			for (int y = 0; y < chipHeight; y++) {

				int usage = congestionGrid[x][y];

				// More than one net uses this cell
				if (usage > 1) {

					congestedCells++;
				}

				// Record maximum congestion
				if (usage > maxCongestion) {

					maxCongestion = usage;
				}
			}
		}

		// Calculate number of unrouted nets
		int unroutedNets = Math.max(0, EXPECTED_NETS - routedNets);

		// Calculate combined optimization cost
		double cost = routedLength + CONGESTION_WEIGHT * congestedCells + UNROUTED_PENALTY * unroutedNets;

		// Stop performance timer
		long endTime = System.nanoTime();

		// Convert nanoseconds into seconds
		double executionTime = (endTime - startTime) / 1_000_000_000.0;

		// Store the complete benchmark result
		return new BenchmarkResult(algorithm, components.size(), EXPECTED_COMPONENTS, violations, estimatedWireLength,
				routedLength, routedNets, EXPECTED_NETS, congestedCells, maxCongestion, cost, executionTime);
	}

	// Execute all four placement algorithms
	public static ArrayList<BenchmarkResult> runAllBenchmarks(int chipWidth, int chipHeight) {

		ArrayList<BenchmarkResult> results = new ArrayList<>();

		String[] algorithms = { "Original Order", "Largest First", "Smallest First", "Simulated Annealing" };

		// Execute each algorithm independently
		for (String algorithm : algorithms) {

			BenchmarkResult result = runBenchmark(algorithm, chipWidth, chipHeight);

			results.add(result);
		}

		return results;
	}

	// Rank all benchmark results
	public static ArrayList<BenchmarkResult> rankResults(ArrayList<BenchmarkResult> results) {

		// Copy results to preserve original order
		ArrayList<BenchmarkResult> rankedResults = new ArrayList<>(results);

		rankedResults.sort(

				// Successful designs come first
				Comparator.comparing((BenchmarkResult result) -> !result.isSuccessful())

						// Lower cost is better
						.thenComparingDouble(BenchmarkResult::getCost)

						// Lower execution time breaks ties
						.thenComparingDouble(BenchmarkResult::getExecutionTime));

		return rankedResults;
	}

	// Identify the best successful algorithm
	public static BenchmarkResult findWinner(ArrayList<BenchmarkResult> results) {

		ArrayList<BenchmarkResult> rankedResults = rankResults(results);

		for (BenchmarkResult result : rankedResults) {

			if (result.isSuccessful()) {

				return result;
			}
		}

		// No valid winner available
		return null;
	}

	// Print all benchmark results
	public static void printResults(ArrayList<BenchmarkResult> results) {

		System.out.println();
		System.out.println("=== ALGORITHM BATTLE RESULTS ===");

		ArrayList<BenchmarkResult> rankedResults = rankResults(results);

		int rank = 1;

		for (BenchmarkResult result : rankedResults) {

			System.out.println();

			if (result.isSuccessful()) {

				System.out.println("Rank: " + rank);
				rank++;

			} else {

				System.out.println("Rank: Disqualified");
			}

			System.out.println(result);
		}

		// Display winner
		BenchmarkResult winner = findWinner(results);

		System.out.println();

		if (winner != null) {

			System.out.println("WINNER: " + winner.getAlgorithmName());

			System.out.printf("Best Cost: %.2f%n", winner.getCost());

		} else {

			System.out.println("No successful algorithm found.");
		}
	}
}
