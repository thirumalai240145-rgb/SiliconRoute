package com.siliconroute.eda;

import java.io.IOException;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

public class GsonTest {

	public static void main(String[] args) {

		System.out.println("========================================");

		System.out.println("SILICONROUTE V12 - GSON TEST");

		System.out.println("========================================");

		try {

			testBasicJson();

			testYosysNetlist();

			System.out.println();

			System.out.println("ALL GSON TESTS PASSED!");

		} catch (IOException | RuntimeException e) {

			System.out.println();

			System.out.println("TEST FAILED: " + e.getMessage());

			e.printStackTrace();

		}

	}

	// ----------------------------------------
	// TEST 1: Basic JSON parsing
	// ----------------------------------------

	private static void testBasicJson() {

		System.out.println();
		System.out.println("TEST 1: BASIC JSON");
		System.out.println("----------------------------------------");

		String json = """
				{
				    "name": "SiliconRoute",
				    "version": 12,
				    "operations": ["ADD", "SUB", "AND"]
				}
				""";

		JsonObject object = JsonParser.parseString(json).getAsJsonObject();

		String name = object.get("name").getAsString();

		int version = object.get("version").getAsInt();

		JsonArray operations = object.getAsJsonArray("operations");

		System.out.println("Project: " + name);
		System.out.println("Version: " + version);

		System.out.println("Operations: " + operations.size());

		for (JsonElement operation : operations) {

			System.out.println("  -> " + operation.getAsString());

		}

		require(name.equals("SiliconRoute") && version == 12 && operations.size() == 3, "Basic JSON parsing mismatch");

		System.out.println("Basic JSON parsing: PASSED");

	}

	// ----------------------------------------
	// TEST 2: Read actual Yosys JSON
	// ----------------------------------------

	private static void testYosysNetlist() throws IOException {

		System.out.println();
		System.out.println("TEST 2: YOSYS NETLIST");
		System.out.println("----------------------------------------");

		Path path = Path.of(System.getProperty("user.home"), "Documents", "SiliconRoute_EDA", "alu_4bit.json");

		System.out.println("File: " + path);

		if (!Files.isRegularFile(path)) {

			throw new IOException("Netlist file not found: " + path);

		}

		JsonObject root;

		try (Reader reader = Files.newBufferedReader(path, StandardCharsets.UTF_8)) {

			root = JsonParser.parseReader(reader).getAsJsonObject();

		}

		String creator = root.get("creator").getAsString();

		System.out.println("Creator: " + creator);

		JsonObject modules = root.getAsJsonObject("modules");

		System.out.println("Modules: " + modules.size());

		JsonObject module = modules.getAsJsonObject("alu_4bit");

		if (module == null) {

			throw new IllegalStateException("Module alu_4bit not found");

		}

		JsonObject ports = module.getAsJsonObject("ports");

		JsonObject cells = module.getAsJsonObject("cells");

		JsonObject netnames = module.getAsJsonObject("netnames");

		int inputBits = 0;
		int outputBits = 0;
		int inoutBits = 0;

		Set<Integer> signalIds = new HashSet<>();

		// ------------------------------------
		// Analyze external ports
		// ------------------------------------

		System.out.println();
		System.out.println("EXTERNAL PORTS");
		System.out.println("----------------------------------------");

		for (Map.Entry<String, JsonElement> entry : ports.entrySet()) {

			String portName = entry.getKey();

			JsonObject port = entry.getValue().getAsJsonObject();

			String direction = port.get("direction").getAsString();

			JsonArray bits = port.getAsJsonArray("bits");

			int width = bits.size();

			System.out.println(portName + " | " + direction + " | Width: " + width + " | Bits: " + bits);

			switch (direction) {

			case "input":
				inputBits += width;
				break;

			case "output":
				outputBits += width;
				break;

			case "inout":
				inoutBits += width;
				break;

			}

			collectSignalIds(bits, signalIds);

		}

		// ------------------------------------
		// Analyze synthesized cells
		// ------------------------------------

		Map<String, Integer> gateCounts = new TreeMap<>();

		int logicCells = 0;
		int metadataCells = 0;

		for (Map.Entry<String, JsonElement> entry : cells.entrySet()) {

			JsonObject cell = entry.getValue().getAsJsonObject();

			String type = cell.get("type").getAsString();

			// Skip Yosys scope metadata

			if (type.equals("$scopeinfo")) {

				metadataCells++;

				continue;

			}

			logicCells++;

			gateCounts.merge(type, 1, Integer::sum);

			JsonObject connections = cell.getAsJsonObject("connections");

			if (connections != null) {

				for (JsonElement connection : connections.asMap().values()) {

					collectSignalIds(connection.getAsJsonArray(), signalIds);

				}

			}

		}

		// ------------------------------------
		// Display gate distribution
		// ------------------------------------

		System.out.println();
		System.out.println("GATE DISTRIBUTION");
		System.out.println("----------------------------------------");

		for (Map.Entry<String, Integer> entry : gateCounts.entrySet()) {

			System.out.println(entry.getKey() + " : " + entry.getValue());

		}

		// ------------------------------------
		// Display final summary
		// ------------------------------------

		System.out.println();
		System.out.println("FINAL NETLIST SUMMARY");
		System.out.println("========================================");

		System.out.println("Module: alu_4bit");

		System.out.println("External ports: " + ports.size());

		System.out.println("Input port bits: " + inputBits);

		System.out.println("Output port bits: " + outputBits);

		System.out.println("Inout port bits: " + inoutBits);

		System.out.println("Total port bits: " + (inputBits + outputBits + inoutBits));

		System.out.println("Total reported cells: " + cells.size());

		System.out.println("Non-metadata cells: " + logicCells);

		System.out.println("Metadata cells: " + metadataCells);

		System.out.println("Named signals: " + netnames.size());

		System.out.println("Connected signal bit IDs: " + signalIds.size());

		System.out.println("Unique cell types: " + gateCounts.size());

		// ------------------------------------
		// Verify against Python analyzer
		// ------------------------------------

		Map<String, Integer> expectedGates = Map.of("$_ANDNOT_", 11, "$_AND_", 32, "$_NAND_", 45, "$_NOR_", 4,
				"$_ORNOT_", 8, "$_OR_", 13, "$_XNOR_", 3, "$_XOR_", 3);

		require(ports.size() == 7, "Expected 7 external ports");

		require(inputBits == 11 && outputBits == 7 && inoutBits == 0, "Port bit counts do not match");

		require(cells.size() == 119 && logicCells == 119 && metadataCells == 0, "Cell counts do not match");

		require(netnames.size() == 119, "Named signal count does not match");

		require(signalIds.size() == 130, "Expected 130 connected signal IDs");

		require(gateCounts.equals(expectedGates), "Gate distribution does not match");

		System.out.println();
		System.out.println("Python analyzer comparison: PASSED");

		System.out.println("Yosys JSON parsing: PASSED");

	}

	// ----------------------------------------
	// Collect unique numeric signal IDs
	// ----------------------------------------

	private static void collectSignalIds(JsonArray bits, Set<Integer> signalIds) {

		for (JsonElement bit : bits) {

			if (bit.isJsonPrimitive() && bit.getAsJsonPrimitive().isNumber()) {

				signalIds.add(bit.getAsInt());

			}

		}

	}

	// ----------------------------------------
	// Verify expected results
	// ----------------------------------------

	private static void require(boolean condition, String message) {

		if (!condition) {

			throw new IllegalStateException(message);

		}

	}

}