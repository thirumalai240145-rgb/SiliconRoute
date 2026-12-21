package com.siliconroute.core;

import com.siliconroute.ui.Dashboard;

public class Main {

	public static void main(String[] args) {

		// Application startup banner
		System.out.println("========================================");

		System.out.println("       SILICONROUTE V11");

		System.out.println("========================================");

		System.out.println("Intelligent VLSI Physical Design Studio");

		System.out.println();

		// Display application features
		System.out.println("FEATURES:");

		System.out.println("1. Chip Floorplanning");

		System.out.println("2. Automatic Component Placement");

		System.out.println("3. Design Rule Checking");

		System.out.println("4. Netlist and Wire Length Analysis");

		System.out.println("5. A* Routing Engine");

		System.out.println("6. Routing Congestion Analysis");

		System.out.println("7. Congestion Heatmap Visualization");

		System.out.println("8. Simulated Annealing Optimization");

		System.out.println("9. Background Optimization");

		System.out.println("10. Performance Measurement");

		System.out.println("11. Algorithm Battle and Benchmarking");

		System.out.println();

		// Display available placement algorithms
		System.out.println("SUPPORTED ALGORITHMS:");

		System.out.println("1. Original Order");

		System.out.println("2. Largest First");

		System.out.println("3. Smallest First");

		System.out.println("4. Simulated Annealing");

		System.out.println();

		// Display benchmarking capabilities
		System.out.println("BENCHMARKING FEATURES:");

		System.out.println("- Automatic Algorithm Comparison");

		System.out.println("- Background Benchmark Execution");

		System.out.println("- Benchmark Progress Tracking");

		System.out.println("- Wire Length Comparison");

		System.out.println("- Congestion Comparison");

		System.out.println("- Execution Time Measurement");

		System.out.println("- Optimization Cost Analysis");

		System.out.println("- Automatic Algorithm Ranking");

		System.out.println("- Winner Detection and Highlighting");

		System.out.println("- Graphical Performance Charts");

		System.out.println();

		System.out.println("Launching SiliconRoute V11 Dashboard...");

		System.out.println("========================================");

		// Launch graphical dashboard
		Dashboard.launch();
	}
}