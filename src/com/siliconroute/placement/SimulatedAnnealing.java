
package com.siliconroute.placement;

import java.awt.Point;
import java.util.ArrayList;
import java.util.Random;

import com.siliconroute.model.ChipComponent;
import com.siliconroute.model.Net;

import com.siliconroute.analysis.DesignRuleChecker;
import com.siliconroute.analysis.NetlistAnalyzer;
import com.siliconroute.analysis.CongestionAnalyzer;

import com.siliconroute.routing.AStarRouter;

public class SimulatedAnnealing {

	// Algorithm settings
	private static final double INITIAL_TEMPERATURE = 100.0;
	private static final double COOLING_RATE = 0.995;
	private static final double MIN_TEMPERATURE = 0.1;
	private static final int MAX_ITERATIONS = 2000;

	private static final double UNROUTED_PENALTY = 10000.0;
	private static final double CONGESTION_WEIGHT = 2.0;

	// Main optimization method
	public static ArrayList<ChipComponent> optimize(ArrayList<ChipComponent> initialComponents, int chipWidth,
			int chipHeight) {

		// Handle empty or invalid layouts
		if (initialComponents.isEmpty() || !isValidPlacement(initialComponents, chipWidth, chipHeight)) {

			return copyComponents(initialComponents);
		}

		// Fixed seed for reproducible experiments
		Random random = new Random(42);

		// Create current and best solutions
		ArrayList<ChipComponent> current = copyComponents(initialComponents);

		ArrayList<ChipComponent> best = copyComponents(current);

		double currentCost = calculateCost(current, chipWidth, chipHeight);

		double bestCost = currentCost;

		double temperature = INITIAL_TEMPERATURE;

		int iteration = 0;
		int acceptedMoves = 0;
		int improvements = 0;

		System.out.println();
		System.out.println("=== SIMULATED ANNEALING STARTED ===");

		System.out.println("Initial Cost: " + currentCost);

		// Main optimization loop
		while (temperature > MIN_TEMPERATURE && iteration < MAX_ITERATIONS) {

			iteration++;

			// Create a candidate solution
			ArrayList<ChipComponent> candidate = copyComponents(current);

			// Randomly select a component
			int index = random.nextInt(candidate.size());

			ChipComponent selected = candidate.get(index);

			// Movement range decreases with temperature
			int moveRange = Math.max(1, (int) (temperature / 5));

			// Generate random movement
			int dx = random.nextInt(2 * moveRange + 1) - moveRange;

			int dy = random.nextInt(2 * moveRange + 1) - moveRange;

			int newX = selected.getX() + dx;
			int newY = selected.getY() + dy;

			// Create the moved component
			ChipComponent moved = new ChipComponent(selected.getName(), selected.getWidth(), selected.getHeight(), newX,
					newY);

			candidate.set(index, moved);

			// Reject invalid placements
			if (!isValidPlacement(candidate, chipWidth, chipHeight)) {

				temperature *= COOLING_RATE;
				continue;
			}

			// Calculate candidate cost
			double candidateCost = calculateCost(candidate, chipWidth, chipHeight);

			// Difference between new and current cost
			double delta = candidateCost - currentCost;

			// Accept better solutions
			// Sometimes accept worse solutions
			if (delta <= 0 || random.nextDouble() < Math.exp(-delta / temperature)) {

				current = candidate;
				currentCost = candidateCost;

				acceptedMoves++;

				// Save the best solution discovered
				if (currentCost < bestCost) {

					best = copyComponents(current);
					bestCost = currentCost;

					improvements++;
				}
			}

			// Gradually reduce temperature
			temperature *= COOLING_RATE;
		}

		// Display optimization results
		System.out.println("Iterations: " + iteration);

		System.out.println("Accepted Moves: " + acceptedMoves);

		System.out.println("Best Cost Improvements: " + improvements);

		System.out.println("Final Temperature: " + temperature);

		System.out.println("Best Cost: " + bestCost);

		System.out.println("=== OPTIMIZATION COMPLETED ===");

		return best;
	}

	// Calculate the cost of a placement
	public static double calculateCost(ArrayList<ChipComponent> components, int chipWidth, int chipHeight) {

		// Invalid placements have infinite cost
		if (!isValidPlacement(components, chipWidth, chipHeight)) {

			return Double.POSITIVE_INFINITY;
		}

		ArrayList<Net> nets = NetlistAnalyzer.createNetlist(components);

		int routedNets = 0;
		int routedLength = 0;

		// Evaluate A* routing
		for (Net net : nets) {

			ArrayList<Point> path = AStarRouter.route(net, chipWidth, chipHeight, components);

			if (!path.isEmpty()) {

				routedNets++;
				routedLength += path.size() - 1;
			}
		}

		// Count missing connections
		int unroutedNets = nets.size() - routedNets;

		// Calculate congestion
		int[][] congestion = CongestionAnalyzer.calculateCongestion(chipWidth, chipHeight, components);

		int congestedCells = CongestionAnalyzer.countCongestedCells(congestion);

		// Combined optimization cost
		double cost = routedLength + CONGESTION_WEIGHT * congestedCells + UNROUTED_PENALTY * unroutedNets;

		return cost;
	}

	// Check whether placement is valid
	private static boolean isValidPlacement(ArrayList<ChipComponent> components, int chipWidth, int chipHeight) {

		// Check chip boundaries
		for (ChipComponent c : components) {

			if (!DesignRuleChecker.isInsideChip(c, chipWidth, chipHeight)) {

				return false;
			}
		}

		// Check component overlaps
		for (int i = 0; i < components.size(); i++) {

			for (int j = i + 1; j < components.size(); j++) {

				if (DesignRuleChecker.isOverlapping(components.get(i), components.get(j))) {

					return false;
				}
			}
		}

		return true;
	}

	// Create independent copies of components
	private static ArrayList<ChipComponent> copyComponents(ArrayList<ChipComponent> original) {

		ArrayList<ChipComponent> copy = new ArrayList<>();

		for (ChipComponent c : original) {

			copy.add(new ChipComponent(c.getName(), c.getWidth(), c.getHeight(), c.getX(), c.getY()));
		}

		return copy;
	}
}
