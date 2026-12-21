
package com.siliconroute.analysis;

import java.awt.Point;
import java.util.ArrayList;

import com.siliconroute.model.ChipComponent;
import com.siliconroute.model.Net;
import com.siliconroute.routing.AStarRouter;

public class CongestionAnalyzer {

	// Create the congestion grid
	public static int[][] calculateCongestion(int chipWidth, int chipHeight, ArrayList<ChipComponent> components) {

		int[][] congestion = new int[chipWidth][chipHeight];

		// Create the netlist
		ArrayList<Net> nets = NetlistAnalyzer.createNetlist(components);

		// Analyse every electrical connection
		for (Net net : nets) {

			ArrayList<Point> path = AStarRouter.route(net, chipWidth, chipHeight, components);

			// Count routing usage at each location
			for (Point point : path) {

				int x = point.x;
				int y = point.y;

				if (x >= 0 && x < chipWidth && y >= 0 && y < chipHeight) {

					congestion[x][y]++;
				}
			}
		}

		return congestion;
	}

	// Find the maximum congestion value
	public static int getMaxCongestion(int[][] congestion) {

		int max = 0;

		for (int x = 0; x < congestion.length; x++) {

			for (int y = 0; y < congestion[x].length; y++) {

				if (congestion[x][y] > max) {

					max = congestion[x][y];
				}
			}
		}

		return max;
	}

	// Count shared routing locations
	public static int countCongestedCells(int[][] congestion) {

		int count = 0;

		for (int x = 0; x < congestion.length; x++) {

			for (int y = 0; y < congestion[x].length; y++) {

				if (congestion[x][y] >= 2) {

					count++;
				}
			}
		}

		return count;
	}

	// Count all used routing locations
	public static int countUsedCells(int[][] congestion) {

		int count = 0;

		for (int x = 0; x < congestion.length; x++) {

			for (int y = 0; y < congestion[x].length; y++) {

				if (congestion[x][y] > 0) {

					count++;
				}
			}
		}

		return count;
	}

	// Calculate percentage of used grid locations
	public static double calculateRoutingUtilization(int[][] congestion) {

		if (congestion.length == 0 || congestion[0].length == 0) {

			return 0.0;
		}

		int totalCells = congestion.length * congestion[0].length;

		int usedCells = countUsedCells(congestion);

		return (usedCells * 100.0) / totalCells;
	}
}
