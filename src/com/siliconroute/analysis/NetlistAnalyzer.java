
package com.siliconroute.analysis;

import java.util.ArrayList;

import com.siliconroute.model.ChipComponent;
import com.siliconroute.model.Net;

public class NetlistAnalyzer {

	// Find a component using its name
	public static ChipComponent findComponent(String name, ArrayList<ChipComponent> components) {

		for (ChipComponent c : components) {

			if (c.getName().equals(name)) {
				return c;
			}
		}

		return null;
	}

	// Create a connection between components
	private static void addNet(String name, String sourceName, String destinationName,
			ArrayList<ChipComponent> components, ArrayList<Net> nets) {

		ChipComponent source = findComponent(sourceName, components);

		ChipComponent destination = findComponent(destinationName, components);

		if (source != null && destination != null) {

			nets.add(new Net(name, source, destination));
		}
	}

	// Create our example netlist
	public static ArrayList<Net> createNetlist(ArrayList<ChipComponent> components) {

		ArrayList<Net> nets = new ArrayList<>();

		addNet("N1", "ALU", "SRAM", components, nets);

		addNet("N2", "ALU", "Control Unit", components, nets);

		addNet("N3", "ALU", "Registers", components, nets);

		addNet("N4", "Control Unit", "SRAM", components, nets);

		addNet("N5", "Control Unit", "Registers", components, nets);

		return nets;
	}

	// Calculate total estimated wire length
	public static double calculateTotalWireLength(ArrayList<Net> nets) {

		double total = 0;

		for (Net net : nets) {

			total += net.calculateWireLength();
		}

		return total;
	}
}
